# 2. Double-entry ledger with rules enforced by the database

Date: 2026-12-12
Status: accepted

<!-- Fill each section in your own words, 2–4 sentences each. Delete these comments when done. -->

## Context
<!-- What goes wrong if a ledger just stores and edits a balance column? Think: crashes mid-transfer, "why is my balance this?", bugs. -->

## Decision
<!-- One line + one reason each:
     - double-entry: one debit + one credit per transfer, summing to 0
     - balances derived from entries; system accounts may go negative
     - append-only entries enforced by a trigger; corrections are reversal entries
     - deferred constraint trigger checks each transfer balances at COMMIT (why deferred?)
     - JdbcClient instead of JPA
     - Testcontainers with real Postgres instead of an in-memory database
     - servers run in UTC -->

## Consequences
<!-- Easier? Costs? (e.g. computing balance by summing entries gets slow with millions of rows — what would you do later?) -->
