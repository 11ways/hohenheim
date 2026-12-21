package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.proxy.signal.RequestSignal.Answer;
import be.elevenways.hohenheim.server.proxy.signal.RequestSignal.Outcome;
import be.elevenways.protoblast.common.registry.Registry;
import io.undertow.util.HttpString;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE registry of what a request to a served site can say about who sent it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RequestSignals {

    public static final Registry<RequestSignal> REGISTRY = Registry.autoLoaded(HohenheimIds.id("request_signal"));

    private RequestSignals() {
    }

    /** Compile-time discovery hook (BlastAutoLoadInit). */
    public static void register(RequestSignal signal) {
        REGISTRY.add(signal.id(), signal);
    }

    /** What the one signal that judged a request found. */
    public record Judged(@NonNull RequestSignal signal, @NonNull Outcome outcome) {
    }

    /**
     * What a request and its answer say: the first signal that names an event, so one request is never two events.
     *
     * @param path the canonical path the visitor asked for
     * @return null when no signal watched the request
     */
    public static @Nullable Judged judge(@NonNull HttpString method, @NonNull String path, @NonNull Answer answer) {
        Judged untold = null;
        for (RequestSignal signal : REGISTRY) {
            Outcome outcome = signal.watches(method, path) ? signal.judge(method, answer) : null;
            if (outcome == null) {
                continue;
            }
            if (outcome.eventType() != null) {
                return new Judged(signal, outcome);
            }
            untold = new Judged(signal, outcome);
        }
        return untold;
    }
}
