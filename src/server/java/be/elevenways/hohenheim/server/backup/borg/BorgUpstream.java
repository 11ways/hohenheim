package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.dry.Dry;
import be.elevenways.protoblast.common.http.HttpMethod;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.server.net.FetchOutcome;
import be.elevenways.zenit.server.net.FetchRequest;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedFetcher;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whether the Borg the helper's image pins has aged or been followed by a newer 1.x at the place it is taken from:
 * what an administrator is told to look at, never an update Hohenheim makes by itself (ruling of 2026-12-17).
 *
 * AIDEV-NOTE: the pinned version and its source live in images/borg/Dockerfile alone (BORG_VERSION and its download
 * address); this reads them from the packaged context. When the pinned version came out is read from that same
 * source's releases, never kept here, so a new pin needs no edit beside the Dockerfile. A source that does not answer
 * says nothing: what was heard last stands, and before anything was heard nothing is said (in memory, so a restart
 * waits for the next daily read).
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgUpstream {

    /** How old a pinned release may be before it is said. */
    static final int MONTHS_OLD = 12;

    private static final Pattern VERSION = Pattern.compile("(?m)^ARG BORG_VERSION=([0-9]+(?:\\.[0-9]+)*)\\s*$");

    private static final Pattern SOURCE = Pattern.compile(
        "https://github\\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)/releases/download/");

    /** A release of the 1.x line: no beta, no release candidate. */
    private static final Pattern ONE_X = Pattern.compile("1\\.[0-9]+\\.[0-9]+");

    private static final PinnedFetcher FETCHER = PinnedFetcher.builder(OutboundUrlGuard.PUBLIC_INTERNET)
        .connectTimeout(Duration.ofSeconds(10))
        .deadline(Duration.ofSeconds(30))
        .maxBodyBytes(4L * 1024 * 1024)
        .redirects(PinnedFetcher.Redirects.handBack())
        .userAgent("Hohenheim")
        .build();

    /** What the source said last; null before it answered once. */
    private static volatile @Nullable Heard heard;

    private BorgUpstream() {
    }

    /**
     * The Borg the image pins.
     *
     * @param version    its version, as BORG_VERSION says it
     * @param repository the GitHub repository it is downloaded from ({@code borgbackup/borg})
     */
    public record Pinned(@NonNull String version, @NonNull String repository) {

        /** @return the address of the source's list of releases */
        public @NonNull String releases() {
            return "https://api.github.com/repos/" + this.repository + "/releases?per_page=100";
        }
    }

    /**
     * What the source said.
     *
     * @param at       when it answered
     * @param released when the pinned version came out there, null when its list does not name it
     * @param newer    the newest 1.x release newer than the pinned one, null for none
     */
    public record Heard(@NonNull Instant at, @Nullable Instant released, @Nullable String newer) {
    }

    /**
     * What an administrator is told.
     *
     * @param pinned   the pinned version
     * @param released when it came out, null when not known
     * @param old      whether that is more than {@link #MONTHS_OLD} months ago
     * @param newer    the newer 1.x the source has, null for none
     */
    public record Advice(@NonNull String pinned, @Nullable Instant released, boolean old, @Nullable String newer) {
    }

    /** @return the Borg the packaged image pins */
    public static @NonNull Pinned pinned() {
        return Packaged.PINNED;
    }

    /** The packaged Dockerfile's pin, read once: a jar does not change under a running server. */
    private static final class Packaged {
        static final Pinned PINNED = read();

        private static @NonNull Pinned read() {
            String path = RuntimeImages.RESOURCE_ROOT + BorgImage.BUILD_CONTEXT.substring("images/".length())
                + "/Dockerfile";
            try (InputStream in = BorgUpstream.class.getClassLoader().getResourceAsStream(path)) {
                if (in == null) {
                    throw new IllegalStateException("the packaged Borg image has no " + path);
                }
                return pinnedIn(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException unread) {
                throw new IllegalStateException("the packaged " + path + " could not be read", unread);
            }
        }
    }

    /** @return the pin a Dockerfile declares */
    static @NonNull Pinned pinnedIn(@NonNull String dockerfile) {
        Matcher version = VERSION.matcher(dockerfile);
        Matcher source = SOURCE.matcher(dockerfile);
        if (!version.find() || !source.find()) {
            throw new IllegalStateException("the Borg image's Dockerfile names no BORG_VERSION or no download source");
        }
        return new Pinned(version.group(1), source.group(1));
    }

    /** Asks the pinned Borg's source for its releases; one that does not answer changes nothing. */
    public static void read() {
        read(pinned().releases());
    }

    /**
     * Asks a list of releases in the source's form and keeps what it says of the pinned version.
     *
     * @return what was heard, null when the source did not answer as a list of releases
     */
    public static @Nullable Heard read(@NonNull String releases) {
        try {
            FetchOutcome.Fetched fetched = FETCHER.fetch(new FetchRequest(HttpMethod.GET, releases,
                Map.of("Accept", List.of("application/vnd.github+json")), null))
                .requireResponse("Borg's releases");
            if (fetched.status() != 200) {
                throw new IOException("HTTP " + fetched.status());
            }
            Object answer = new Dry().parse(new String(fetched.body(), StandardCharsets.UTF_8));
            if (!(answer instanceof List<?> listed)) {
                throw new IOException("no list of releases");
            }
            Heard now = judged(pinned().version(), listed, Now.instant());
            heard = now;
            return now;
        } catch (IOException | RuntimeException unanswered) {
            Blast.log("BORG: the releases at", releases, "were not read -", unanswered.getMessage());
            return null;
        }
    }

    /** @return what a list of releases says of the pinned version: when it came out, and a newer 1.x */
    static @NonNull Heard judged(@NonNull String pinned, @NonNull List<?> releases, @NonNull Instant at) {
        Instant released = null;
        String newer = null;
        for (Object each : releases) {
            Map<String, Object> release = RawValues.map(each);
            String tag = String.valueOf(release.get("tag_name"));
            if (Boolean.TRUE.equals(release.get("draft")) || Boolean.TRUE.equals(release.get("prerelease"))
                    || !ONE_X.matcher(tag).matches()) {
                continue;
            }
            if (tag.equals(pinned)) {
                released = instant(release.get("published_at"));
            } else if (compare(tag, pinned) > 0 && (newer == null || compare(tag, newer) > 0)) {
                newer = tag;
            }
        }
        return new Heard(at, released, newer);
    }

    /** @return what an administrator is told now, null when nothing is heard or nothing is to be said */
    public static @Nullable Advice advice(@NonNull Instant now) {
        Heard last = heard;
        return last == null ? null : advised(pinned().version(), last, now);
    }

    /** @return what is told of a pinned version from what its source said, null when nothing is to be said */
    static @Nullable Advice advised(@NonNull String pinned, @NonNull Heard said, @NonNull Instant now) {
        boolean old = said.released() != null && said.released().atZone(ZoneOffset.UTC).plusMonths(MONTHS_OLD)
            .toInstant().isBefore(now);
        return old || said.newer() != null ? new Advice(pinned, said.released(), old, said.newer()) : null;
    }

    /** @return how two dotted versions order, number by number */
    static int compare(@NonNull String a, @NonNull String b) {
        String[] left = a.split("\\.");
        String[] right = b.split("\\.");
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            int x = i < left.length ? Integer.parseInt(left[i]) : 0;
            int y = i < right.length ? Integer.parseInt(right[i]) : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    private static @Nullable Instant instant(@Nullable Object text) {
        try {
            return text instanceof String written ? Instant.parse(written) : null;
        } catch (RuntimeException unreadable) {
            return null;
        }
    }
}
