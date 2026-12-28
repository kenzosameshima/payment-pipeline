-- Flyway runs this before every migration, as the owner of the database. It makes the user the service logs in as, or sets its
-- password again. What that user may do is decided after the migrations, in afterMigrate.sql.
DO $$
BEGIN
    IF '${app_user}' = current_user THEN
        RAISE EXCEPTION 'The service must not log in as %, who owns the database', current_user;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '${app_user}') THEN
        EXECUTE format('CREATE ROLE %I', '${app_user}');
    END IF;
    EXECUTE format('ALTER ROLE %I LOGIN PASSWORD %L NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS',
                   '${app_user}', '${app_password}');
END
$$;
