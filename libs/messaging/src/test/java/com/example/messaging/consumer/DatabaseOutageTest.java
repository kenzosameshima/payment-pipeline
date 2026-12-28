package com.example.messaging.consumer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseOutageTest {

    static Stream<Exception> outages() {
        return Stream.of(
                new CannotCreateTransactionException("Could not open JPA EntityManager for transaction"),
                new CannotGetJdbcConnectionException("refused", new SQLException("refused", "08001")),
                new TransactionSystemException("JDBC commit failed", new SQLException("terminating connection", "57P01")),
                new RuntimeException("wrapped", new SQLTransientConnectionException("no connection from the pool in 30000ms")),
                new RuntimeException("wrapped", new SQLException("too many connections", "53300")),
                new CannotAcquireLockException("deadlock detected"));
    }

    static Stream<Exception> notOutages() {
        return Stream.of(
                new IllegalStateException("a bug"),
                new DataIntegrityViolationException("value too long", new SQLException("value too long", "22001")),
                new QueryTimeoutException("statement timeout", new SQLException("canceling statement", "57014")),
                new RuntimeException("no state", new SQLException("unknown")));
    }

    @ParameterizedTest
    @MethodSource("outages")
    void recognisesADatabaseThatIsNotThereAsTheListenerContainerReportsIt(Exception failure) {
        assertThat(DatabaseOutage.caused(new ListenerExecutionFailedException("listener failed", failure))).isTrue();
    }

    @ParameterizedTest
    @MethodSource("notOutages")
    void leavesFailuresTheMessageItselfCanCauseToTheLimitedRetries(Exception failure) {
        assertThat(DatabaseOutage.caused(new ListenerExecutionFailedException("listener failed", failure))).isFalse();
    }
}
