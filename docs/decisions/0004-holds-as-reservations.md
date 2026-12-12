# 4. Holds are reservations, not journal entries

Date: 2026-12-18
Status: accepted

## Context
Transfers the fraud model finds suspicious must wait for a human review, but the money must not be spendable
elsewhere meanwhile. Two designs: (A) reserve the amount without writing entries, as TigerBeetle does with
pending transfers; (B) move the money into a "holds" suspense account and forward or return it later.

## Decision
- **Reservation (A).** A held transfer writes no entries. `pending_debits` is the sum of the account's live holds;
  `available = posted - pending_debits`; the funds check uses `available`. The journal only records money that
  actually moved, which matches the API's posted / pending / available fields.
- **State machine:** held → posted | voided | expired; only `held` can change; every hold expires (24 h).
- **Lazy expiry:** a hold stops counting the moment its expiry passes, and post/void check expiry themselves. The
  minute-by-minute job only tidies the status column, so correctness never depends on it running on time.
- **One winner:** post and void lock both accounts (sorted), then the transfer row, then re-check the status.
- **Corrections are reversals:** a new opposite transfer whose entries reference the originals; at most once per
  transfer (unique index). Internal only: never exposed to API clients or the AI agent.
- **Risk seam:** the fraud decision is fetched before any lock is taken.

## Consequences
- Easier: balances stay explainable; no suspense-account bookkeeping; post/void/expiry races are tested (20
  rounds, one winner each time).
- Cost: pending is computed by a query on held transfers (indexed); at scale it would be cached per account like
  the posted balance.
- Cost: a reversal fails if the recipient already spent the money; real chargeback flows may allow a negative
  balance, which would need an explicit, audited exception.
