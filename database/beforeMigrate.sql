-- Flyway runs this before every migration, as the owner of the database. It makes the user the service logs in as, or sets its
-- password again. What that user may do is decided after the migrations, in afterMigrate.sql.
--
-- Flyway puts the user and the password into this text before PostgreSQL reads it, so they are quoted with tags that no password
-- contains by accident. Between single quotes, a password with a quote in it would end there and go on as SQL. One that contains
-- $app_password$ or $before_migrate$ still would. The space in front, which substr cuts off, is for Flyway: it does not see a
-- placeholder that comes right after a dollar sign.

-- The user is checked in a block of its own, without the password, because PostgreSQL logs the text of a statement that fails.
DO $check_user$
DECLARE
    app CONSTANT TEXT := substr($app_user$ ${app_user}$app_user$, 2);
BEGIN
    -- 63 characters is as long as a name can be. PostgreSQL would cut a longer one.
    IF app !~ '^[a-z_][a-z0-9_]{0,62}$' THEN
        RAISE EXCEPTION 'app_user must be a plain identifier of at most 63 lower-case letters, digits and underscores, not %',
            quote_literal(app);
    END IF;
    IF app = current_user THEN
        RAISE EXCEPTION 'The service must not log in as %, who owns the database', current_user;
    END IF;
END
$check_user$;

DO $before_migrate$
DECLARE
    app CONSTANT TEXT := substr($app_user$ ${app_user}$app_user$, 2);
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = app) THEN
        EXECUTE format('CREATE ROLE %I', app);
    END IF;
    EXECUTE format('ALTER ROLE %I LOGIN PASSWORD %L NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS',
                   app, substr($app_password$ ${app_password}$app_password$, 2));
END
$before_migrate$;
