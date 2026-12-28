-- Flyway runs this after every migration, also if there was nothing to migrate, so new tables are covered and a right that was
-- given by hand is taken back. The service's user may read and write rows, and owns nothing: it cannot create, change or
-- drop a table, nor turn off a trigger.
DO $$
DECLARE
    app CONSTANT TEXT := '${app_user}';
    known RECORD;
BEGIN
    EXECUTE format('REVOKE ALL ON ALL TABLES IN SCHEMA public FROM %I', app);
    EXECUTE format('REVOKE ALL ON ALL SEQUENCES IN SCHEMA public FROM %I', app);
    EXECUTE format('REVOKE CREATE ON SCHEMA public FROM PUBLIC, %I', app);
    EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', app);
    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO %I', app);
    EXECUTE format('GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO %I', app);

    -- Which migrations ran is not the service's to change.
    EXECUTE format('REVOKE INSERT, UPDATE, DELETE ON flyway_schema_history FROM %I', app);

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
$$;
