-- Flyway runs this after every migration, also if there was nothing to migrate, so new tables are covered and a right that was
-- given by hand is taken back. The service's user may read, add and change rows, and owns nothing: it cannot create, change or
-- drop a table, nor turn off a trigger. It deletes only what expires.
DO $after_migrate$
DECLARE
    -- beforeMigrate.sql has checked that it is a plain identifier, and says why it is written like this.
    app CONSTANT TEXT := substr($app_user$ ${app_user}$app_user$, 2);
    known RECORD;
BEGIN
    EXECUTE format('REVOKE ALL ON ALL TABLES IN SCHEMA public FROM %I', app);
    EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM %I', app);
    EXECUTE format('REVOKE CREATE ON SCHEMA public FROM PUBLIC, %I', app);
    EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', app);
    EXECUTE format('GRANT SELECT, INSERT, UPDATE ON ALL TABLES IN SCHEMA public TO %I', app);
    EXECUTE format('GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO %I', app);

    -- The messaging library purges these when their retention is over. No service deletes anything else.
    FOR known IN
        SELECT c.oid::regclass AS name FROM pg_class c
        WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND c.relname IN ('outbox_events', 'processed_events')
    LOOP
        EXECUTE format('GRANT DELETE ON %s TO %I', known.name, app);
    END LOOP;

    -- Columns that are written once, when the row is made. The right to every other column is given one by one, because a right to
    -- the table covers all of them. PostgreSQL asks for the right to a column even if its value stays the same, so the payment
    -- service's entity marks these as not updatable: otherwise Hibernate would name them in every update.
    -- Rollout: stop payment-service instances older than the Payment.java updatable=false change before running this migration;
    -- older instances name merchant_reference, amount, currency and created_at on every update and fail with permission denied
    -- (which is not treated as a database outage, so commands go to the DLT after 5 retries).
    FOR known IN
        SELECT c.oid::regclass AS name, string_agg(quote_ident(a.attname), ', ' ORDER BY a.attnum) AS changeable
        FROM (VALUES ('orders', ARRAY['id', 'owner', 'idempotency_key', 'request_fingerprint', 'amount', 'currency', 'created_at']),
                     ('payments', ARRAY['id', 'owner', 'order_id', 'merchant_reference', 'amount', 'currency', 'created_at']))
             AS written_once (table_name, columns)
        JOIN pg_class c ON c.relname = written_once.table_name AND c.relnamespace = 'public'::regnamespace AND c.relkind = 'r'
        JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped AND a.attname <> ALL (written_once.columns)
        GROUP BY c.oid
    LOOP
        EXECUTE format('REVOKE UPDATE ON %s FROM %I', known.name, app);
        EXECUTE format('GRANT UPDATE (%s) ON %s TO %I', known.changeable, known.name, app);
    END LOOP;

    -- Which migrations ran is not the service's to change.
    EXECUTE format('REVOKE INSERT, UPDATE ON flyway_schema_history FROM %I', app);

    -- Tables that are only ever added to have a trigger that refuses anything else, whose function is called refuse_..._change.
    FOR known IN
        SELECT DISTINCT t.tgrelid::regclass AS name
        FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
        WHERE p.proname LIKE 'refuse\_%\_change'
    LOOP
        EXECUTE format('REVOKE UPDATE, DELETE ON %s FROM %I', known.name, app);
    END LOOP;

    -- The histories are written by a trigger with its owner's rights, so the service cannot add a change that did not happen.
    FOR known IN
        SELECT c.oid::regclass AS name FROM pg_class c
        WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND c.relname LIKE '%\_status\_changes'
    LOOP
        EXECUTE format('REVOKE INSERT ON %s FROM %I', known.name, app);
    END LOOP;
END
$after_migrate$;
