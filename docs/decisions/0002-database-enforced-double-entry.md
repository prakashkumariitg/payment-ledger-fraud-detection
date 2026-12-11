# 2. Double-entry ledger with rules enforced by the database

Date: 2026-12-12
Status: accepted

## Context
A ledger that stores a `balance` column and edits it (`balance = balance - 12550`) has three problems. If the server
crashes between subtracting from the sender and adding to the receiver, money disappears. There is no history, so we
cannot answer "why is Asha's balance ₹4,874.50?". And a bug that writes a wrong balance destroys the evidence needed to
fix it. Correctness also cannot depend only on the application code being bug-free, because code changes every week.

## Decision
- **Double-entry:** every transfer writes one DEBIT on the source and one CREDIT on the destination for the same amount,
  so each transfer's signed entries sum to 0. Money is never created or destroyed, only moved.
- **Balances are derived from entries:** `balance = credits - debits`. The entries are the source of truth, so every
  balance can be explained line by line. System accounts (e.g. external funding) may go negative because they represent
  money entering the ledger; the sum of all balances in the ledger is always 0.
- **Append-only entries, enforced by a Postgres trigger:** `UPDATE`, `DELETE` and `TRUNCATE` on `journal_entries` raise an
  error. Mistakes are corrected with reversal entries, which keeps a full audit trail.
- **Balance check at COMMIT, using a deferred constraint trigger:** the debit and credit are inserted one after the other,
  so the transfer is briefly unbalanced in between. Deferring the check to commit avoids a false failure, and if a
  transfer is still unbalanced at commit, the whole transaction rolls back, including the transfer row. A test proves
  this by writing a broken posting directly, bypassing the service.
- **All writes for a transfer in one transaction** (`@Transactional` on `PostingService.post`): the transfer and both
  entries are saved together or not at all.
- **JdbcClient instead of JPA:** for money I want to see and control every SQL statement, including the row locks added
  on Monday. JPA hides SQL and can issue unexpected `UPDATE`s, which would fight the append-only rule.
- **Testcontainers with real Postgres instead of an in-memory database:** triggers, deferred constraints and locking
  behave differently in fake databases, so tests run against the same Postgres image as the local stack.
- **Servers run in UTC:** stored timestamps must not depend on the machine's time zone. (Windows reported the legacy name
  `Asia/Calcutta`, which Postgres rejected.)

## Consequences
- **Easier:** correctness is defended twice (the service and the database); every balance has an audit trail; bugs that
  try to break the books fail loudly instead of silently corrupting data.
- **Costs:** computing a balance by summing all of an account's entries gets slower as entries grow into the millions.
  Later fix: keep a cached balance per account, updated in the same transaction as the entries and checked against the
  entries by a reconciliation job, or take periodic balance snapshots and sum only entries after the snapshot.
- **Costs:** writing SQL by hand with JdbcClient means more code than JPA, and the deferred trigger adds a small cost to
  every commit.
- **Not solved yet:** two transfers from the same account at the same moment could both pass a funds check. Row locking
  (`SELECT ... FOR UPDATE`) and the insufficient-funds rule come on Mon 14 Dec.
