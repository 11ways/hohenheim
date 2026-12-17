package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.server.backup.borg.BorgBackups;
import be.elevenways.hohenheim.server.backup.borg.BorgChecks;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a read of a Borg storage says of its repository's care beside its settings: its newest structure check and
 * read-back with what they found, a check that gave no verdict since, and what Borg's cache holds on each server.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@BlastAutoLoad
public final class BorgReads {

    /** The line of the newest structure check that ran. */
    public static final String CHECKED = "checked";

    /** The line of the newest read-back of every backup that ran. */
    public static final String READ_BACK = "read back";

    /** The line of the damage a check found, while it stands. */
    public static final String DAMAGE = "damage";

    /** The line of a check that gave no verdict since the last that did. */
    public static final String UNFINISHED = "check unfinished";

    /** The line of Borg's cache of the repository on each server. */
    public static final String CACHE = "cache";

    public static final boolean REGISTERED = register();

    private BorgReads() {
    }

    private static boolean register() {
        RecordReadLines.register(BackupTargetModel.MODEL_ID, BorgReads.class, BorgReads::lines);
        return true;
    }

    /** @return per key of a Borg storage, its care lines in the reader's words; one read of the storages */
    static @NonNull Map<String, List<RecordReadLines.Line>> lines(@NonNull Collection<String> keys,
                                                                 @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            try {
                ids.add(Integer.valueOf(key));
            } catch (NumberFormatException notAnId) {
                // A key that is no storage's id says nothing.
            }
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        for (Row storage : Models.get(BackupTargetModel.class).find().where(BackupTargetModel.ID.in(ids)).all()) {
            if (!BorgBackups.isBorg(storage)) {
                continue;
            }
            BorgChecks.Facts facts = BorgChecks.factsOf(storage);
            List<RecordReadLines.Line> said = new ArrayList<>();
            said.add(new RecordReadLines.Line(CHECKED, access.text(ranOrNever(facts.checked()))));
            said.add(new RecordReadLines.Line(READ_BACK, access.text(ranOrNever(facts.readBack()))));
            BorgChecks.Ran damage = facts.damage();
            if (damage != null) {
                said.add(new RecordReadLines.Line(DAMAGE, access.text(BorgChecks.damageWords(damage))));
            }
            BorgChecks.Attempt unfinished = facts.unfinished();
            if (unfinished != null) {
                said.add(new RecordReadLines.Line(UNFINISHED, access.text(BorgChecks.unfinishedWords(unfinished,
                    facts.lastRan(unfinished.kind())))));
            }
            List<Microcopy> caches = new ArrayList<>();
            facts.cache().forEach((server, bytes) -> caches.add(HohenheimMicrocopy.BACKUP_TARGET
                .of("borg_cache_line").withArg("server", server).withArg("bytes", bytes)));
            if (!caches.isEmpty()) {
                said.add(new RecordReadLines.Line(CACHE, access.text(Microcopy.list(caches))));
            }
            lines.put(String.valueOf((Object) storage.get(BackupTargetModel.ID)), said);
        }
        return lines;
    }

    private static @NonNull Microcopy ranOrNever(BorgChecks.@Nullable Ran ran) {
        return ran == null ? HohenheimMicrocopy.BACKUP_TARGET.of("borg_check_never") : BorgChecks.ranWords(ran);
    }
}
