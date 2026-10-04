package com.example.inventory.commands;

import java.util.Arrays;
import java.util.Optional;

/**
 * Commands the inventory service accepts on {@code inventory.commands}. The wire names are a contract with the
 * sender: rename the constants freely, never the names.
 */
public enum CommandType {

    RESERVE_STOCK("ReserveStock"),
    RELEASE_STOCK("ReleaseStock");

    private final String wireName;

    CommandType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    public static Optional<CommandType> fromWireName(String wireName) {
        return Arrays.stream(values()).filter(type -> type.wireName.equals(wireName)).findFirst();
    }
}
