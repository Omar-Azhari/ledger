package dev.ledger.common;

import java.util.List;

/** Offset pagination envelope. {@code size} is capped by {@link #clampSize(Integer)}. */
public record PageResult<T>(List<T> items, int page, int size, long total) {

    public static final int MAX_SIZE = 100;

    public static int clampSize(Integer size) {
        if (size == null) {
            return 25;
        }
        return Math.max(1, Math.min(MAX_SIZE, size));
    }

    public static int clampPage(Integer page) {
        return page == null ? 0 : Math.max(0, Math.min(10_000, page));
    }
}
