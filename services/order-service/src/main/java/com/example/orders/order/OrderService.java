package com.example.orders.order;

import com.example.httpsecurity.Caller;
import com.example.messaging.MessagingTime;
import com.example.orders.api.CreateOrderRequest;
import com.example.orders.api.OrderExportRow;
import com.example.orders.api.OrderResponse;
import com.example.orders.saga.SagaCommands;
import com.example.orders.saga.SagaMetrics;
import com.example.orders.saga.SagaProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Takes an order and starts its saga: the order, its items and the first command (AuthorizePayment) are written
 * in one transaction, so an order exists if and only if its saga has been started.
 */
@Service
public class OrderService {

    /** orders.amount is NUMERIC(19,4), like the payment service's. */
    private static final int AMOUNT_SCALE = 4;
    private static final int AMOUNT_INTEGER_DIGITS = 15;
    private static final int MAX_QUANTITY = 1_000_000;

    private final OrderRepository orders;
    private final PriceRepository prices;
    private final InterventionRepository interventions;
    private final OrderStatusChanges statusChanges;
    private final ChangeCause cause;
    private final SagaCommands commands;
    private final SagaProperties properties;
    private final SagaMetrics metrics;

    public OrderService(OrderRepository orders,
                        PriceRepository prices,
                        InterventionRepository interventions,
                        OrderStatusChanges statusChanges,
                        ChangeCause cause,
                        SagaCommands commands,
                        SagaProperties properties,
                        SagaMetrics metrics) {
        this.orders = orders;
        this.prices = prices;
        this.interventions = interventions;
        this.statusChanges = statusChanges;
        this.cause = cause;
        this.commands = commands;
        this.properties = properties;
        this.metrics = metrics;
    }

    /**
     * Places an order for the caller, once per idempotency key, at the prices of this moment. The same key with the same request
     * returns the existing order, so a client can retry a request whose response it lost, even if the prices have changed; the
     * same key with a different request is refused. Keys are the caller's own: another caller's use of the same key has nothing to
     * do with this one.
     */
    @Transactional
    public OrderResponse place(Caller caller, CreateOrderRequest request, String idempotencyKey) {
        if (request.amount() != null && !CurrencyDecimals.allow(request.amount(), request.currency())) {
            throw InvalidOrderException.impossibleAmount(request.amount(), request.currency());
        }
        List<OrderItem> items = merge(request.items());
        String fingerprint = fingerprint(request.currency(), request.amount(), items);

        if (orders.existsWithoutOwner(idempotencyKey)) {
            // Used before keys belonged to a caller. This may be a late retry or somebody else, and nothing can tell which.
            throw new IdempotencyKeyReusedException(idempotencyKey);
        }
        Optional<Order> existing = orders.findByIdempotencyKey(caller.subject(), idempotencyKey);
        if (existing.isPresent()) {
            return replay(existing.get(), fingerprint);
        }

        List<PricedItem> priced = price(items, request.currency());
        BigDecimal amount = total(priced);
        if (request.amount() != null && request.amount().compareTo(amount) != 0) {
            throw new PriceChangedException(request.amount(), CurrencyDecimals.shown(amount, request.currency()), request.currency());
        }

        OffsetDateTime now = MessagingTime.now();
        Order order = Order.placed(UUID.randomUUID(), caller.subject(), idempotencyKey, fingerprint, amount, request.currency(),
                now, now.plus(properties.timeouts().payment()));

        cause.is("PLACED", null, caller.subject());
        if (!orders.insert(order)) {
            // A concurrent request took the key after the look above. It has committed: this insert waited for it.
            return replay(orders.findByIdempotencyKey(caller.subject(), idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("Idempotency key " + idempotencyKey + " is taken but its order cannot be read")), fingerprint);
        }

        orders.insertItems(order.id(), priced);
        commands.authorizePayment(order);
        metrics.placed();
        return OrderResponse.of(order, priced);
    }

    private OrderResponse replay(Order existing, String fingerprint) {
        if (!existing.fingerprint().equals(fingerprint)) {
            throw new IdempotencyKeyReusedException(existing.idempotencyKey());
        }
        return OrderResponse.of(existing, orders.pricedItems(existing.id()));
    }

