package com.example.orders.order;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** SQL for prices. Rows are only ever added, and the latest one of a SKU and currency is its price. */
@Repository
public class PriceRepository {

    private final JdbcClient jdbc;

    public PriceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void add(Price price, String setBy) {
        jdbc.sql("INSERT INTO prices (sku, currency, unit_price, set_by, set_at) VALUES (:sku, :currency, :unitPrice, :setBy, :setAt)")
                .param("sku", price.sku())
                .param("currency", price.currency())
                .param("unitPrice", price.unitPrice())
                .param("setBy", setBy)
                .param("setAt", price.setAt())
                .update();
    }

    /** The prices of these SKUs, read at one moment. A SKU without a price in the currency is absent from the map. */
    public Map<String, BigDecimal> current(Collection<String> skus, String currency) {
        return jdbc.sql("""
                        SELECT DISTINCT ON (sku) sku, currency, unit_price, set_at FROM prices
                        WHERE sku IN (:skus) AND currency = :currency
                        ORDER BY sku, id DESC
                        """)
                .param("skus", skus)
                .param("currency", currency)
                .query(Price.class)
                .list().stream()
                .collect(Collectors.toMap(Price::sku, Price::unitPrice));
    }

    /** The price of the SKU in every currency it has one in. */
    public List<Price> current(String sku) {
        return jdbc.sql("""
                        SELECT DISTINCT ON (currency) sku, currency, unit_price, set_at FROM prices
                        WHERE sku = :sku
                        ORDER BY currency, id DESC
                        """)
                .param("sku", sku)
                .query(Price.class)
                .list();
    }
}
