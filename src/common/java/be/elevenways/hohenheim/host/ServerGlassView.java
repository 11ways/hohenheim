package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.plumage.component.StatusDotStatus;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * What a server's own screen shows of the server itself (board FO163 screen 1), every word already in the page
 * reader's language on the office clock: what a passer-by may read, never an app's address, a person or a secret.
 *
 * @param name      the server's name
 * @param address   its own address on the local network in words, or that it is not known
 * @param attention what needs attention, said first in one sentence; null when nothing does
 * @param started   the sentence of a server that just started, null otherwise
 * @param heading   the apps' heading: "Apps, 3 of 4 running"
 * @param apps      the apps shown, those needing attention first
 * @param more      the apps left out in words ("and 4 more, all running"), null when every app is shown
 * @param meters    Processor, Memory and each disk that matters, each with its figure in words
 * @param lately    the lines of what happened lately: backups, when it started, that nothing needs attention
 * @param manage    the foot's line: "Open lambik.example.be to manage this server"
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ServerGlassView(@NonNull String name, @NonNull String address, @Nullable String attention,
                              @Nullable String started, @NonNull String heading, @NonNull List<App> apps,
                              @Nullable String more, @NonNull List<Meter> meters, @NonNull List<String> lately,
                              @NonNull String manage) {

    /**
     * One app on the glass.
     *
     * @param state its state in words: "since 09:14", "starting", "stopped by itself at 13:48"
     * @param dot   its mark, destructive only for what needs attention
     */
    @HawkeyeClass
    public record App(@NonNull String key, @NonNull String name, @NonNull String state, @NonNull StatusDotStatus dot) {
    }

    /**
     * One figure beside its bar.
     *
     * @param figure    the figure in words ("21 of 64 GB"), or that it is not known
     * @param percent   how full the bar is, 0 to 100; null draws no bar
     * @param warningAt the percentage the bar warns from, null for a figure no rule judges
     * @param dangerAt  the percentage it is an error from, null for a figure no rule judges
     */
    @HawkeyeClass
    public record Meter(@NonNull String key, @NonNull String label, @NonNull String figure, @Nullable Integer percent,
                        @Nullable Integer warningAt, @Nullable Integer dangerAt) {
    }
}
