# 1. Append-only double-entry ledger

Date: 2026-12-10
Status: accepted

## Context
Balances must always be explainable and correct, even after bugs or retries.

## Decision
Every transfer writes balanced debit and credit entries to an append-only `journal_entries` table.
Mistakes are fixed with reversal entries, never by editing rows. An invariant checker verifies that all entries sum to zero.

## Consequences
Balances are derived (or cached) rather than edited in place. Audit history comes for free.
