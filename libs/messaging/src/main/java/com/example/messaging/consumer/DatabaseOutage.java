package com.example.messaging.consumer;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientException;
import java.util.List;

/**
 * Tells a failure of the database from a failure of the message. When the database is down or overloaded, every
 * message fails, whatever is in it, so dead-lettering one says nothing about it and loses its place in the order.
 *
 * A query that times out is left out on purpose: a message can cause that by itself, every time.
 */
final class DatabaseOutage {

    /**
     * SQLSTATE prefixes: 08 connection failure, 53 insufficient resources, 57P server shutting down or starting,
     * 40 transaction rolled back (deadlock, serialization). PostgreSQL's driver reports these as plain SQLExceptions.
     */
    private static final List<String> SQL_STATES = List.of("08", "53", "57P", "40");

    private DatabaseOutage() {
    }

    static boolean caused(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (isOutage(cause)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOutage(Throwable failure) {
        if (failure instanceof QueryTimeoutException || failure instanceof SQLTimeoutException) {
            return false;
        }
        if (failure instanceof CannotCreateTransactionException
                || failure instanceof DataAccessResourceFailureException
                || failure instanceof RecoverableDataAccessException
                || failure instanceof TransientDataAccessException
                || failure instanceof SQLTransientException
                || failure instanceof SQLRecoverableException
                || failure instanceof SQLNonTransientConnectionException) {
            return true;
        }
        return failure instanceof SQLException sql && sql.getSQLState() != null
                && SQL_STATES.stream().anyMatch(sql.getSQLState()::startsWith);
    }
}
