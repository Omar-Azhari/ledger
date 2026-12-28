package dev.ledger.common;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Currency scale registry, loaded from the {@code currencies} table. */
@Component
public class Currencies {

    public record Currency(String code, int scale, String name) {
    }

    private final JdbcClient jdbc;
    private volatile Map<String, Currency> byCode;

    public Currencies(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private Map<String, Currency> load() {
        Map<String, Currency> local = byCode;
        if (local == null) {
            Map<String, Currency> map = new LinkedHashMap<>();
            jdbc.sql("SELECT code, scale, name FROM currencies ORDER BY code")
                    .query((rs, n) -> new Currency(rs.getString(1), rs.getInt(2), rs.getString(3)))
                    .list()
                    .forEach(c -> map.put(c.code(), c));
            local = Map.copyOf(map);
            byCode = local;
        }
        return local;
    }

    public List<Currency> all() {
        return load().values().stream().sorted((a, b) -> a.code().compareTo(b.code())).toList();
    }

    public Currency require(String code, String field) {
        Currency c = code == null ? null : load().get(code.trim().toUpperCase());
        if (c == null) {
            throw ApiException.field(field, "Unsupported currency. Supported: " + String.join(", ", load().keySet()) + ".");
        }
        return c;
    }

    public boolean exists(String code) {
        return code != null && load().containsKey(code);
    }

    public int scale(String code) {
        Currency c = load().get(code);
        if (c == null) {
            throw new IllegalStateException("unknown currency " + code);
        }
        return c.scale();
    }
}