    private List<PricedItem> price(List<OrderItem> items, String currency) {
        Map<String, BigDecimal> unitPrices = prices.current(items.stream().map(OrderItem::sku).toList(), currency);
        List<String> unpriced = items.stream().map(OrderItem::sku).filter(sku -> !unitPrices.containsKey(sku)).toList();
        if (!unpriced.isEmpty()) {
            throw new InvalidOrderException("Not sold in " + currency + ": " + String.join(", ", unpriced));
        }
        return items.stream().map(item -> new PricedItem(item.sku(), item.quantity(), unitPrices.get(item.sku()))).toList();
    }

    private static BigDecimal total(List<PricedItem> items) {
        BigDecimal total = items.stream()
                .map(item -> item.unitPrice().multiply(BigDecimal.valueOf(item.quantity())))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(AMOUNT_SCALE);
        if (total.precision() - total.scale() > AMOUNT_INTEGER_DIGITS) {
            throw new InvalidOrderException("The order costs more than can be charged at once");
        }
        return total;
    }

    /**
     * An order of the caller's, or any order for an operator. Somebody else's order is reported as not found, exactly
     * like one that does not exist, so that ids cannot be tried out to see which are orders.
     */
    @Transactional(readOnly = true)
    public OrderResponse get(Caller caller, UUID id) {
        Order order = orders.findById(id)
                .filter(found -> caller.subject().equals(found.owner()) || caller.has("orders:operate"))
                .orElseThrow(() -> new OrderNotFoundException(id));
        return OrderResponse.of(order, orders.pricedItems(id));
    }

    @Transactional(readOnly = true)
    public List<OrderResponse> listByStatus(OrderStatus status, int limit) {
        List<Order> found = orders.findByStatus(status, limit);
        Map<UUID, List<PricedItem>> items = orders.itemsOf(found.stream().map(Order::id).toList());
        return found.stream()
                .map(order -> OrderResponse.of(order, items.getOrDefault(order.id(), List.of())))
                .toList();
    }

    /** At most {@code limit} orders by id, strictly after the given one, or from the first if it is null. */
    @Transactional(readOnly = true)
    public List<OrderExportRow> export(UUID after, int limit) {
        return orders.findAfter(after, limit).stream().map(OrderExportRow::of).toList();
    }

    /** What operators did to the order, oldest first. */
    @Transactional(readOnly = true)
    public List<Intervention> interventions(UUID id) {
        if (orders.findById(id).isEmpty()) {
            throw new OrderNotFoundException(id);
        }
        return interventions.findByOrder(id);
    }

    /** Every status the order has had, oldest first. */
    @Transactional(readOnly = true)
    public List<OrderStatusChanges.Change> history(UUID id) {
        if (orders.findById(id).isEmpty()) {
            throw new OrderNotFoundException(id);
        }
        return statusChanges.of(id);
    }

    /** One line per SKU, sorted: the lines of a repeated SKU are added up, so what is stored is what is sent to inventory. */
    private static List<OrderItem> merge(List<CreateOrderRequest.ItemRequest> lines) {
        Map<String, Integer> quantityBySku = new TreeMap<>();
        for (CreateOrderRequest.ItemRequest line : lines) {
            quantityBySku.merge(line.sku(), line.quantity(), Integer::sum);
        }
        quantityBySku.forEach((sku, quantity) -> {
            if (quantity > MAX_QUANTITY) {
                throw new InvalidOrderException("The lines for " + sku + " add up to " + quantity + "; at most " + MAX_QUANTITY + " per sku");
            }
        });
        return quantityBySku.entrySet().stream().map(entry -> new OrderItem(entry.getKey(), entry.getValue())).toList();
    }

    /** Identifies the request, so a reused idempotency key with a different request can be told from a retry. */
    private static String fingerprint(String currency, BigDecimal amount, List<OrderItem> items) {
        String canonical = currency + "|" + (amount == null ? "" : amount.setScale(AMOUNT_SCALE).toPlainString()) + "|"
                + items.stream().map(item -> item.sku() + ":" + item.quantity()).collect(Collectors.joining(","));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }
}
