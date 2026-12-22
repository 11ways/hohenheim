package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * THE vocabulary of what a preflight check found: every detail a battery stores is one of these, worded by the
 * catalog entry {@code finding_<token>} (scope {@code host_check}) beside the check's name and fix.
 *
 * AIDEV-NOTE: the token is the member's name in lower case and is STORED on each check entry (with its arguments),
 * so renaming a member makes rows written before read as their stored text, never as another finding. The arguments
 * are the probe's evidence and are stored typed: a count or a size as its whole number (the catalog words it, a size
 * through {@code :bytes}), everything else as text (a version, a uid map, an error message), except the argument
 * named {@value #FAILURE_ARG}, which is a {@link HostProbe.FailureKind} token and reads as that failure's words. A row
 * that stored an argument named in {@link #NUMBER_ARGS} as text (written before evidence was typed) reads as its
 * stored detail, never as a number guessed from the text.
 * HostCheckAndAdmitJourneyTest binds every member to copy in en and nl, so a new finding fails the build until it is
 * worded.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public enum PreflightFinding {

    DAEMON_UNREACHABLE(true),
    DOCKER_REACHABLE,
    INCUS_REACHABLE,
    API_VERSION,
    API_VERSION_UNREADABLE(true),
    PROBE_IMAGE_UNOBTAINABLE,
    KERNEL_PROBE_EXEC_FAILED,
    KERNEL_PROBE_ANSWERED,
    PROBE_CONTAINER_FAILED,
    PROBE_INSTANCE_FAILED,
    PROBE_UNANSWERED(true),
    USERNS_UNREADABLE(true),
    USERNS_REMAPPED,
    USERNS_IDENTITY,
    USERNS_IDENTITY_INCUS,
    LSM_CONFINED,
    LSM_NONE,
    LSM_UNCONFINED,
    PIDS_DELEGATED,
    PIDS_NOT_DELEGATED,
    PIDS_LIMIT,
    SECCOMP_FILTERING,
    SECCOMP_OFF,
    NO_NEW_PRIVS_SET,
    NO_NEW_PRIVS_UNSET,
    NETWORK_ROOM,
    NETWORK_ROOM_LOW,
    NETWORK_EXHAUSTED,
    NFT_APPLIED,
    NFT_REFUSED,
    NFT_NOT_READ_BACK,
    NFT_PROBE_FAILED,
    KERNEL_LANE_NO_SSH,
    KERNEL_LANE_UNBUILDABLE,
    RESOURCES_MEASURED,
    RESOURCES_NO_MEMORY,
    RESOURCES_UNREADABLE(true),
    TRUSTED,
    NOT_TRUSTED,
    DRIVERS,
    DRIVERS_NO_LXC,
    STORAGE_POOLS,
    STORAGE_NONE_CREATED,
    STORAGE_UNLISTED(true),
    BRIDGE_PRESENT,
    BRIDGE_MISSING,
    NETWORKS_UNLISTED(true),
    ACL_ENFORCEABLE,
    ACL_NOT_READ_BACK,
    ACL_REFUSED,
    LAN_PARENT_ADMITTED,
    LAN_PARENT_ABSENT,
    LAN_PARENT_MANAGED,
    LAN_PARENT_UNSUPPORTED,
    LAN_PARENT_DOWN,
    LAN_PARENT_UNREADABLE(true),
    LAN_PARENT_BRIDGE_PORT,
    HELPER_LEVEL,
    HELPER_MISSING,
    HELPER_OLDER,
    HELPER_UNGRANTED,
    HELPER_UPDATE_AVAILABLE,
    HELPER_WITHOUT_AREAS,
    /** A helper that does all a server needs, too old for the reads its heartbeat asks (its drives, their health). */
    HELPER_READS_OLDER,
    /** A helper that does all a server needs, too old to install the programs it lacks: {@code action} is refused. */
    HELPER_INSTALL_OLDER(false, ServerPrograms.INSTALL_ACTION),
    /** A helper that does all a server needs, too old to keep a card given whole apart: giving one is refused. */
    HELPER_DEVICES_OLDER,
    VOLUME_ACCOUNTING_ON,
    VOLUME_ACCOUNTING_OFF,
    /** A btrfs volume root counts, but not keeping its count: no size limit on it holds until it is counted again. */
    VOLUME_ACCOUNTING_UNCOUNTED,
    /** A btrfs volume root counts, but whether it keeps its count could not be read: no limit is known to hold. */
    VOLUME_ACCOUNTING_UNKNOWN,
    /** Every btrfs storage pool of an Incus server keeps its count, so the size limits of its roots hold. */
    POOL_ACCOUNTING_KEPT,
    /** A btrfs storage pool does not keep its count: no root size limit on it holds until it is counted again. */
    POOL_ACCOUNTING_UNCOUNTED,
    /** Whether a btrfs storage pool keeps its count could not be read: no root size limit there is known to hold. */
    POOL_ACCOUNTING_UNKNOWN;

    private final boolean unanswered;

    private final @Nullable Microcopy action;

    PreflightFinding() {
        this(false);
    }

    PreflightFinding(boolean unanswered) {
        this(unanswered, null);
    }

    /** @param action the operation the finding's words name as {@code {$action}}, null for one naming none */
    PreflightFinding(boolean unanswered, @Nullable Microcopy action) {
        this.unanswered = unanswered;
        this.action = action;
    }

    /**
     * Whether this finding says the check's question was asked and not answered (the daemon did not answer, a read
     * failed), rather than what the host is: such a check fails, and is said as not answered.
     */
    public boolean unanswered() {
        return this.unanswered;
    }

    /** The stored check entry's key holding the finding's token. */
    public static final String TOKEN_KEY = "finding";

    /** The stored check entry's key holding the finding's arguments. */
    public static final String ARGS_KEY = "finding_args";

    /** The argument that is a probe failure token, read as that failure's words. */
    public static final String FAILURE_ARG = "failure";

    /** The arguments that are whole numbers (a count, a size in bytes), which the catalog words in the reader's form. */
    public static final Set<String> NUMBER_ARGS = Set.of("count", "cpus", "memory", "free");

    /** @return the token stored on a check entry */
    public @NonNull String token() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    /** @return this finding's catalog entry, without its arguments */
    public @NonNull Microcopy copy() {
        return HohenheimMicrocopy.HOST_CHECK.of("finding_" + this.token());
    }

    /**
     * @param args name/value pairs, in that order; a value under a {@link #NUMBER_ARGS} name is its whole number, or
     *             null when the probe did not measure it (the argument is then left out)
     * @return this finding with its evidence
     * @throws IllegalArgumentException when a number argument is not a whole number
     */
    public @NonNull Found with(@NonNull Object... args) {
        Map<String, Object> named = new LinkedHashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            String name = String.valueOf(args[i]);
            Object value = args[i + 1];
            if (NUMBER_ARGS.contains(name)) {
                if (value == null) {
                    continue;
                }
                if (!(value instanceof Long || value instanceof Integer)) {
                    throw new IllegalArgumentException("Evidence '" + name + "' of " + this
                        + " is a whole number, got " + value);
                }
                named.put(name, ((Number) value).longValue());
            } else {
                named.put(name, String.valueOf(value));
            }
        }
        return new Found(this, named);
    }

    /** @return the member stored as this token, or null for a token this build does not know */
    public static @Nullable PreflightFinding ofToken(@Nullable Object token) {
        return StoredEnum.fromStored(values(), PreflightFinding::token, Texts.stringOrNull(token),
            "check finding", "a server's checks");
    }

    /**
     * A stored check's detail in words.
     *
     * @param token  the stored finding token, null on a hand-written or pre-finding entry
     * @param args   the stored arguments
     * @param stored the stored detail text, read verbatim when the token names no finding this build declares
     */
    public static @NonNull Microcopy wordsOf(@Nullable Object token, @Nullable Object args, @NonNull String stored) {
        PreflightFinding finding = ofToken(token);
        if (finding == null) {
            return Microcopy.literal(stored);
        }
        Map<String, Object> named = new LinkedHashMap<>();
        if (args instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> arg : map.entrySet()) {
                String name = String.valueOf(arg.getKey());
                if (!NUMBER_ARGS.contains(name)) {
                    named.put(name, String.valueOf(arg.getValue()));
                } else if (arg.getValue() instanceof Number number) {
                    named.put(name, number.longValue());
                } else {
                    // Stored before evidence was typed: its detail text is what it said.
                    return Microcopy.literal(stored);
                }
            }
        }
        return new Found(finding, named).words();
    }

    /**
     * One finding with the evidence it was found on.
     *
     * @param args the evidence by argument name: a whole number under a {@link #NUMBER_ARGS} name, else text
     */
    public record Found(@NonNull PreflightFinding finding, @NonNull Map<String, Object> args) {

        public Found {
            args = Collections.unmodifiableMap(new LinkedHashMap<>(args));
        }

        /** @return the finding in words, its evidence filled in, and the operation it names */
        public @NonNull Microcopy words() {
            Microcopy words = this.finding.copy();
            if (this.finding.action != null) {
                words = words.withArg("action", this.finding.action);
            }
            for (Map.Entry<String, Object> arg : this.args.entrySet()) {
                String name = arg.getKey();
                String text = String.valueOf(arg.getValue());
                words = FAILURE_ARG.equals(name) ? words.withArg(name, HostProbe.FailureKind.labelOf(text))
                    : arg.getValue() instanceof Number number ? words.withArg(name, number)
                    : words.withArg(name, text);
            }
            return words;
        }

        /** @return the finding in the installation's default content locale, the text a stored detail carries */
        public @NonNull String text() {
            return HohenheimViolations.textOf(this.words());
        }
    }
}
