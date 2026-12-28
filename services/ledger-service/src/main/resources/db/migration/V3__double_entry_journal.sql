-- One entry per business fact about a payment: it was settled, or (later) refunded.
CREATE TABLE journal_entries (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id UUID NOT NULL,
    kind VARCHAR(16) NOT NULL CONSTRAINT ck_journal_entries_kind CHECK (kind IN ('SETTLEMENT', 'REFUND')),
    event_id UUID NOT NULL,
    merchant_reference VARCHAR(128) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL,
    -- The second line of defence behind processed_events: a payment is settled once, even if a buggy producer emitted
    -- two settlement events with different event ids. The entries are also read in this order, page by page.
    CONSTRAINT uq_journal_entries_payment_kind UNIQUE (payment_id, kind),
    -- What the postings refer to, so that none can be in another currency than its entry.
    CONSTRAINT uq_journal_entries_id_currency UNIQUE (id, currency)
);

-- What an entry does to the accounts. A debit is positive and a credit negative, so an entry balances if its amounts add
-- up to zero, and an account's balance is a plain sum.
CREATE TABLE journal_postings (
    entry_id BIGINT NOT NULL,
    account VARCHAR(32) NOT NULL
        CONSTRAINT ck_journal_postings_account CHECK (account IN ('PROVIDER_RECEIVABLE', 'SALES', 'REFUNDS')),
    amount NUMERIC(19, 4) NOT NULL CONSTRAINT ck_journal_postings_amount CHECK (amount <> 0),
    currency VARCHAR(3) NOT NULL,
    PRIMARY KEY (entry_id, account),
    CONSTRAINT fk_journal_postings_entry FOREIGN KEY (entry_id, currency) REFERENCES journal_entries (id, currency)
);

-- Looked at when the transaction commits, because an entry and its postings are separate rows. Also for every posting,
-- so that none can be added later: with one posting per account and none of zero, a third one unbalances the entry.
CREATE FUNCTION check_journal_entry_balances() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    entry BIGINT;
    total NUMERIC;
BEGIN
    IF TG_TABLE_NAME = 'journal_entries' THEN
        entry := NEW.id;
    ELSE
        entry := NEW.entry_id;
    END IF;
    SELECT sum(amount) INTO total FROM journal_postings WHERE entry_id = entry;
    IF total IS NULL THEN
        RAISE EXCEPTION 'Journal entry % has no postings', entry USING ERRCODE = 'check_violation';
    ELSIF total <> 0 THEN
        RAISE EXCEPTION 'Journal entry % does not balance: its postings add up to %', entry, total
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;

CREATE CONSTRAINT TRIGGER journal_entry_balances AFTER INSERT ON journal_entries
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_journal_entry_balances();
CREATE CONSTRAINT TRIGGER journal_posting_balances AFTER INSERT ON journal_postings
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_journal_entry_balances();

-- What is written stays. A mistake is corrected by another entry, so that both can be seen.
CREATE FUNCTION refuse_journal_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'The journal is only ever added to: % on % refused', TG_OP, TG_TABLE_NAME;
END
$$;

CREATE TRIGGER journal_entries_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON journal_entries
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_journal_change();
CREATE TRIGGER journal_postings_immutable BEFORE UPDATE OR DELETE OR TRUNCATE ON journal_postings
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_journal_change();

-- An older instance must not run any more: it would fail on every settlement. If one does, a settlement it is just
-- writing is waited for here, instead of being dropped with the table.
LOCK TABLE ledger_entries, balances IN ACCESS EXCLUSIVE MODE;

INSERT INTO journal_entries (payment_id, kind, event_id, merchant_reference, currency, occurred_at, recorded_at)
SELECT payment_id, 'SETTLEMENT', event_id, merchant_reference, currency, settled_at, recorded_at
FROM ledger_entries ORDER BY id;

INSERT INTO journal_postings (entry_id, account, amount, currency)
SELECT e.id, side.account, side.sign * l.amount, e.currency
FROM ledger_entries l
JOIN journal_entries e ON e.payment_id = l.payment_id
CROSS JOIN (VALUES ('PROVIDER_RECEIVABLE', 1), ('SALES', -1)) AS side (account, sign);

DROP TABLE ledger_entries;

-- The converted books must add up to the balances. If they do not, the two disagreed before (reconciliation reports that
-- as LEDGER_BALANCE_MISMATCH): dropping the old table would destroy what is needed to find out why, so nothing is
-- converted until a person has corrected the wrong side. The README says how.
DO $$
DECLARE
    differences TEXT;
BEGIN
    SELECT string_agg(format('%s: balance %s of %s, entries %s of %s', currency, COALESCE(b.total, 0), COALESCE(b.entries, 0),
                             COALESCE(j.total, 0), COALESCE(j.entries, 0)), '; ' ORDER BY currency)
    INTO differences
    FROM balances b
    FULL JOIN (SELECT e.currency, sum(p.amount) AS total, count(*) AS entries
               FROM journal_entries e
               LEFT JOIN journal_postings p ON p.entry_id = e.id AND p.account = 'PROVIDER_RECEIVABLE'
               GROUP BY e.currency) j USING (currency)
    WHERE (b.total, b.entries) IS DISTINCT FROM (j.total, j.entries);

    IF differences IS NOT NULL THEN
        RAISE EXCEPTION 'The balances disagree with their entries, so the ledger was not converted (%)', differences;
    END IF;
END
$$;
