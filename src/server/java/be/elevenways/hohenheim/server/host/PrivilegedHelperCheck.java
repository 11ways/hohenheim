package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * The host check that says whether a server's privileged helper does what this controller asks of it: asked at start
 * of the controller's own machine and with every Check again, stored beside the battery's checks, read on the
 * server's page and in the attention list.
 *
 * AIDEV-NOTE: a deploy swaps the jar and never the root-owned helper, so after an upgrade the helper may be older than
 * the controller or absent (R10 N0). The check never updates it: a missing or older one is a warning carrying the one
 * command that brings it level from the deployed jar ({@link PrivilegedHelper#levelCommand}), and a verb it cannot do
 * is refused in words where it is called ({@link PrivilegedHelper#snippet}). A root controller needs no helper, and
 * the check says nothing there: its entry is taken away.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class PrivilegedHelperCheck {

    /** The check's stored name. */
    public static final String NAME = "privileged_helper";

    private PrivilegedHelperCheck() {
    }

    /**
     * @param standing what the server's helper answered, null for a root shell
     * @return the check of a server with one storage area, null where it says nothing (a root shell)
     */
    public static HostPreflight.@Nullable Check of(PrivilegedHelper.@Nullable Standing standing,
                                                   @NonNull String command) {
        return of(standing, command, PrivilegedHelper.needed());
    }

    /**
     * @param needed the helper version the server needs ({@link StorageAreas#helperNeeded}): more for one keeping
     *               folders on areas beside its first or on a kind that came with a later helper
     * @return the check, null where it says nothing (a root shell)
     */
    public static HostPreflight.@Nullable Check of(PrivilegedHelper.@Nullable Standing standing,
                                                   @NonNull String command, int needed) {
        return of(standing, command, needed, List.of());
    }

    /**
     * @param lacking the roots of the server's areas beside its first that its level helper does not confine its
     *                verbs to (it was installed without them), each refused there until it is installed with them
     * @return the check, null where it says nothing (a root shell)
     */
    public static HostPreflight.@Nullable Check of(PrivilegedHelper.@Nullable Standing standing,
                                                   @NonNull String command, int needed,
                                                   @NonNull List<String> lacking) {
        return of(standing, command, needed, lacking, 0, 0, 0);
    }

    /**
     * @param reads    the helper version the server's heartbeat reads want, 0 for none
     * @param installs the helper version its Install what is missing needs, 0 when nothing installable is missing
     * @return the check, null where it says nothing (a root shell)
     */
    public static HostPreflight.@Nullable Check of(PrivilegedHelper.@Nullable Standing standing,
                                                   @NonNull String command, int needed,
                                                   @NonNull List<String> lacking, int reads, int installs) {
        return of(standing, command, needed, lacking, reads, installs, 0);
    }

    /**
     * AIDEV-NOTE: THE one home deciding what a server's read says of its helper, beside what its work needs: a helper
     * level for that work and older than the reads its heartbeat asks ({@link PrivilegedHelper#heartbeatWanted}) or
     * than the install of the programs the server lacks is no quiet pass (a helper 8 read "nothing this server uses
     * needs it" beside drive lines "not read: the privileged helper ... too old", 2026-12-05). It is a warning naming
     * what waits for it, so the read asks it again and asks the heartbeat once it is level ({@link #readLines}).
     *
     * @param reads    the helper version the server's heartbeat reads want, 0 for none
     * @param installs the helper version its Install what is missing needs, 0 when nothing installable is missing
     * @param cards    the helper version giving a card whole needs, 0 where the server has no card it can give whole
     * @return the check, null where it says nothing (a root shell)
     */
    public static HostPreflight.@Nullable Check of(PrivilegedHelper.@Nullable Standing standing,
                                                   @NonNull String command, int needed,
                                                   @NonNull List<String> lacking, int reads, int installs, int cards) {
        if (standing == null) {
            return null;
        }
        int wanted = Math.max(Math.max(needed, cards), Math.max(reads, installs));
        if (standing.level(needed) && !lacking.isEmpty()) {
            // A helper as new as needed that lost an area (an install run by hand without its --area) refuses every
            // folder verb there: said like an older one, with the command that names every area again.
            return HostPreflight.Check.of(NAME, HostPreflight.STATUS_WARN, false,
                PreflightFinding.HELPER_WITHOUT_AREAS.with("installed", standing.installed(),
                    "areas", String.join(", ", lacking), "command", command));
        }
        if (standing.level(needed) && !standing.level(installs)) {
            return HostPreflight.Check.of(NAME, HostPreflight.STATUS_WARN, false,
                PreflightFinding.HELPER_INSTALL_OLDER.with("installed", standing.installed(), "needed", installs,
                    "command", command));
        }
        if (standing.level(needed) && !standing.level(cards)) {
            return HostPreflight.Check.of(NAME, HostPreflight.STATUS_WARN, false,
                PreflightFinding.HELPER_DEVICES_OLDER.with("installed", standing.installed(), "needed", cards,
                    "command", command));
        }
        if (standing.level(needed) && !standing.level(reads)) {
            return HostPreflight.Check.of(NAME, HostPreflight.STATUS_WARN, false,
                PreflightFinding.HELPER_READS_OLDER.with("installed", standing.installed(), "needed", reads,
                    "command", command));
        }
        if (standing.level(needed)) {
            // A helper that lacks nothing this server uses is no finding to act on: a newer text drops what this
            // Hohenheim no longer calls or adds arms this server has no use for (disk pool arms count only where a pool
            // or a drive allowed one is, StorageAreas.helperNeeded), so it is a quiet line with the command (R13).
            return HostPreflight.Check.of(NAME, HostPreflight.STATUS_PASS, false, standing.newerExists(wanted)
                ? PreflightFinding.HELPER_UPDATE_AVAILABLE.with("installed", standing.installed(), "newest",
                    PrivilegedHelper.VERSION, "command", command)
                : PreflightFinding.HELPER_LEVEL.with("installed", standing.installed()));
        }
        PreflightFinding.Found found = standing.missing()
            ? PreflightFinding.HELPER_MISSING.with("command", command)
            : standing.ungranted() ? PreflightFinding.HELPER_UNGRANTED.with("command", command)
            : PreflightFinding.HELPER_OLDER.with("installed", standing.installed(), "needed", wanted,
                "newest", PrivilegedHelper.VERSION, "command", command);
        return HostPreflight.Check.of(NAME, HostPreflight.STATUS_WARN, false, found);
    }

    /**
     * Why Install what is missing cannot run on a server, read from its helper's stored check: refused before a run
     * starts where the helper is missing, not granted or older than the install needs.
     *
     * @return the words, null where the helper installs or the server keeps no check of one (a root shell)
     */
    public static @Nullable Microcopy installRefusal(@NonNull Row server) {
        Microcopy helper = HostPreflight.storedFinding(server, NAME);
        if (helper == null || HostPreflight.storedPassed(server, NAME)) {
            return null;
        }
        return installs(server, HostPreflight.storedFindingOf(server, NAME)) ? null
            : HohenheimMicrocopy.HOST_PROGRAM.of("install_helper_unable")
                .withArg("server", ServerPrograms.nameOf(server)).withArg("helper", helper);
    }

    /**
     * Whether a helper whose stored check did not pass installs programs, by its finding; a finding this build does not
     * know, or one no helper check stores, refuses (fails closed).
     */
    private static boolean installs(@NonNull Row server, @Nullable PreflightFinding finding) {
        if (finding == null) {
            return false;
        }
        return switch (finding) {
            case HELPER_LEVEL, HELPER_UPDATE_AVAILABLE, HELPER_READS_OLDER -> true;
            case HELPER_MISSING, HELPER_UNGRANTED, HELPER_INSTALL_OLDER -> false;
            // An older helper, or a level one installed without some of its areas, installs as its version allows.
            case HELPER_OLDER, HELPER_WITHOUT_AREAS, HELPER_DEVICES_OLDER -> {
                Integer installed = RawValues.parsedInt(HostPreflight.storedFindingArg(server, NAME, "installed"));
                yield installed != null && installed >= PrivilegedHelper.Verb.PROGRAMS_INSTALL.since();
            }
            case DAEMON_UNREACHABLE, DOCKER_REACHABLE, INCUS_REACHABLE, API_VERSION, API_VERSION_UNREADABLE,
                 PROBE_IMAGE_UNOBTAINABLE, KERNEL_PROBE_EXEC_FAILED, KERNEL_PROBE_ANSWERED, PROBE_CONTAINER_FAILED,
                 PROBE_INSTANCE_FAILED, PROBE_UNANSWERED, USERNS_UNREADABLE, USERNS_REMAPPED, USERNS_IDENTITY,
                 USERNS_IDENTITY_INCUS, LSM_CONFINED, LSM_NONE, LSM_UNCONFINED, PIDS_DELEGATED, PIDS_NOT_DELEGATED,
                 PIDS_LIMIT, SECCOMP_FILTERING, SECCOMP_OFF, NO_NEW_PRIVS_SET, NO_NEW_PRIVS_UNSET, NETWORK_ROOM,
                 NETWORK_ROOM_LOW, NETWORK_EXHAUSTED, NFT_APPLIED, NFT_REFUSED, NFT_NOT_READ_BACK, NFT_PROBE_FAILED,
                 KERNEL_LANE_NO_SSH, KERNEL_LANE_UNBUILDABLE, RESOURCES_MEASURED, RESOURCES_NO_MEMORY,
                 RESOURCES_UNREADABLE, TRUSTED, NOT_TRUSTED, DRIVERS, DRIVERS_NO_LXC, STORAGE_POOLS,
                 STORAGE_NONE_CREATED, STORAGE_UNLISTED, BRIDGE_PRESENT, BRIDGE_MISSING, NETWORKS_UNLISTED,
                 ACL_ENFORCEABLE, ACL_NOT_READ_BACK, ACL_REFUSED, LAN_PARENT_ADMITTED, LAN_PARENT_ABSENT,
                 LAN_PARENT_MANAGED, LAN_PARENT_UNSUPPORTED, LAN_PARENT_DOWN, LAN_PARENT_UNREADABLE,
                 VOLUME_ACCOUNTING_ON, VOLUME_ACCOUNTING_OFF, VOLUME_ACCOUNTING_UNCOUNTED, VOLUME_ACCOUNTING_UNKNOWN,
                 POOL_ACCOUNTING_KEPT, POOL_ACCOUNTING_UNCOUNTED, POOL_ACCOUNTING_UNKNOWN,
                 LAN_PARENT_BRIDGE_PORT -> false;
        };
    }

    /**
     * Why an operator's work through one verb of the helper cannot run on a server, as its stored check says: refused
     * where the helper is missing, not granted or older than the verb. Never asks the server: an offer and a page
     * judge by it, and every record of a machine keeps the line its last ask stored ({@link #askAndStore}).
     *
     * @return the words, null where its helper does the verb or the server keeps no check of one (a root shell, whose
     *         helper's own guard says it where it is missing)
     */
    public static @Nullable Microcopy verbRefusal(@NonNull Row server, PrivilegedHelper.@NonNull Verb verb) {
        return verbRefusal(server, verb, verb.since());
    }

    /**
     * {@link #verbRefusal(Row, PrivilegedHelper.Verb)} for a form of the verb a later helper added, its words naming
     * that form's own version.
     *
     * @param since the lowest helper version that does the form asked ({@link PrivilegedHelper#GROUP_RELEASE_SINCE})
     */
    public static @Nullable Microcopy verbRefusal(@NonNull Row server, PrivilegedHelper.@NonNull Verb verb,
                                                 int since) {
        Microcopy helper = HostPreflight.storedFinding(server, NAME);
        if (helper == null || doesVerb(server, Math.max(verb.since(), since))) {
            return null;
        }
        return HohenheimMicrocopy.HOST_CHECK.of("helper_verb_refused").withArg("server", ServerPrograms.nameOf(server))
            .withArg("needed", Math.max(verb.since(), since)).withArg("helper", helper);
    }

    /**
     * The server as its helper stands now for a verb about to run: where its stored check refuses the verb, the helper
     * is asked once ({@link #askAndStore}) and the record read again, so the work refuses only after one fresh ask.
     *
     * AIDEV-NOTE: found on lambik 2026-12-05: its Incus record kept "version 15" after a deploy raised the helper to
     * 16, and its restart was refused for a helper that did it. Only where the verb runs: an offer or a render asking
     * would make a down server cost an ssh timeout per page.
     *
     * @return the record to judge and run it with, the given one where nothing was asked
     */
    public static @NonNull Row askedForVerb(@NonNull Row server, PrivilegedHelper.@NonNull Verb verb) {
        return askedForVerb(server, verb, verb.since());
    }

    /** {@link #askedForVerb(Row, PrivilegedHelper.Verb)} for a form of the verb a later helper added. */
    public static @NonNull Row askedForVerb(@NonNull Row server, PrivilegedHelper.@NonNull Verb verb, int since) {
        return verbRefusal(server, verb, since) == null ? server : askedNow(server);
    }

    /** @return the server's record once its helper was asked again ({@link #askAndStore}), for a verb that runs now */
    public static @NonNull Row askedNow(@NonNull Row server) {
        askAndStore(server);
        Row now = Models.get(HostModel.class).findById(server.get(HostModel.ID));
        return now == null ? server : now;
    }

    /** @return whether the server's stored check names a helper of at least that version */
    private static boolean doesVerb(@NonNull Row server, int since) {
        return storedVersion(server) >= since;
    }

    /** @return the helper version the server's stored check names, 0 for none: missing, not granted, a root shell */
    private static int storedVersion(@NonNull Row server) {
        return versionOf(HostPreflight.storedFindingArg(server, NAME, "installed"));
    }

    /** The helper version each machine's file declared in its last minute's reading, by {@link #machineKey}. */
    private static final Map<String, Integer> SEEN = new ConcurrentHashMap<>();

    /**
     * Takes in the version the server's minute reading found, and asks the helper itself once where it is newer than
     * its stored check says.
     *
     * AIDEV-NOTE: a server driven as root stores no check, so this reading is all that tells a new helper there; it is
     * one more line of a read made anyway, never an ask of its own.
     *
     * @return whether the check was stored anew, so a record read before holds an old one
     */
    public static boolean seen(@NonNull Row server, @Nullable Integer installed) {
        if (installed == null || installed.equals(SEEN.get(machineKey(server)))) {
            return false;
        }
        boolean asks = HostPreflight.storedFinding(server, NAME) != null && storedVersion(server) < installed;
        if (asks && ask(server, false) == null) {
            return false;
        }
        SEEN.put(machineKey(server), installed);
        return asks;
    }

    /** @return the helper version the server has as far as known, 0 for none: its stored check's, else the last seen */
    public static int installed(@NonNull Row server) {
        return HostPreflight.storedFinding(server, NAME) != null ? storedVersion(server)
            : SEEN.getOrDefault(machineKey(server), 0);
    }

    private static @NonNull String machineKey(@NonNull Row server) {
        return Objects.requireNonNullElse(HostShell.machineOf(server), "");
    }

    /**
     * Whether Hohenheim's account on the server runs no helper there at all, as the server's stored check says: none
     * is installed, or sudo does not let this account run it (an account that may only store backups). What needs the
     * helper is then not asked and no fault of the server; the check itself says it where that matters.
     */
    public static boolean runsNone(@NonNull Row server) {
        PreflightFinding helper = HostPreflight.storedFindingOf(server, NAME);
        return helper == PreflightFinding.HELPER_MISSING || helper == PreflightFinding.HELPER_UNGRANTED;
    }

    /** @return the command that brings this server's helper level, run on the controller's machine */
    public static @NonNull String levelCommand(@NonNull Row server) {
        return PrivilegedHelper.levelCommand(PrivilegedHelper.runningJar(), levelArguments(server),
            HostModel.hasSshLane(server) ? server.get(HostModel.SSH_TARGET) : null);
    }

    /** @return the installer's {@code --helper-only} arguments that level this server's helper, from its records */
    public static PrivilegedHelper.@NonNull LevelArguments levelArguments(@NonNull Row server) {
        return new PrivilegedHelper.LevelArguments(VolumeBackends.volumeRoot(), StorageAreas.registeredRoots(server));
    }

    /**
     * Asks the server's helper and stores the answer on every record of its machine ({@link HostShell#machineOf}): one
     * helper serves them all, so none keeps an answer another's ask made stale. Never throws; an unreachable server
     * keeps its last answer.
     *
     * AIDEV-NOTE: lambik holds a Docker and an Incus record of one machine; a deploy's ask of the controller's own
     * record raised the first to 16 and left the second at 15 (2026-12-05).
     */
    public static void askAndStore(@NonNull Row server) {
        ask(server, false);
    }

    /** What one ask of a machine's helper found for one of its records. */
    private record Asked(HostPreflight.@Nullable Check check, boolean stored) {
    }

    /**
     * Asks the server's helper once and judges every record of its machine by the answer, storing it on each, or with
     * {@code gainsOnly} only on those whose stored check it does no less than ({@link #doesNoLess}).
     *
     * @return what was found for {@code server} itself, null when its helper could not be asked
     */
    private static @Nullable Asked ask(@NonNull Row server, boolean gainsOnly) {
        String name = String.valueOf((Object) server.get(HostModel.NAME));
        try {
            PrivilegedHelper.Standing standing = PrivilegedHelper.standing(HostShell.forHost(server));
            String machine = HostShell.machineOf(server);
            Asked own = null;
            for (Row record : Models.get(HostModel.class).find().noCache().all()) {
                if (!Objects.equals(machine, HostShell.machineOf(record))) {
                    continue;
                }
                HostPreflight.Check check = judgedNow(record, standing);
                boolean stores = !gainsOnly || doesNoLess(check, record);
                if (stores) {
                    HostPreflight.storeCheck(record, NAME, check);
                }
                if (Objects.equals(record.get(HostModel.ID), server.get(HostModel.ID))) {
                    own = new Asked(check, stores);
                }
            }
            return own != null ? own : new Asked(judgedNow(server, standing), false);
        } catch (RuntimeException unasked) {
            Blast.log("HOSTS: could not ask the privileged helper of", name, "-", unasked.getMessage());
            return null;
        }
    }

    /** Judges one record of a machine by what the machine's helper answered. */
    private static HostPreflight.@Nullable Check judgedNow(@NonNull Row server,
                                                          PrivilegedHelper.@Nullable Standing standing) {
        int needed = StorageAreas.helperNeeded(server);
        return judged(server, standing,
            standing != null && standing.level(needed) ? lacking(HostShell.forHost(server), server) : List.of());
    }

    /**
     * Whether a fresh answer lets run every verb a record's stored check lets run: a version at least the stored one
     * ({@link #doesVerb}), passing where it passed. No stored check lets every verb run, as a helper of this Hohenheim's
     * own version does; a root shell's answer (none) refuses nothing.
     */
    private static boolean doesNoLess(HostPreflight.@Nullable Check fresh, @NonNull Row record) {
        if (fresh == null) {
            return true;
        }
        boolean kept = HostPreflight.storedCheckStatus(record, NAME) != null;
        int was = kept ? versionOf(HostPreflight.storedFindingArg(record, NAME, "installed")) : PrivilegedHelper.VERSION;
        boolean passed = !kept || HostPreflight.storedPassed(record, NAME);
        return (passes(fresh) || !passed) && versionOf(installedOf(fresh)) >= was;
    }

    /** @return the helper version a check names, null for none (missing, not granted) */
    private static @Nullable Object installedOf(HostPreflight.@NonNull Check check) {
        return check.found() == null ? null : check.found().args().get("installed");
    }

    /** @return a named helper version, 0 for none */
    private static int versionOf(@Nullable Object installed) {
        Integer version = RawValues.parsedInt(installed);
        return version == null ? 0 : version;
    }

    private static boolean passes(HostPreflight.@NonNull Check check) {
        return HostPreflight.STATUS_PASS.equals(check.status());
    }

    /**
     * THE judgement of a record's helper against what this Hohenheim asks of that record now, from stored facts only.
     *
     * @param lacking the roots of the record's areas the helper does not confine its verbs to
     */
    private static HostPreflight.@Nullable Check judged(@NonNull Row server,
                                                       PrivilegedHelper.@Nullable Standing standing,
                                                       @NonNull List<String> lacking) {
        return of(standing, levelCommand(server), StorageAreas.helperNeeded(server), lacking,
            PrivilegedHelper.heartbeatWanted(), ServerProgramCheck.installable(server).isEmpty() ? 0
                : PrivilegedHelper.Verb.PROGRAMS_INSTALL.since(),
            HostDevices.givesCardsWhole(server) ? PrivilegedHelper.Verb.DEVICE_ASIDE.since() : 0);
    }

    /**
     * What a record's stored helper line says, judged again against this Hohenheim's version where an older controller
     * said it level: "version 15, what this Hohenheim asks of it" is false once it asks 17, also while the helper
     * cannot be asked again.
     *
     * AIDEV-NOTE: found on Robbedoes 2026-12-06: SR307 read "version 15, what this Hohenheim asks of it" beside SR306's
     * 17 on one machine after a deploy raised every server to 17.
     */
    private static @Nullable Microcopy saidOf(@NonNull Row server) {
        Microcopy stored = HostPreflight.storedFinding(server, NAME);
        Integer installed = RawValues.parsedInt(HostPreflight.storedFindingArg(server, NAME, "installed"));
        if (HostPreflight.storedFindingOf(server, NAME) != PreflightFinding.HELPER_LEVEL || installed == null
                || installed >= PrivilegedHelper.VERSION) {
            return stored;
        }
        HostPreflight.Check check = judged(server, new PrivilegedHelper.Standing(installed), List.of());
        return check == null || check.found() == null ? stored : check.found().words();
    }

    /**
     * @return the roots of the server's areas beside its first that its helper does not confine its verbs to, every
     *         one of them when it did not say which it does; none for a server keeping folders on its first area only
     */
    private static @NonNull List<String> lacking(@NonNull HostShell shell, @NonNull Row server) {
        List<String> registered = StorageAreas.registeredRoots(server);
        if (registered.isEmpty()) {
            return List.of();
        }
        List<String> kept = PrivilegedHelper.roots(shell);
        List<String> lacking = new ArrayList<>();
        for (String root : registered) {
            if (kept == null || !kept.contains(root)) {
                lacking.add(root);
            }
        }
        return lacking;
    }

    /**
     * The boot's question: the helper of the controller's own machine; never throws, a database or shell failure is
     * logged and the server keeps its last answer.
     */
    public static void askLocal() {
        try {
            Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
            if (local != null) {
                askAndStore(local);
            }
        } catch (RuntimeException unasked) {
            Blast.log("HOSTS: could not ask the privileged helper of this controller's machine -",
                unasked.getMessage());
        }
    }

    /** The name of a server read's line saying its storage and programs are being read again. */
    public static final String READING_AGAIN_LINE = "storage and programs";

    /** The name of a server read's line saying what its helper does. */
    public static final String READ_LINE = "privileged helper";

    /**
     * What a server's read says of its helper: its stored check, asked again first, through the one ask Check
     * again runs ({@link #askAndStore}), when it is older than the host facts' freshness
     * ({@code capacity.facts_max_age_hours}, {@link HostPreflight#measuredRecently}), was never asked (F37: the read
     * said the answer of the last start), did not pass: a helper installed since is read at once, never after the
     * facts' age (R14 P1: the read said "no privileged helper" after its install until admission was run), or said a
     * newer helper exists: one brought level since is read at once too (C3, Starfleet 2026-12-05: the read kept
     * saying "version 11 ... update it" a minute after the operator ran the command it gave).
     * AIDEV-NOTE: a helper this ask finds level where the stored check said it was not (an older, missing or ungranted
     * one, or one too old for the heartbeat's reads or the install; never a server that was never asked), or one
     * whose version rose since the stored check (a helper 8 brought to 14 read level at once while its drive lines
     * kept the reading helper 8 could not make, 2026-12-05), asks {@code askHeartbeat} for that server's heartbeat to
     * run now, and the read says its storage, drives and programs are being read again: what the last heartbeat read
     * with the older helper ("not known: the privileged helper ... is missing or too old", no drives, no programs) is
     * not kept past the next heartbeat (S1, Starfleet 2026-12-04: an hour). The read never reads them itself: that is
     * a heartbeat's work, shell calls of up to 20 s that write the drives and may settle a disk pool, never a page's
     * (S2).
     * AIDEV-NOTE: the read SHOWS what the ask found and STORES it only where it does no less than the stored check
     * ({@link #doesNoLess}): the same finding, a newer helper, one level now. A read finding less (a missing or older
     * helper where the stored check let a verb run) never lowers what other flows judge by: a read of the server
     * before {@code SharedFolders.settleLedgers} made the settling skip it (SF2g, 2026-12-07). Check again, the boot's
     * ask and a verb's own ask ({@link #askedForVerb}) store whatever they find.
     *
     * @param askHeartbeat asks the heartbeat of a server to run now; whether a run of it is under way
     * @return per server key its lines; a root controller's server says nothing of a helper
     */
    public static @NonNull Map<String, List<RecordReadLines.Line>> readLines(@NonNull Collection<String> keys,
                                                                            @NonNull AccessContext access,
                                                                            @NonNull Predicate<Row> askHeartbeat) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) {
                ids.add(id);
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(ids)).all()) {
            Microcopy finding = saidOf(server);
            Instant asked = HostPreflight.storedCheckAt(server, NAME);
            boolean wasNotLevel = asked != null && !HostPreflight.storedPassed(server, NAME);
            boolean saidNewer = HostPreflight.storedFindingOf(server, NAME) == PreflightFinding.HELPER_UPDATE_AVAILABLE;
            Integer before = RawValues.parsedInt(HostPreflight.storedFindingArg(server, NAME, "installed"));
            // A helper said level by an older controller is judged against the version this one asks (saidOf), never
            // asked again for it: a read of a down server would wait on ssh each time.
            boolean readingAgain = false;
            if (asked == null || wasNotLevel || saidNewer || !HostPreflight.measuredRecently(asked)) {
                Asked now = ask(server, true);
                if (now != null) {
                    HostPreflight.Check check = now.check();
                    finding = check == null ? null : check.found() != null ? check.found().words()
                        : Microcopy.literal(check.detail());
                    Integer after = check == null ? null : RawValues.parsedInt(installedOf(check));
                    boolean rose = before != null && after != null && after > before;
                    Row fresh = Models.get(HostModel.class).findById(server.get(HostModel.ID));
                    readingAgain = (wasNotLevel || rose) && now.stored() && check != null && passes(check)
                        && fresh != null && askHeartbeat.test(fresh);
                }
            }
            List<RecordReadLines.Line> said = new ArrayList<>();
            if (finding != null) {
                said.add(new RecordReadLines.Line(READ_LINE, access.text(finding)));
            }
            if (readingAgain) {
                said.add(new RecordReadLines.Line(READING_AGAIN_LINE,
                    access.text(HohenheimMicrocopy.HOST_CHECK.of("helper_level_reading_again"))));
            }
            if (!said.isEmpty()) {
                lines.put(String.valueOf((Object) server.get(HostModel.ID)), List.copyOf(said));
            }
        }
        return lines;
    }
}
