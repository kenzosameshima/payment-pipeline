-- A total adds up many entries, so it needs more digits than one entry has: two of the largest payments
-- overflowed NUMERIC(19, 4), and the settlement that did it could never be applied.
ALTER TABLE balances ALTER COLUMN total TYPE NUMERIC(38, 4);
