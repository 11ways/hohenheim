package be.elevenways.hohenheim.traffic.map;

import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.zenit.common.orm.field.StorageKeyed;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE vocabulary of where this server stops somebody. Its keys name the sources of what is told of it: in the store of
 * what was stopped followed by the visitor's country, in a live frame alone, beside the sites' own sources, since none
 * of these is an answered request of a site.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum StoppedAt implements StorageKeyed {

    /** An attack a site answered: told live by its own request, counted here for the totals alone. */
    SITE("attack", HitVerdict.ATTACK, false),
    /** A login that failed at SSH or SFTP. */
    SSH("ssh", HitVerdict.ATTACK, true),
    /** A request or a connection of an address banned before, refused by the proxy. */
    DOOR("door", HitVerdict.DOOR, true),
    /** An address banned over what it did here; its hit has the ban's hours in the method's place ({@link Banned}). */
    BAN("ban", HitVerdict.BANNED, true),
    /** What the kernel dropped: packets, in the place of the bytes, one hit for each reading of a rule. */
    KERNEL("kernel", null, true);

    /** The path an SSH login under a name this server does not have is told with, and any other. */
    public static final String UNKNOWN_NAME = "unknown_name";
    public static final String SIGN_IN = "sign_in";

    private final @NonNull String key;
    private final @Nullable HitVerdict verdict;
    private final boolean live;

    StoppedAt(@NonNull String key, @Nullable HitVerdict verdict, boolean live) {
        this.key = key;
        this.verdict = verdict;
        this.live = live;
    }

    @Override
    public @NonNull String storageKey() {
        return this.key;
    }

    /**
     * Who was banned and why, told in the visitor's place of a live hit: whoever is shown no visitors is told neither.
     */
    public record Banned(@NonNull String visitor, @NonNull String reason) {

        public @NonNull String spelled() {
            return this.visitor + ' ' + this.reason;
        }

        static @NonNull Banned parse(@NonNull String spelled) {
            int space = spelled.indexOf(' ');
            return space < 0 ? new Banned(spelled, "") : new Banned(spelled.substring(0, space), spelled.substring(space + 1));
        }
    }

    /** @return what a hit of it is judged, null for one that is nobody's request */
    public @Nullable HitVerdict verdict() {
        return this.verdict;
    }

    /** @return whether a live frame carries it as a source of its own */
    public boolean live() {
        return this.live;
    }

    /** @return the place a live frame's source names, null for a site's own source */
    public static @Nullable StoppedAt ofSource(@NonNull String source) {
        int slash = source.indexOf('/');
        String named = slash < 0 ? source : source.substring(0, slash);
        return BlastCollection.first(values(), place -> place.live && place.key.equals(named));
    }

    /** @return the kernel's rule a source names after its place, empty when it names none */
    static @NonNull String ruleOf(@NonNull String source) {
        return source.substring(source.indexOf('/') + 1);
    }

    /** @return the place of this storage key */
    public static @Nullable StoppedAt ofKey(@NonNull String key) {
        return BlastCollection.first(values(), place -> place.key.equals(key));
    }
}
