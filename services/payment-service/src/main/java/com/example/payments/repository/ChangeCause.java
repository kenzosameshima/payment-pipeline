package com.example.payments.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Tells the database why the current transaction changes payments. A trigger writes that next to every change of a status, in
 * payment_status_changes. What is said lasts until the transaction ends.
 */
@Component
public class ChangeCause {

    private final JdbcClient jdbc;

    public ChangeCause(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void isHttpRequestOf(String subject) {
        is("HTTP", "", subject);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void isCommand(String type, UUID commandId) {
        is(type, commandId.toString(), "");
    }

    /** The change is put down to whoever asked for the operation, which can be long before the answer. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void isAnswerTo(UUID operationId) {
        String requestedBy = jdbc.sql("SELECT coalesce(requested_by, '') FROM provider_operations WHERE id = :id")
                .param("id", operationId)
                .query(String.class)
                .single();
        is("PROVIDER_ANSWER", operationId.toString(), requestedBy);
    }

    private void is(String cause, String id, String actor) {
        jdbc.sql("SELECT set_config('audit.cause', :cause, TRUE), set_config('audit.cause_id', :id, TRUE), set_config('audit.actor', :actor, TRUE)")
                .param("cause", cause)
                .param("id", id)
                .param("actor", actor)
                .query((row, number) -> number)
                .single();
    }
}
