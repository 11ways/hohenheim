package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The care of a Borg repository (design BG0 module 6): its structure checked every day, every backup in it read back
 * once a month, and what each found kept on the storage ({@code backup_targets.repository}) for its page and its read.
 *
 * AIDEV-NOTE: a check is a WRITER in the repository's queue (BorgRuns): Borg's check takes the repository's lock. It
 * waits for a backup that runs, and it GIVES WAY to every command of Hohenheim that comes to wait behind it: its helper
 * is ended at the next look (every two seconds) and Borg stops within about a second of its TERM, twenty seconds at
 * the very most before the daemon kills it. So a nightly backup is held by a check for those seconds at most, never
 * for the hours a read-back of a large repository takes; a read-back that gave way is tried again the next day, until
 * one ran whole. A check that gave way or could not run is neither good nor bad: it changes no verdict, and the
 * storage keeps the newest one that ran beside it.
 *
 * AIDEV-NOTE: never {@code --repair}, never {@code break-lock}, never a prune: damage is told (an alert at its turn,
 * an attention item while it stands) and backups go on. A damage a read-back found stands until a read-back runs
 * clean; one the structure check found, until either runs clean.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class BorgChecks {

    /** How long a structure check may run before it is ended. */
    static final Duration STRUCTURE_WAIT = Duration.ofHours(12);

    /** How long a read-back may run before it is ended: it reads the whole repository over its connection. */
    static final Duration READ_BACK_WAIT = Duration.ofDays(7);

    /** How many lines of what a check found are kept. */
    private static final int FOUND_LINES = 20;

    /** The members of one stored check. */
    static final String AT = "at";
    static final String VERDICT = "verdict";
    static final String FOUND = "found";
    static final String KIND = "kind";
    static final String OUTCOME = "outcome";
    static final String SAID = "said";
    static final String EXIT = "exit";
    static final String MEMORY = "memory";

    private BorgChecks() {
    }

    /** What a check reads of the repository. */
    public enum Kind {
        /** The repository's structure, every segment's checksum: Borg's server reads its own files. */
        STRUCTURE("structure", List.of("--repository-only"), STRUCTURE_WAIT, BorgRepository.CHECKED),
        /** Every archive and every chunk of data read back and verified: the whole repository travels here. */
        READ_BACK("read_back", List.of("--verify-data"), READ_BACK_WAIT, BorgRepository.READ_BACK);

        private final String token;
        private final List<String> arguments;
        private final Duration wait;
        private final String member;

        Kind(String token, List<String> arguments, Duration wait, String member) {
            this.token = token;
            this.arguments = arguments;
            this.wait = wait;
            this.member = member;
        }

        /** @return how the kind is stored and named in words */
        public @NonNull String token() {
            return this.token;
        }

        static @Nullable Kind of(@Nullable Object token) {
            return StoredEnum.fromStored(values(), kind -> kind.token, Texts.stringOrNull(token),
                "Borg check kind", "a check's attempt");
        }
    }

    /** What a check that ran found. */
    public enum Verdict {
        SOUND("sound"),
        DAMAGED("damaged");

        private final String token;

        Verdict(String token) {
            this.token = token;
        }

        static @Nullable Verdict of(@Nullable Object token) {
            return StoredEnum.fromStored(values(), verdict -> verdict.token, Texts.stringOrNull(token),
                "Borg check verdict", "a check that ran");
        }
    }

    /** Why a check gave no verdict. */
    public enum Unfinished {
        /** It gave way to a command of Hohenheim waiting for the repository, or ran past its time. */
        CUT_OFF("cut_off"),
        /** Borg did not run, or ended without checking: the repository busy, unreachable, the helper not made. */
        NOT_RUN("not_run");

        private final String token;

        Unfinished(String token) {
            this.token = token;
        }

        static @Nullable Unfinished of(@Nullable Object token) {
            return StoredEnum.fromStored(values(), unfinished -> unfinished.token, Texts.stringOrNull(token),
                "Borg check outcome", "a check's attempt");
        }
    }

    /**
     * One check that ran.
     *
     * @param found what Borg said of the damage, masked; empty for a sound repository
     */
    public record Ran(@NonNull Kind kind, @NonNull Instant at, @NonNull Verdict verdict, @NonNull String found) {
    }

    /**
     * One check that gave no verdict.
     *
     * @param said   what Borg, ssh or the daemon said, masked; empty when nothing was said
     * @param exit   the exit code Borg ended with, null when it did not end by itself
     * @param memory whether the kernel ended it for memory
     */
    public record Attempt(@NonNull Kind kind, @NonNull Instant at, @NonNull Unfinished outcome, @NonNull String said,
                          @Nullable Integer exit, boolean memory) {
    }

    /**
     * What a storage's checks established, as its page and its read show it.
     *
     * @param checked    the newest structure check that ran (a read-back checks the structure too), null for none
     * @param readBack   the newest read-back that ran, null for none
     * @param unfinished the newest check that gave no verdict, while no check ran after it; null otherwise
     * @param cache      Borg's cache of the repository on each server at the last sweep, in bytes
     */
    public record Facts(@Nullable Ran checked, @Nullable Ran readBack, @Nullable Attempt unfinished,
                        @NonNull Map<String, Long> cache) {

        /** @return whether a check found damage that no later check of the same reach found gone */
        public boolean damaged() {
            return this.checked != null && this.checked.verdict() == Verdict.DAMAGED
                || this.readBack != null && this.readBack.verdict() == Verdict.DAMAGED;
        }

        /** @return the check that found the standing damage, the read-back first; null when none stands */
        public @Nullable Ran damage() {
            if (this.readBack != null && this.readBack.verdict() == Verdict.DAMAGED) {
                return this.readBack;
            }
            return this.checked != null && this.checked.verdict() == Verdict.DAMAGED ? this.checked : null;
        }

        /** @return the newest check of that kind that ran, a read-back counting as a structure check */
        public @Nullable Ran lastRan(@NonNull Kind kind) {
            return kind == Kind.READ_BACK ? this.readBack : this.checked;
        }
    }

    /** @return what the storage's checks established, read from its row alone */
    public static @NonNull Facts factsOf(@NonNull Row storage) {
        Map<String, Object> repository = RawValues.map(storage.get(BackupTargetModel.REPOSITORY));
        Map<String, Long> cache = new LinkedHashMap<>();
        RawValues.map(repository.get(BorgRepository.CACHE)).forEach((server, bytes) -> {
            if (bytes instanceof Number number) {
                cache.put(server, number.longValue());
            }
        });
        return new Facts(ran(Kind.STRUCTURE, repository.get(BorgRepository.CHECKED)),
            ran(Kind.READ_BACK, repository.get(BorgRepository.READ_BACK)),
            attempt(repository.get(BorgRepository.UNFINISHED)), cache);
    }

    /**
     * @return the check due today: the read-back while none ran whole since the first of this month in the office's
     *         time zone, else the structure check
     */
    public static @NonNull Kind dueAt(@NonNull Facts facts, @NonNull Instant now) {
        ZoneId zone = OfficeZone.office();
        Instant monthBegan = ZonedDateTime.ofInstant(now, zone).withDayOfMonth(1).toLocalDate().atStartOfDay(zone)
            .toInstant();
        Ran readBack = facts.readBack();
        return readBack == null || readBack.at().isBefore(monthBegan) ? Kind.READ_BACK : Kind.STRUCTURE;
    }

    /**
     * Runs the storage's check due now ({@link #dueAt}) and keeps what it found; a turn of its damage is alerted.
     *
     * @return what the storage's checks establish after it
     * @throws Violations when the storage is not a saved Borg storage
     */
    public static @NonNull Facts checkDue(@NonNull Row storage, @NonNull Instant now) {
        return check(storage, dueAt(factsOf(storage), now), now);
    }

    /**
     * Runs one check of the storage's repository from this server, in the repository's writer turn, giving way to
     * any command that comes to wait for it, and keeps what it found on the storage.
     *
     * @return what the storage's checks establish after it
     * @throws Violations when the storage is not a saved Borg storage
     */
    public static @NonNull Facts check(@NonNull Row storage, @NonNull Kind kind, @NonNull Instant now) {
        BorgBackups.Repository repository = BorgBackups.repositoryOf(storage, HostModel.LOCAL_HOST_NAME);
        List<String> arguments = new ArrayList<>(List.of("check", "--lock-wait", BorgBackups.LOCK_WAIT));
        arguments.addAll(kind.arguments);
        arguments.add(BorgHelper.REPOSITORY);
        AtomicBoolean gaveWay = new AtomicBoolean();
        BorgHelper.Watch watch = new BorgHelper.Watch() {
            @Override
            public void said(@NonNull String line) {
            }

            @Override
            public boolean stopAsked() {
                if (BorgRuns.waiting(repository.address()) > 0) {
                    gaveWay.set(true);
                }
                return gaveWay.get();
            }
        };
        Map<String, Object> result;
        try {
            BorgHelper.Outcome outcome = BorgRuns.writing(repository.address(), () -> BorgHelper.run(
                repository.serverName(), repository.address(), repository.pinned(), repository.secrets(), arguments,
                BorgHelper.Launch.PLAIN, kind.wait, watch));
            result = judged(kind, outcome, now);
        } catch (IOException notRun) {
            result = unfinished(kind, Unfinished.NOT_RUN, now,
                String.valueOf(repository.secrets().redact(String.valueOf(notRun.getMessage()))), null, false);
        }
        Blast.log("BORG: the", kind.token, "check of", repository.storage(), "-", result);
        return keep(storage.get(BackupTargetModel.ID), kind, result);
    }

    /** @return the stored form of how a check ended: a verdict when Borg checked whole, else why it gave none */
    private static @NonNull Map<String, Object> judged(@NonNull Kind kind, BorgHelper.@NonNull Outcome outcome,
                                                       @NonNull Instant now) {
        String said = lastLines(BorgBackups.messagesOf(outcome.errors()));
        if (outcome.stopped()) {
            return unfinished(kind, Unfinished.CUT_OFF, now, said, null, false);
        }
        if (outcome.killedForMemory()) {
            return unfinished(kind, Unfinished.NOT_RUN, now, said, outcome.exitCode(), true);
        }
        // Borg's check ends 1 (a warning) when it found damage, 0 when it found none; anything else checked nothing.
        if (outcome.exitCode() == 0 || outcome.exitCode() == 1) {
            Map<String, Object> ran = new LinkedHashMap<>();
            ran.put(AT, now.toString());
            ran.put(VERDICT, (outcome.exitCode() == 0 ? Verdict.SOUND : Verdict.DAMAGED).token);
            ran.put(FOUND, outcome.exitCode() == 0 ? "" : said);
            return ran;
        }
        return unfinished(kind, Unfinished.NOT_RUN, now, said, outcome.exitCode(), false);
    }

    private static @NonNull Map<String, Object> unfinished(@NonNull Kind kind, @NonNull Unfinished outcome,
                                                           @NonNull Instant now, @NonNull String said,
                                                           @Nullable Integer exit, boolean memory) {
        Map<String, Object> attempt = new LinkedHashMap<>();
        attempt.put(AT, now.toString());
        attempt.put(KIND, kind.token);
        attempt.put(OUTCOME, outcome.token);
        attempt.put(SAID, said);
        if (exit != null) {
            attempt.put(EXIT, exit);
        }
        if (memory) {
            attempt.put(MEMORY, true);
        }
        return attempt;
    }

    /**
     * Writes a check's end into the storage's repository facts, read fresh, and alerts when the damage it states
     * turned.
     *
     * @return the facts as written
     */
    private static @NonNull Facts keep(int storageId, @NonNull Kind kind, @NonNull Map<String, Object> result) {
        Row stored = Models.get(BackupTargetModel.class).find().noCache()
            .where(BackupTargetModel.ID.eq(storageId)).first();
        if (stored == null) {
            return new Facts(null, null, null, Map.of());
        }
        Facts before = factsOf(stored);
        Map<String, Object> repository = new LinkedHashMap<>(RawValues.map(stored.get(BackupTargetModel.REPOSITORY)));
        if (result.containsKey(VERDICT)) {
            repository.put(kind.member, result);
            if (kind == Kind.READ_BACK) {
                // A read-back verifies the structure as well.
                repository.put(BorgRepository.CHECKED, result);
            }
            repository.remove(BorgRepository.UNFINISHED);
        } else {
            repository.put(BorgRepository.UNFINISHED, result);
        }
        stored.set(BackupTargetModel.REPOSITORY, repository);
        Models.get(BackupTargetModel.class).save(stored);
        Facts after = factsOf(stored);
        if (before.damaged() != after.damaged()) {
            String name = String.valueOf((Object) stored.get(BackupTargetModel.NAME));
            Ran found = after.damage();
            NotificationEvents event = after.damaged() ? NotificationEvents.REPOSITORY_DAMAGED
                : NotificationEvents.REPOSITORY_SOUND;
            Alerts.trySend(event,
                Alerts.about(BackupTargetModel.MODEL_ID, storageId), after.damaged()
                    ? HohenheimMicrocopy.ALERT.of("repository_damaged_subject").withArg("storage", name)
                    : HohenheimMicrocopy.ALERT.of("repository_sound_subject").withArg("storage", name),
                found != null ? damageWords(found) : HohenheimMicrocopy.ALERT.of("repository_sound_body")
                    .withArg("check", kindWords(kind)));
        }
        return after;
    }

    /**
     * Stores what a sweep found Borg's cache of the repository to hold on the servers it swept; a server it did not
     * sweep keeps what an earlier sweep found there.
     *
     * @param swept the servers swept
     * @param bytes what the cache holds on each of them that has one
     */
    public static void keepCache(int storageId, @NonNull Set<String> swept, @NonNull Map<String, Long> bytes) {
        Row stored = Models.get(BackupTargetModel.class).find().noCache()
            .where(BackupTargetModel.ID.eq(storageId)).first();
        if (stored == null) {
            return;
        }
        Map<String, Object> repository = new LinkedHashMap<>(RawValues.map(stored.get(BackupTargetModel.REPOSITORY)));
        Map<String, Object> cache = new LinkedHashMap<>(RawValues.map(repository.get(BorgRepository.CACHE)));
        cache.keySet().removeAll(swept);
        cache.putAll(bytes);
        if (cache.equals(repository.get(BorgRepository.CACHE))) {
            return;
        }
        repository.put(BorgRepository.CACHE, cache);
        stored.set(BackupTargetModel.REPOSITORY, repository);
        Models.get(BackupTargetModel.class).save(stored);
    }

    /** @return the damage a check found, in words: which check, when, what it said, and that a repair is a person's */
    public static @NonNull Microcopy damageWords(@NonNull Ran found) {
        return HohenheimMicrocopy.ALERT.of("repository_damaged_body").withArg("check", kindWords(found.kind()))
            .withArg("at", found.at()).withArg("found", Microcopy.literal(found.found()));
    }

    /** @return a check that gave no verdict, in words: which, when, why, and when the last of its kind ran */
    public static @NonNull Microcopy unfinishedWords(@NonNull Attempt attempt, @Nullable Ran last) {
        Microcopy said = Microcopy.literal(attempt.said());
        Microcopy why;
        if (attempt.outcome() == Unfinished.CUT_OFF) {
            why = HohenheimMicrocopy.BACKUP_TARGET.of("borg_check_cut_off");
        } else if (attempt.memory()) {
            why = HohenheimMicrocopy.BACKUP_TARGET.of("borg_check_memory").withArg("setting",
                BorgHelper.memorySetting());
        } else if (attempt.exit() != null) {
            why = HohenheimMicrocopy.BACKUP_TARGET.of("borg_check_exit")
                .withArg("code", String.valueOf(attempt.exit())).withArg("said", said);
        } else {
            why = HohenheimMicrocopy.BACKUP_TARGET.of("borg_check_not_run").withArg("said", said);
        }
        return last == null
            ? HohenheimMicrocopy.BACKUP_TARGET.of("borg_check_unfinished_never").withArg("check",
                kindWords(attempt.kind())).withArg("at", attempt.at()).withArg("cause", why)
            : HohenheimMicrocopy.BACKUP_TARGET.of("borg_check_unfinished").withArg("check", kindWords(attempt.kind()))
                .withArg("at", attempt.at()).withArg("cause", why).withArg("last", last.at())
                .withArg("verdict", verdictWords(last.verdict()));
    }

    /** @return a check that ran, in words: which, when and what it found */
    public static @NonNull Microcopy ranWords(@NonNull Ran ran) {
        return HohenheimMicrocopy.BACKUP_TARGET.of("borg_check_ran").withArg("check", kindWords(ran.kind()))
            .withArg("at", ran.at()).withArg("verdict", verdictWords(ran.verdict()));
    }

    /** @return the kind of check in words */
    public static @NonNull Microcopy kindWords(@NonNull Kind kind) {
        return HohenheimMicrocopy.BACKUP_TARGET.of(switch (kind) {
            case STRUCTURE -> "borg_check_structure";
            case READ_BACK -> "borg_check_read_back";
        });
    }

    private static @NonNull Microcopy verdictWords(@NonNull Verdict verdict) {
        return HohenheimMicrocopy.BACKUP_TARGET.of(switch (verdict) {
            case SOUND -> "borg_check_sound";
            case DAMAGED -> "borg_check_damaged";
        });
    }

    private static @Nullable Ran ran(@NonNull Kind kind, @Nullable Object stored) {
        Map<String, Object> ran = RawValues.map(stored);
        Instant at = instant(ran.get(AT));
        Verdict verdict = Verdict.of(ran.get(VERDICT));
        return at == null || verdict == null ? null
            : new Ran(kind, at, verdict, String.valueOf(ran.getOrDefault(FOUND, "")));
    }

    private static @Nullable Attempt attempt(@Nullable Object stored) {
        Map<String, Object> attempt = RawValues.map(stored);
        Instant at = instant(attempt.get(AT));
        Kind kind = Kind.of(attempt.get(KIND));
        Unfinished outcome = Unfinished.of(attempt.get(OUTCOME));
        return at == null || kind == null || outcome == null ? null
            : new Attempt(kind, at, outcome, String.valueOf(attempt.getOrDefault(SAID, "")),
                attempt.get(EXIT) instanceof Number code ? code.intValue() : null,
                Boolean.TRUE.equals(attempt.get(MEMORY)));
    }

    private static @Nullable Instant instant(@Nullable Object text) {
        if (!(text instanceof String written)) {
            return null;
        }
        try {
            return Instant.parse(written);
        } catch (RuntimeException unreadable) {
            return null;
        }
    }

    /** @return the last lines of what Borg said, at most {@link #FOUND_LINES} */
    private static @NonNull String lastLines(@NonNull String said) {
        String[] lines = said.strip().split("\n");
        int from = Math.max(0, lines.length - FOUND_LINES);
        return String.join("\n", Arrays.asList(lines).subList(from, lines.length)).strip();
    }

    /** @return the Borg storages a Save gave a repository id, the ones a check can open */
    public static @NonNull List<Row> saved() {
        List<Row> saved = new ArrayList<>();
        for (Row storage : Models.get(BackupTargetModel.class).find()
                .where(BackupTargetModel.KIND.eq(BorgStorageKind.ID.toString())).all()) {
            if (RawValues.map(storage.get(BackupTargetModel.REPOSITORY)).get(BorgRepository.ID) != null) {
                saved.add(storage);
            }
        }
        return saved;
    }

    /**
     * Sweeps Borg's caches on every server that runs a helper of these storages' repositories (this one, and the
     * servers of the apps backing up to one), and keeps what each holds on its storage.
     */
    public static void sweepCaches(@NonNull List<Row> storages) {
        long limit = 1024L * 1024L * HohenheimSettings.positiveOrDefault(HohenheimSettings.Backup.BORG_CACHE_MB);
        Map<String, Integer> storageByAddress = new LinkedHashMap<>();
        List<BorgAddress> used = new ArrayList<>();
        boolean allRead = true;
        for (Row storage : storages) {
            try {
                BorgAddress address = BorgStorageKind.addressOf(HohenheimStorages.readableSettings(storage));
                used.add(address);
                storageByAddress.put(address.spelled(), storage.get(BackupTargetModel.ID));
            } catch (RuntimeException unread) {
                // A storage whose address is not read now may name any cache: none is taken for unused this time.
                allRead = false;
                Blast.log("BORG: could not read the address of storage",
                    storage.get(BackupTargetModel.ID), "-", unread.getMessage());
            }
        }
        Set<String> servers = new LinkedHashSet<>(List.of(HostModel.LOCAL_HOST_NAME));
        InstanceBackups.choosing(storageByAddress.values()).values().forEach(apps -> apps.forEach(app -> {
            try {
                servers.add(BorgBackups.serverOf(app));
            } catch (Violations unknown) {
                // A guest whose machine names no one Docker runs no helper: no cache of it to sweep.
                Blast.log("BORG: no cache swept for app", app.get(InstanceModel.ID), "- its helpers' server is unknown");
            }
        }));
        Map<Integer, Map<String, Long>> cacheByStorage = new LinkedHashMap<>();
        Set<String> swept = new LinkedHashSet<>();
        for (String server : servers) {
            try {
                BorgHelper.CacheSweep found = BorgHelper.sweepCaches(server, used, limit, allRead);
                swept.add(server);
                found.sizes().forEach((address, bytes) -> {
                    Integer storageId = storageByAddress.get(address);
                    if (storageId != null) {
                        cacheByStorage.computeIfAbsent(storageId, ignored -> new LinkedHashMap<>()).put(server, bytes);
                    }
                });
            } catch (IOException | RuntimeException unswept) {
                Blast.log("BORG: could not sweep the Borg caches on", server, "-",
                    unswept.getMessage());
            }
        }
        for (Integer storageId : storageByAddress.values()) {
            keepCache(storageId, swept, cacheByStorage.getOrDefault(storageId, Map.of()));
        }
    }
}
