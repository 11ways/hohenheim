package be.elevenways.hohenheim.server.upstream.kinds;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.validation.validator.Range;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The settings that more than one upstream kind declares identically, and the one spelling of
 * their stored keys the dispatcher reads them by.
 *
 * AIDEV-NOTE: request_timeout used to be declared twice, and the two declarations
 * disagreed: the instance kind bound it to [1, 3600] while the address kind carried no
 * validator at all. Same stored key, same label, same help text, same runtime reader --
 * two different answers to "is 0 allowed" (the help text says it is) and to "is -5
 * allowed" (the runtime silently folds it to the 30s default). One home per setting is
 * what keeps that from happening again. The delay setting had the same shape three times
 * over (static, redirect, address) with no validator anywhere; it lives here too.
 */
public final class UpstreamSettings {

    /** The stored key of the per-route request timeout, in seconds. */
    public static final String REQUEST_TIMEOUT = "request_timeout";

    /** The stored key of the per-route idle timeout, in seconds; unset or 0 sets no idle limit of its own. */
    public static final String IDLE_TIMEOUT = "idle_timeout";

    /**
     * How long nothing may move on a request to a route whose request timeout is unset, in seconds: the proxy's
     * silence bound in its place (RouteEntry), never a limit on a request that keeps moving.
     */
    public static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 30;

    /** The stored key of the per-route artificial delay, in milliseconds. */
    public static final String DELAY = "delay";

    /**
     * The lower bound is the SENTINEL, not a floor: {@code RouteEntry.parseRequestTimeout}
     * maps 0 to Undertow's "no limit", which is what the help text promises for streaming,
     * gRPC and WebSocket backends. A negative value is refused rather than folded.
     */
    static final int REQUEST_TIMEOUT_MIN_SECONDS = 0;

    /** An hour: past this the value is a mistake, not a long-lived stream. */
    static final int REQUEST_TIMEOUT_MAX_SECONDS = 3600;

    /**
     * A minute: the delay holds a request before it is dispatched, so past this it outlasts
     * the default request timeout it precedes. Validators run on save only, so a stored
     * larger value still loads and is honoured until the site is next edited.
     */
    static final int DELAY_MAX_MILLIS = 60_000;

    private UpstreamSettings() {}

    /**
     * A fresh request-timeout field; each schema owns its own instance because
     * {@code Schema.addField} binds a field to its parent schema.
     *
     * The help text names the upper bound through a {@code max} ARGUMENT rather than
     * spelling the number, so the sentence and the validator cannot drift apart.
     */
    static @NonNull IntegerField requestTimeout() {
        return silenceBounded(REQUEST_TIMEOUT).build();
    }

    /** A fresh idle-timeout field, bounded as the request timeout is; no default, so unset sets no limit of its own. */
    static @NonNull IntegerField idleTimeout() {
        return silenceBounded(IDLE_TIMEOUT).build();
    }

    /** The shape of both timeouts: their help names the bound and the silence an unset request timeout keeps. */
    private static IntegerField.@NonNull Builder silenceBounded(@NonNull String key) {
        return bounded(key, "s", REQUEST_TIMEOUT_MIN_SECONDS, REQUEST_TIMEOUT_MAX_SECONDS)
            .help(HohenheimMicrocopy.HELP.of(key).withArg("max", REQUEST_TIMEOUT_MAX_SECONDS)
                .withArg("default", DEFAULT_REQUEST_TIMEOUT_SECONDS));
    }

    /** A fresh delay field, honoured generically by the dispatcher's per-route delay scheduler. */
    static @NonNull IntegerField delay() {
        return bounded(DELAY, "ms", 0, DELAY_MAX_MILLIS).inputName("delay_ms").build();
    }

    /** The one shape of these fields: a bounded integer whose label and help are keyed by its stored name. */
    private static IntegerField.@NonNull Builder bounded(@NonNull String key, @NonNull String suffix, int min,
                                                         int max) {
        return IntegerField.builder().name(key).suffix(suffix)
            .validator(Range.of(min, max))
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(key))
            .help(HohenheimMicrocopy.HELP.of(key).withArg("max", max));
    }
}
