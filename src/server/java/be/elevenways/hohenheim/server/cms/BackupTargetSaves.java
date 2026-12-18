package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.resource.RowWriteCall;
import be.elevenways.zenit.cms.common.resource.RowWriter;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.storage.DeclaredStorage;
import be.elevenways.zenit.server.storage.StorageKinds;
import be.elevenways.zenit.server.storage.StorageOwner;
import be.elevenways.zenit.server.storage.StorageReadings;
import be.elevenways.zenit.server.storage.StorageTrial;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The part of a storage's save that reaches another server, run before the write's transaction: its kind's trial (the
 * check a Test runs), and for a Borg storage its repository created or attached ({@link BorgStorageKind#settle}); the
 * save hook inside the transaction only keeps what they settled ({@link #checkedBefore}).
 *
 * AIDEV-NOTE: inside the transaction a Borg Save held SQLite's one writer for 60 to 80 s (BL1, Daystrom runs 168 and
 * 171 to 174) and lost the instance lease. Out here a passphrase Hohenheim makes, or one a person typed for a
 * repository the Save creates, is committed on its own (BorgKeys) before {@code borg init} runs, so a Hohenheim that
 * dies in the middle of a Save leaves the passphrase of any repository it made, and the next Save attaches with it.
 *
 * AIDEV-NOTE: the declaration is read from the call's values as the form's Test reads them (a blank secret was given
 * its stored value back before the wrapper runs). The hook compares it with the row it writes: a Borg storage that
 * differs is refused STALE (a change landed meanwhile), and an operator's Borg storage no wrapper checked fails closed;
 * any other kind that differs, or that no wrapper checked (a caller judging a row directly), is tried in the hook as
 * before: a folder on a storage area, whose folder the hook itself makes, among them.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class BackupTargetSaves {

    /** What the wrapper checked and settled for the one write it runs. */
    private static final ScopedValue<Prepared> PREPARED = ScopedValue.newInstance();

    /**
     * @param declaration the storage as the wrapper checked it
     * @param settled     what a Borg storage's Save settled, null for any other kind
     */
    private record Prepared(@NonNull DeclaredStorage declaration, BorgStorageKind.@Nullable Settled settled) {
    }

    private BackupTargetSaves() {
    }

    /**
     * Wraps a storage's create or update: its trial runs here, before the write, and refuses in the Test's words; a
     * Borg storage's repository is made or attached here too.
     */
    static @NonNull Object around(@NonNull RowWriteCall call, @NonNull RowWriter framework) {
        OperationInput.Values values = call.merged();
        Object area = values.get(AreaStorages.AREA);
        if (area != null && !String.valueOf(area).isBlank()) {
            // A folder on a storage area of this server: made by the hook, and no other server is reached.
            return framework.write(call);
        }
        Row stored = call.record();
        Row row = Models.get(BackupTargetModel.class).createEmptyRow();
        row.set(BackupTargetModel.ID, stored == null ? null : stored.get(BackupTargetModel.ID));
        row.set(BackupTargetModel.NAME, values.get(BackupTargetModel.NAME));
        row.set(BackupTargetModel.KIND, values.get(BackupTargetModel.KIND));
        row.set(BackupTargetModel.SETTINGS, BackupTargetParts.revealed(RawValues.map(values.get(
            BackupTargetParts.SETTINGS))));
        row.set(BackupTargetModel.PRIVATE_ADDRESSES_ALLOWED, values.get(BackupTargetModel.PRIVATE_ADDRESSES_ALLOWED));
        StorageOwner owner = stored == null ? HohenheimStorages.ownerOfCreator(call.access())
            : HohenheimStorages.ownerOf(stored);
        HohenheimStorages.keepSwitchesOperators(row, owner);
        DeclaredStorage declaration;
        try {
            // The same judgements the save hook makes first: an SSH-era row keeps its link to its host record, and a
            // folder on a storage area stays on it and is there, so no trial makes one beneath an empty mount point.
            HohenheimStorages.keepHostRecordLink(row);
            AreaStorages.requireStays(row);
            AreaStorages.requireThere(row);
            declaration = HohenheimStorages.declarationOf(row, owner);
        } catch (RuntimeException unreadable) {
            // Refused by the save's own judgement, in its words, before anything is reached.
            return framework.write(call);
        }
        // What refuses without a server first: a name taken would otherwise come after a repository was made.
        BackupTargetParts.judgeName(row);
        requirePrepared(declaration, call.access());
        StorageTrial trial = StorageKinds.trial(declaration);
        if (stored != null) {
            // A saved storage's check is what its list line says next, a failed save's included.
            StorageReadings.recordCheck(declaration.name(), trial.check());
        }
        BackupTargetParts.refuseUnfit(declaration, trial);
        BorgStorageKind.Settled settled = null;
        if (borgOfOperator(declaration)) {
            settled = BorgStorageKind.settle(row.get(BackupTargetModel.ID), declaration);
            if (settled.refused() != null) {
                // The repository answered otherwise than at the Test: its checks said at the form's foot (FO144 2b).
                BackupTargetParts.refuseSavedAgain(declaration, settled);
            }
        }
        return ScopedValue.where(PREPARED, new Prepared(declaration, settled)).call(() -> framework.write(call));
    }

    /**
     * Refuses a Test or a Save of an operator's Borg storage while the server its helpers run on has no Borg image:
     * the server's prepare run is started (or the open one found) and named in the refusal's words.
     *
     * @throws Violations the words of {@link BorgPreparation#preparing}
     */
    static void requirePrepared(@NonNull DeclaredStorage declaration, @NonNull AccessContext asking) {
        if (!borgOfOperator(declaration)) {
            return;
        }
        Microcopy preparing = BorgPreparation.preparing(HostModel.LOCAL_HOST_NAME, asking);
        if (preparing != null) {
            throw Violations.ofForm(preparing);
        }
    }

    /**
     * Keeps on the row what the wrapper settled for it: a Borg storage's key, passphrase, repository key and what was
     * read of the repository.
     *
     * @return whether the wrapper checked this very storage, so the save asks nothing more of it
     * @throws DomainRefusal         STALE when the wrapper checked a Borg storage the row no longer is
     * @throws IllegalStateException for an operator's Borg storage no wrapper checked
     */
    static boolean checkedBefore(@NonNull Row row, @NonNull DeclaredStorage declaration) {
        Prepared prepared = PREPARED.isBound() ? PREPARED.get() : null;
        boolean borg = borgOfOperator(declaration);
        if (prepared == null) {
            if (borg) {
                throw new IllegalStateException("The Borg storage '" + declaration.name() + "' reaches its"
                    + " repository's server before its write's transaction, so only a save its wrapper checked writes"
                    + " it; none did");
            }
            return false;
        }
        if (!same(prepared.declaration(), declaration)) {
            if (borg) {
                throw new DomainRefusal(ZenitRefusalReason.STALE, "The Borg storage '" + declaration.name()
                    + "' changed while its repository was checked");
            }
            return false;
        }
        BorgStorageKind.Settled settled = prepared.settled();
        if (settled != null && settled.settings() != null) {
            Map<String, Object> written = new LinkedHashMap<>(RawValues.map(row.get(BackupTargetModel.SETTINGS)));
            written.putAll(settled.settings());
            row.set(BackupTargetModel.SETTINGS, written);
        }
        if (settled != null && settled.repository() != null) {
            row.set(BackupTargetModel.REPOSITORY, settled.repository());
        }
        return true;
    }

    /** @return whether two declarations are the same storage: kind, name, owner, reach and every setting's text */
    private static boolean same(@NonNull DeclaredStorage one, @NonNull DeclaredStorage other) {
        if (!one.kind().equals(other.kind()) || !one.name().equals(other.name())
                || !one.owner().equals(other.owner()) || one.reach() != other.reach()) {
            return false;
        }
        Set<String> entries = new LinkedHashSet<>(one.settings().keySet());
        entries.addAll(other.settings().keySet());
        for (String entry : entries) {
            if (!Objects.equals(BorgStorageKind.textOf(one.settings().get(entry)),
                    BorgStorageKind.textOf(other.settings().get(entry)))) {
                return false;
            }
        }
        return true;
    }

    private static boolean borgOfOperator(@NonNull DeclaredStorage declaration) {
        return BorgStorageKind.ID.equals(declaration.kind()) && declaration.owner() instanceof StorageOwner.Operator;
    }
}
