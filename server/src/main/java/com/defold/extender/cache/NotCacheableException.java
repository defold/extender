package com.defold.extender.cache;

import java.util.Locale;

/** An extension has an input the cache keys do not cover, so it takes the regular compilation path. */
public class NotCacheableException extends Exception {
    public enum Reason {
        ENVIRONMENT, COMMAND, FLAG, TIME_OR_INCLUDE_MARKER, FILE, HOME, IO_ERROR, PROBE_TIMEOUT, PROBE_FAILED, UNCOVERED_HEADER,
        UNEXPECTED_MEMBERS, TOO_LARGE, STORE_FAILED;

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final Reason reason;

    public NotCacheableException(Reason reason, String detail) {
        super(detail);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
