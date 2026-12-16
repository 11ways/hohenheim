package be.elevenways.hohenheim.server.host.pool;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * THE verbs a disk pool may offer: what an operator or the server_pool_set tool asks of a pool, each type saying
 * which it offers ({@link DiskPoolType#verbs}).
 *
 * AIDEV-NOTE: a growing vocabulary (the joined type brings take_out, move, open_without and finish), declared here
 * only; the tool's action tokens are these. Each verb arrives through its own operation, never as a stored token, so
 * there is no lookup by token and no registry: a verb a type does not list is refused by the shell before the type is
 * asked (DiskPools.refusalOf).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolVerbs {

    /**
     * One verb.
     *
     * @param token      what the tool's action says, and {@code pool_verb_<token>} its words
     * @param refusedKey the words its preview's refusals are said in, null for a verb that is refused by throwing
     */
    public record Verb(@NonNull String token, @Nullable String refusedKey) {
    }

    /** A pool made from drives. */
    public static final Verb MAKE = new Verb("make", "pool_preview_refused");

    /** One drive of a pool replaced by another. */
    public static final Verb REPLACE = new Verb("replace", "pool_replace_refused");

    /** Drives added to a pool, which grows over them. */
    public static final Verb ADD = new Verb("add", "pool_add_refused");

    /** A pool's spare reserve switched on or off. */
    public static final Verb RESERVE = new Verb("reserve", null);

    /** A pool taken apart on request. */
    public static final Verb TAKE_APART = new Verb("take_apart", null);

    /** A closed pool opened without one of its drives, which is away; it joins again by itself once back. */
    public static final Verb OPEN_WITHOUT = new Verb("open_without", null);

    /** One drive of a pool checked now, beside its schedule. */
    public static final Verb CHECK = new Verb("check", null);

    /** The running check of one drive of a pool stopped. */
    public static final Verb STOP_CHECK = new Verb("stop_check", null);

    private DiskPoolVerbs() {
    }
}
