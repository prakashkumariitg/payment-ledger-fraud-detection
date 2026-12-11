-- The system account through which money enters the ledger (deposits). It may go negative:
-- its negative balance equals all the money that has entered the ledger.
-- Fixed id so scripts, demos and the agent can refer to it.
INSERT INTO accounts (id, owner_name, currency, type, status)
VALUES ('acc_00000000000000000000000001', 'External funding', 'INR', 'system', 'active');
