package com.example.orders.order;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tells the database why the current transaction changes orders. A trigger writes that next to every change of a status, in
 * order_status_changes. What is said lasts until the transaction ends.
 */
@Component
public class ChangeCause {

    private final JdbcClient jdbc;

    public ChangeCause(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * @param id    the message that caused it, or null
     * @param actor the subject of the token of whoever asked for it, or null
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void is(String cause, Object id, String actor) {
        jdbc.sql("SELECT set_config('audit.cause', :cause, TRUE), set_config('audit.cause_id', :id, TRUE), set_config('audit.actor', :actor, TRUE)")
                .param("cause", cause)
                .param("id", id == null ? "" : id.toString())
                .param("actor", actor == null ? "" : actor)
                .query((row, number) -> number)
                .single();
    }
}
