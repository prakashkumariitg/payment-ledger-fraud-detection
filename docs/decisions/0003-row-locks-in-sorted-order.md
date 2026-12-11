# 3. Concurrency: row locks taken in sorted order

Date: 2026-12-14
Status: accepted

## Context
Two transfers from the same account can both read the balance before either writes, and both pass the funds check
(write skew). Postgres's default READ COMMITTED isolation does not prevent this. Without protection, a test of 50
parallel ₹100 transfers from ₹1,000 let 13 succeed and left the balance at −₹300.

## Decision
- Before reading the balance, lock both accounts with `SELECT ... FOR UPDATE`. Transfers touching the same account
  run one at a time; transfers on different accounts still run in parallel.
- Use row locks rather than SERIALIZABLE isolation: both are correct, but locks make waiting predictable and need no
  retry loop for serialization failures, and the behaviour is easy to explain and test.
- Always lock the two accounts in sorted id order, so opposite transfers (A→B and B→A) cannot wait on each other in
  a cycle. A test of 100 opposite transfers at once has 0 deadlocks.
- An `InvariantChecker` reconciles the books from raw entries (ledger sums to 0, no negative user balance, every
  posted transfer has its debit/credit pair).

## Consequences
- Easier: no overdrafts or deadlocks under concurrency, proven by tests that run 50–100 requests at the same moment.
- Cost: a "hot account" that is in many transfers at once (e.g. a big merchant, or our external funding account)
  becomes a bottleneck, because its transfers queue behind one lock. Later options: split the hot account into
  several sub-accounts, or batch its postings.
- Cost: a transaction holds its locks until commit, so slow work (like calling the risk service) must happen
  before the locks are taken.
