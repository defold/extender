package com.defold.extender.remote.operator;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Touch API bearer token from {@code token-file}, re-read at most every {@link #REFRESH_INTERVAL}.
 *
 * <p>Kubernetes rotates a mounted Secret by swapping a symlink, so a plain periodic re-read picks
 * up the new value; the operator keeps accepting the previous token for {@link #OPERATOR_GRACE},
 * far longer than the refresh interval. If a re-read fails the last good token is
 * kept; once re-reads have failed for the grace period the operator may reject it, so that is logged as ERROR.
 * Ages use a monotonic clock, so wall-clock steps (NTP, VM resume) can't stall refreshes.
 *
 * <p>Application Security Requirement: the token never appears in {@link #toString()}, exceptions
 * or logs, is size-capped, and is restricted to RFC 6750 b64token characters so it can't inject
 * header content.
 */
public final class TokenProvider {

    /** Matches the operator's own re-read interval for the same Secret. */
    static final Duration REFRESH_INTERVAL = Duration.ofSeconds(10);
    /** How long the operator keeps accepting the previous token after a rotation. */
    static final Duration OPERATOR_GRACE = Duration.ofMinutes(2);
    /** Failures are logged at most this often. */
    static final Duration LOG_INTERVAL = Duration.ofMinutes(1);
    static final int MAX_BYTES = 8 * 1024;
    private static final Pattern B64TOKEN = Pattern.compile("[A-Za-z0-9\\-._~+/]+=*");
    private static final Logger log = LoggerFactory.getLogger(TokenProvider.class);

    private final Path file;
    private final LongSupplier nanoTime;
    private final long refreshNanos;
    private final Object lock = new Object();
    private volatile Snapshot snapshot;
    /** Time of the last logged failure; guarded by {@link #lock}. */
    private Long loggedAt;

    public TokenProvider(Path file) {
        this(file, System::nanoTime, REFRESH_INTERVAL);
    }

    TokenProvider(Path file, LongSupplier nanoTime, Duration refreshInterval) {
        this.file = Objects.requireNonNull(file, "file");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.refreshNanos = Objects.requireNonNull(refreshInterval, "refreshInterval").toNanos();
        try {
            long now = nanoTime.getAsLong();
            this.snapshot = new Snapshot(read(), null, now);
        } catch (IOException e) {
            // Fail fast at startup; the message names the file and the problem, never the content.
            throw new IllegalStateException("cannot read operator token from " + file + ": " + e, e);
        }
    }

    /** The current token; never null or blank. */
    public String token() {
        Snapshot current = snapshot;
        long now = nanoTime.getAsLong();
        if (now - current.checkedAt < refreshNanos) {
            return current.token;
        }
        synchronized (lock) {
            current = snapshot;
            if (now - current.checkedAt < refreshNanos) {
                return current.token;
            }
            try {
                snapshot = new Snapshot(read(), null, now);
            } catch (IOException e) {
                // A failure before a long time without reads says nothing about that time.
                boolean continued = current.failingSince != null && now - current.checkedAt < OPERATOR_GRACE.toNanos();
                long failingSince = continued ? current.failingSince : now;
                Duration failing = Duration.ofNanos(now - failingSince);
                if (loggedAt == null || now - loggedAt >= LOG_INTERVAL.toNanos()) {
                    loggedAt = now;
                    if (failing.compareTo(OPERATOR_GRACE) >= 0) {
                        log.error("Cannot re-read operator token from {} ({}) for {}s; the operator may reject the kept token",
                                file, e.toString(), failing.toSeconds());
                    } else {
                        log.warn("Cannot re-read operator token from {} ({}); keeping the previous token", file, e.toString());
                    }
                }
                snapshot = new Snapshot(current.token, failingSince, now);
            }
            return snapshot.token;
        }
    }

    private String read() throws IOException {
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file)) {
            bytes = in.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) {
            throw new IOException("token file is larger than " + MAX_BYTES + " bytes");
        }
        String value = new String(bytes, StandardCharsets.US_ASCII).strip();
        if (value.isEmpty()) {
            throw new IOException("token file is empty");
        }
        if (!B64TOKEN.matcher(value).matches()) {
            throw new IOException("token contains characters not allowed in a bearer token");
        }
        return value;
    }

    @Override
    public String toString() {
        return "TokenProvider[file=" + file + ", token=<redacted>]";
    }

    /** Holder without a revealing toString (a record would print the token). */
    private static final class Snapshot {
        private final String token;
        /** When re-reads began to fail; null if the last one succeeded. */
        private final Long failingSince;
        /** When the file was last tried. */
        private final long checkedAt;

        private Snapshot(String token, Long failingSince, long checkedAt) {
            this.token = token;
            this.failingSince = failingSince;
            this.checkedAt = checkedAt;
        }

        @Override
        public String toString() {
            return "Snapshot[token=<redacted>]";
        }
    }
}
