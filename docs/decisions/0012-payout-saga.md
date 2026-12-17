# 0012: Payouts to an outside bank as an orchestrated saga

Date: 18 Dec 2026 (planned for week 4 of January, 25-31 Jan) · Status: accepted

## Context

A payout has four steps: reserve the money (customer → clearing), charge a fee (customer → fees), ask an outside bank
to pay, settle (clearing → outside world). The bank can't join our database transaction, and waiting for it inside one
would hold row locks for seconds. So the steps commit separately, and a failure or crash between them must not leave
a customer half-charged.

## Decision

- **Orchestration.** One table, `payouts`, whose `state` names the step that comes next. One class, `PayoutSaga`, holds
  the whole flow. Choreography (services reacting to each other's events) would spread this one flow over several
  listeners with no single place to ask "where is payout X?".
- **One step = one transaction:** lock the payout row, check it is still at this step, move the money, save the next
  state, commit. A crash can't separate the movement from its record, and a second worker finds the state changed.
  Second guard: `PRIMARY KEY (payout_id, step)`.
- **The network is never called inside a transaction** (fraud check, bank).
- **The bank paying is the point of no return.** Before it, a definite "no" compensates the finished steps in reverse
  order, as new opposite transfers (`PostingService.reverse`; the journal is append-only). After it, only retries.
- **An unknown answer is never a "no".** Timeouts, broken connections, 5xx, 4xx and unreadable bodies leave the payout at
  `sending`; it asks again with backoff and the same reference (the payout id). This relies on the bank's contract: one
  payment per reference, and a repeat gets the original answer.
- **Workers claim payouts with a lease** (`next_attempt_at`, `SKIP LOCKED`). A dead worker's payout becomes due again
  after 10 s; nothing has to detect the death.
- **Outbox events wake payouts waiting on a fraud review** (`transfer.posted / voided / expired`). The event is only a
  wake-up: the worker reads the transfer's real status, so duplicates are harmless. A check every 60 s covers a
  broker outage.
- **Two new audit checks:** clearing holds exactly the payouts in flight; a finished payout took amount + fee
  (completed) or nothing (failed) from the customer. Ordinary transfers to or from the clearing and fee accounts
  are refused, or the first check would mean nothing.

## Difference from the plan

The plan said steps "driven by outbox events". Only the wait for a human review is. Once a step commits, the same worker
runs the next one: sending each step through Kafka would add a relay delay per step and make payouts depend on the
broker, with no gain while all steps live in one service.

## Evidence

- `PayoutSagaTest`: each step failed in turn, the process "dying" just before each of the seven commits, eight kinds of
  bank misbehaviour over real HTTP, 8 workers pushing the same 20 payouts. After every case: audit clean, clearing zero.
- `PayoutApiAndEventsTest`: HTTP in, workers, relay, real broker, HTTP bank.
- `scripts/payout_kill_test.py`: the real process killed repeatedly against a bank that misbehaves on 30% of requests.
  Results in the README and `load/results/payout-killtest.jsonl`.

## Consequences

- **No isolation:** a customer sees the money gone while the bank decides. The API says `processing`.
- A payout can wait at `sending` for as long as the bank stays unclear. After 8 tries it logs a warning that a person
  should look. There is no tool for that person yet.
- If a real bank broke the "same answer for the same reference" rule, this design could refund a paid payout. Daily
  reconciliation against the bank's statement would catch it; not built.
- Every payout locks the same clearing and fee rows, so payouts run one at a time through those short transactions.
