package com.example.inventory.commands;

import com.example.inventory.stock.Item;

import java.util.List;
import java.util.UUID;

/**
 * A request to the inventory service, as sent by the order service (schema version 1).
 *
 * @param commandId identity of this command; applying it twice is harmless because the id is recorded
 * @param type      what to do
 * @param orderId   the order the stock is for. It is the Kafka key, so the commands of one order are applied in
 *                  the order they were sent: a release can never overtake the reservation it undoes.
 * @param items     for ReserveStock: the SKUs and quantities, one entry per SKU, sorted by SKU. Empty for
 *                  ReleaseStock, which releases whatever the order holds.
 */
public record InventoryCommand(UUID commandId, CommandType type, UUID orderId, List<Item> items) {
}
