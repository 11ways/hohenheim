package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.proxy.signal.RequestSignal.Answer;
import be.elevenways.hohenheim.server.proxy.signal.RequestSignal.Outcome;
import be.elevenways.protoblast.common.registry.Registry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToIntFunction;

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
     * What a request and its answer say: the gravest event a signal names, so one request is never two events and a light
     * suspicion never hides an attack.
     *
     * @param weights what an event type weighs
     * @param counted which questions were counted already
     * @return null when no signal watched the request; an outcome that names no event when what it says was counted
     *         before, or is not known
     */
    public static @Nullable Judged judge(@NonNull Asked asked, @NonNull Answer answer,
                                         @NonNull ToIntFunction<String> weights, @NonNull AskedBefore counted) {
        List<Judged> events = new ArrayList<>();
        Judged untold = null;
        for (RequestSignal signal : REGISTRY) {
            Outcome outcome = signal.watches(asked) ? signal.judge(asked, answer) : null;
            if (outcome != null) {
                untold = new Judged(signal, Outcome.UNKNOWN);
                if (outcome.eventType() != null) {
                    events.add(new Judged(signal, outcome));
                }
            }
        }
        // Of two that weigh the same, the one that counts each time says more than the one that counts once.
        events.sort(Comparator.comparingInt((Judged one) -> weights.applyAsInt(one.outcome().eventType())).reversed()
            .thenComparing(one -> one.signal().countedOnce(asked) != null));
        for (Judged one : events) {
            if (!counted.isRepeat(asked, answer.elsewhere(), one.signal())) {
                return one;
            }
        }
        return untold;
    }
}
