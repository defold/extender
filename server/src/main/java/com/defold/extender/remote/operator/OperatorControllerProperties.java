package com.defold.extender.remote.operator;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.convert.DurationUnit;

/**
 * {@code extender.operator.controller.*}. Only bound when the operator controller is enabled.
 *
 * <p>Validated in the constructor rather than with {@code @Validated}: the router ships no Bean
 * Validation provider, and without one Spring silently skips constraint annotations. A failure here
 * makes the router fail to start with the offending property in the message.
 *
 * <p>{@code url} is normalized to {@code scheme://authority} (lower-case scheme, no trailing slash) so
 * callers can append {@code /v1/...}. Plain http is allowed: the touch API is plain HTTP on 8090 (the
 * operator's default). Durations without a unit are seconds.
 *
 * <p>{@code poll-interval} also limits how often running builds touch their builder, so it has to stay well
 * below the idle time after which the operator scales a builder down.
 *
 * <p>{@code wait-timeouts.<instanceId>} overrides {@code wait-timeout} for single builders (e.g. a
 * cold Android builder that needs a new node and a large image pull). Ids that match no controlled
 * builder are logged as a WARN at startup. Clients give up 20 minutes after submitting a build by default
 * ({@code com.defold.extender.client.build-wait-timeout}), so the wait and the build have to fit into that.
 * A builder that stops being ready while the build is queued for a thread is waited for again, at most twice.
 */
@ConfigurationProperties(OperatorControllerProperties.PREFIX)
public record OperatorControllerProperties(
        boolean enabled,
        URI url,
        @DefaultValue(DEFAULT_TOKEN_FILE) Path tokenFile,
        @DefaultValue("15m") @DurationUnit(ChronoUnit.SECONDS) Duration waitTimeout,
        @DefaultValue("2s") @DurationUnit(ChronoUnit.SECONDS) Duration pollInterval,
        @DefaultValue("10s") @DurationUnit(ChronoUnit.SECONDS) Duration stateCacheTtl,
        // Raw strings: @DurationUnit doesn't reach map values, so a bare number would bind as milliseconds.
        Map<String, String> waitTimeouts) {

    public static final String PREFIX = "extender.operator.controller";
    static final String DEFAULT_TOKEN_FILE = "/var/run/secrets/extender-operator/token";
    /** Far above any sensible value, and safe to convert to nanoseconds. */
    private static final Duration MAX_DURATION = Duration.ofDays(30);
    private static final Set<String> SCHEMES = Set.of("http", "https");

    public OperatorControllerProperties {
        validateUrl(url);
        url = URI.create(url.getScheme().toLowerCase(Locale.ROOT) + "://" + url.getRawAuthority());
        validateTokenFile(tokenFile);
        requirePositive("wait-timeout", waitTimeout);
        requirePositive("poll-interval", pollInterval);
        requirePositive("state-cache-ttl", stateCacheTtl);
        if (pollInterval.compareTo(waitTimeout) >= 0) {
            throw invalid("poll-interval", "must be shorter than wait-timeout (" + waitTimeout + ")");
        }
        waitTimeouts = waitTimeouts == null ? Map.of() : Map.copyOf(waitTimeouts);
        for (Map.Entry<String, Duration> e : parse(waitTimeouts).entrySet()) {
            String name = "wait-timeouts." + e.getKey();
            requirePositive(name, e.getValue());
            if (pollInterval.compareTo(e.getValue()) >= 0) {
                throw invalid(name, "must be longer than poll-interval (" + pollInterval + ")");
            }
        }
    }

    /** {@code wait-timeouts} as durations (validated at startup, so this can't fail). */
    public Map<String, Duration> waitTimeoutOverrides() {
        return parse(waitTimeouts);
    }

    /** The wait timeout for one builder: its override, else {@code wait-timeout}. */
    public Duration waitTimeoutFor(String instanceId) {
        return waitTimeoutOverrides().getOrDefault(instanceId, waitTimeout);
    }

    private static Map<String, Duration> parse(Map<String, String> raw) {
        Map<String, Duration> parsed = new HashMap<>(raw.size());
        raw.forEach((id, value) -> {
            try {
                parsed.put(id, DurationStyle.detectAndParse(value.trim(), ChronoUnit.SECONDS));
            } catch (IllegalArgumentException e) {
                throw invalid("wait-timeouts." + id, "is not a duration: '" + value + "'");
            }
        });
        return Map.copyOf(parsed);
    }

    private static void validateUrl(URI url) {
        if (url == null) {
            throw invalid("url", "is required");
        }
        String scheme = url.getScheme() == null ? "" : url.getScheme().toLowerCase(Locale.ROOT);
        if (!SCHEMES.contains(scheme)) {
            throw invalid("url", "scheme must be http or https, got '" + url.getScheme() + "'");
        }
        if (url.getHost() == null || url.getHost().isEmpty()) {
            throw invalid("url", "must have a host");
        }
        if (url.getPort() == 0 || url.getPort() > 65535) {
            throw invalid("url", "port must be 1-65535, got " + url.getPort());
        }
        // Credentials belong in token-file; a URL with userinfo would leak them into logs.
        if (url.getRawUserInfo() != null) {
            throw invalid("url", "must not contain user info");
        }
        if (url.getRawQuery() != null || url.getRawFragment() != null) {
            throw invalid("url", "must not contain a query or fragment");
        }
        String path = url.getRawPath();
        if (path != null && !path.isEmpty() && !path.equals("/")) {
            throw invalid("url", "must be a base URL without a path");
        }
    }

    private static void validateTokenFile(Path tokenFile) {
        if (tokenFile == null) {
            throw invalid("token-file", "is required");
        }
        if (!Files.isRegularFile(tokenFile) || !Files.isReadable(tokenFile)) {
            throw invalid("token-file", "'" + tokenFile + "' is not a readable file");
        }
    }

    private static void requirePositive(String name, Duration value) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw invalid(name, "must be a positive duration, got " + value);
        }
        if (value.compareTo(MAX_DURATION) > 0) {
            throw invalid(name, "must be at most " + MAX_DURATION.toDays() + " days, got " + value);
        }
    }

    private static IllegalArgumentException invalid(String property, String problem) {
        return new IllegalArgumentException(PREFIX + "." + property + " " + problem);
    }
}
