# 0010: Action intents, scoped tokens and ownership in the real ledger

Date: 30 Dec 2026 (done 15 Dec) · Status: accepted

## Context

The end-to-end demo ends with "the human confirms → the ledger's state changes". Until now, action intents and
disputes existed only in the agent's in-memory fixture ledger and in the platform contract. The real ledger
ignored bearer tokens. So the project's main safety property, "the agent can propose but never confirm", was
enforced only by a fake. A demo whose key step runs on a fake is the first thing a reviewer would probe.

## Decision

Bring forward a minimal real version (the full auth work stays planned for January):

- **Static bearer tokens (dev only).** `ledger.auth.tokens` / `LEDGER_TOKENS`: `name=token|usr_owner|scopes`.
  - Each token acts for one user and carries scopes. The agent has `ledger:read, intents:create`; the human's app
    session also has `intents:confirm`.
  - Only SHA-256 hashes of the tokens are kept, and a presented token is hashed before lookup.
  - Auth runs first: 401 when the token is missing or unknown (with `WWW-Authenticate: Bearer`), then 403 when the
    scope is missing, and only then the request itself.
- **Ownership.**
  - Accounts get an optional `owner_id` (contract v0.2.0).
  - Every intent, dispute and target-transfer lookup is filtered by the caller's owner id. Someone else's object
    answers **404, not 403**, so ids can't be probed.
- **Intent state machine.** `awaiting_confirmation → executed | cancelled | expired`.
  - Expiry is computed when the intent is read (`expires_at <= now()`), so correctness doesn't depend on a job.
  - Confirm runs in **one transaction**:
    1. Lock the intent row (`FOR UPDATE`) and re-check its state.
    2. Insert the dispute.
    3. If the caller is the payer and the transfer is still a live hold, void it.
    4. Mark the intent executed with its result.
  - A second confirm (another tab, another key) waits on the row lock and then finds `executed`, so the action runs
    once.
  - A partial unique index allows one open dispute per transfer, as a backstop for two different intents.
- **What a dispute does to money.**
  - Held + payer disputes: void the hold. The reservation is released, and there were no entries to undo.
  - Posted: open the dispute and move nothing. A reviewer decides, and a refund would be a new reversal transfer.
- **The text the human confirms is written by the ledger** from the real records: amount, counterparty, date,
  reason, and for a held payment "confirming cancels it and releases the reserved ₹X". The model's free-text
  `details` is stored but never shown in that summary.
- Idempotency keys for these endpoints are scoped per credential (`token:<name>`), not shared.

## Consequences

- The demo's safety step is real. In `IntentApiTest`, the agent's token gets 403, an anonymous call gets 401, and
  another user gets 404.
- 4 simultaneous confirms give exactly one 200 and three 422s, with one dispute row.
- Mutation-checked: letting the agent's scope confirm, or dropping the ownership filter, each fails a test.
- **Still open (January):**
  - Accounts, transfers and balances still accept anonymous calls.
  - Reviewer endpoints (`/post`, `/void`) don't check `ledger:review`.
  - Static tokens instead of signed, expiring ones.
  - Listed in the README as known gaps.
- Lock order is intent row → accounts (sorted) → transfer row. No other path locks an intent, so this adds no
  deadlock cycle.
