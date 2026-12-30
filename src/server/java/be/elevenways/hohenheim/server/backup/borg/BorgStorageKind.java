package be.elevenways.hohenheim.server.backup.borg;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.backup.HohenheimStorages;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.MicrocopyScope;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.Computed;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FormRow;
import be.elevenways.zenit.common.edit.FormSection;
import be.elevenways.zenit.common.edit.OptionRefusal;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.validation.validator.Range;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.storage.DeclaredStorage;
import be.elevenways.zenit.server.storage.StorageCheck;
import be.elevenways.zenit.server.storage.StorageConfirmation;
import be.elevenways.zenit.server.storage.StorageFact;
import be.elevenways.zenit.server.storage.StorageKind;
import be.elevenways.zenit.server.storage.StorageKinds;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The kind of a Borg repository on another server (board FO144, screens 2a to 3b): a place that takes backups of apps
 * in Borg's own form, so it keeps no files under keys ({@link #keepsFiles}).
 *
 * AIDEV-NOTE: its form starts with the address alone. The private key is Hohenheim's pending pair (BorgKeys) unless a
 * person gives one of their own; the server's key is confirmed as SFTP's is ({@link #confirmation}); the passphrase
 * is made at the Save that creates the repository (stored before it does, BorgKeys.pendingPassphrase), or given to
 * attach one that holds backups already. The Save is {@link #settle}: the Test once more, then {@code borg init} or
 * nothing, then the key and id read back; it is Hohenheim's, called before the storage's write opens its transaction
 * (cms BackupTargetSaves), whose save hook keeps what it settled, since a kind never writes a record.
 *
 * AIDEV-NOTE: module 1 of design BG0 runs every helper of a Test and a Save on this server's own Docker
 * ({@link HostModel#LOCAL_HOST_NAME}); the app's server runs those of its backups from module 2 on.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@BlastAutoLoad
public final class BorgStorageKind implements StorageKind<BorgStorageAdapter> {

    /** The kind's id; its plain word {@code borg} is how a tool names it. */
    public static final Identifier ID = HohenheimIds.id("borg");

    private static final MicrocopyScope COPY = HohenheimMicrocopy.BACKUP_TARGET.copy();

    private static final Microcopy ADDRESS_LABEL = COPY.of("borg_address");
    private static final Microcopy HOST_KEY_LABEL = COPY.of("borg_host_key");
    private static final Microcopy OWN_KEY_LABEL = COPY.of("borg_own_key");

    /** The kind's settings. */
    public static final Schema SETTINGS = new Schema();

    /** The repository's address as its server gives it. */
    public static final StringField ADDRESS = SETTINGS.addField(StringField.builder().name("address")
        .label(ADDRESS_LABEL).help(COPY.of("borg_address_help")).required().build());

    /**
     * The server's confirmed key, its whole line; filled by the confirmation (the refusal's proposal), never typed, so
     * the form carries it unseen (FO144 2a names the key the Test confirmed in its checks).
     */
    public static final StringField HOST_KEY = SETTINGS.addField(StringField.builder().name("host_key")
        .label(HOST_KEY_LABEL).help(COPY.of("borg_host_key_help")).carried().build());

    /**
     * Hohenheim's key (FO144 2a): the public line a person adds at the repository's server, said by the server from the
     * stored record (its own key) or the pending pair; never typed, never posted. Literal text in every language.
     */
    private static final StringField OWN_PUBLIC_KEY = StringField.builder().name("own_public_key")
        .label(OWN_KEY_LABEL).help(COPY.of("borg_own_key_help")).monospace().build();

    static {
        SETTINGS.addEntry(Computed.onRecord(OWN_PUBLIC_KEY, context -> ownPublicKey(storedSettings(context))));
    }

    /** A private key of the person's own; empty for the key Hohenheim made. Never shown again, stored encrypted. */
    public static final TextField PRIVATE_KEY = SETTINGS.addField(TextField.builder().name("private_key")
        .label(COPY.of("borg_private_key")).help(COPY.of("borg_private_key_help")).secret().encrypted().build());

    /** A person's statement that the repository's server lets this key add backups only. */
    public static final BooleanField APPEND_ONLY = SETTINGS.addField(BooleanField.builder("append_only")
        .defaultValue(false).label(COPY.of("borg_append_only")).help(COPY.of("borg_append_only_help")).build());

    /** The passphrase: made at a Save that creates, or given to attach. Shown only on the storage's page. */
    public static final StringField PASSPHRASE = SETTINGS.addField(StringField.builder().name("passphrase")
        .label(COPY.of("borg_passphrase")).help(COPY.of("borg_passphrase_help")).secret().encrypted().build());

    /** The repository's exported key, read back at the Save; given only for a repository that keeps it elsewhere. */
    public static final TextField REPOSITORY_KEY = SETTINGS.addField(TextField.builder().name("repository_key")
        .label(COPY.of("borg_repository_key")).help(COPY.of("borg_repository_key_help")).secret().encrypted()
        .build());

    /** The newest backup of each of the last this many days stays. */
    public static final IntegerField KEEP_DAILY = SETTINGS.addField(IntegerField.builder().name("keep_daily")
        .label(COPY.of("borg_keep_daily")).defaultValue(7).validator(Range.of(0, 3650)).build());

    /** The newest backup of each of the last this many weeks stays. */
    public static final IntegerField KEEP_WEEKLY = SETTINGS.addField(IntegerField.builder().name("keep_weekly")
        .label(COPY.of("borg_keep_weekly")).defaultValue(4).validator(Range.of(0, 520)).build());

    /** The newest backup of each of the last this many months stays. */
    public static final IntegerField KEEP_MONTHLY = SETTINGS.addField(IntegerField.builder().name("keep_monthly")
        .label(COPY.of("borg_keep_monthly")).defaultValue(3).validator(Range.of(0, 1200)).build());

    static {
        // FO144 2a: a key of one's own and the passphrase each wait behind a link, folded until used.
        SETTINGS.addSection(FormSection.behindLink("own_key", COPY.of("borg_own_key_link"), PRIVATE_KEY.getName())
            .describe(COPY.of("borg_own_key_note")));
        // The repository key belongs to a repository that already holds backups (one Borg keeps in keyfile mode; a
        // repository Hohenheim creates is repokey), so it waits behind the passphrase's link with it: no Advanced card.
        SETTINGS.addSection(FormSection.behindLink("passphrase", COPY.of("borg_passphrase_link"),
            PASSPHRASE.getName(), REPOSITORY_KEY.getName()).titled(COPY.of("borg_passphrase"))
            .describe(COPY.of("borg_passphrase_lead")));
        // FO144 2a: the three in one row under one heading, a sentence under it saying the numbers entered.
        SETTINGS.addRow(FormRow.of(KEEP_DAILY.getName(), KEEP_WEEKLY.getName(), KEEP_MONTHLY.getName())
            .labelled(COPY.of("borg_keep_label"))
            .noted(COPY.of("borg_keep_help"), KEEP_DAILY.getName(), KEEP_WEEKLY.getName(), KEEP_MONTHLY.getName()));
    }

    private static final StorageConfirmation<BorgStorageAdapter> CONFIRMATION = new StorageConfirmation<>(
        HOST_KEY.getName(), COPY.of("borg_confirm_question"), COPY.of("borg_confirm_help"),
        COPY.of("borg_confirm"), BorgStorageAdapter::presentedHostKey);

    /** The one instance, registered as the class loads. */
    public static final BorgStorageKind INSTANCE = new BorgStorageKind();

    static {
        StorageKinds.register(INSTANCE);
        // The pending key and a kept passphrase are taken once a storage holding them is written, never before: a
        // refused save keeps them.
        BackupTargetModel.SCHEMA.addAfterSaveHook(context -> {
            Row row = context.getRow();
            if (row != null && ID.toString().equals(String.valueOf((Object) row.get(BackupTargetModel.KIND)))) {
                Map<String, Object> settings = RawValues.map(row.get(BackupTargetModel.SETTINGS));
                String held = textOf(settings.get(PRIVATE_KEY.getName()));
                if (held != null) {
                    BorgKeys.taken(held);
                }
                String passphrase = textOf(settings.get(PASSPHRASE.getName()));
                String address = textOf(settings.get(ADDRESS.getName()));
                if (passphrase != null && address != null) {
                    BorgKeys.passphraseTaken(BorgAddress.parse(address), passphrase);
                }
            }
        });
        // Where the recovery archive goes is picked from every storage; a Borg one stays listed, off with its reason,
        // while the rule that refuses it the archive refuses it (FO144 6), and a write newly naming it is refused so.
        HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET.judgeOptions(context -> storage -> {
            Microcopy refused = BorgDumps.recoveryRefusal(storage);
            return refused == null ? null : OptionRefusal.refused(refused);
        });
    }

    private BorgStorageKind() {
    }

    @Override
    public @NonNull Identifier typeId() {
        return ID;
    }

    @Override
    public @NonNull MicrocopyScope labelScope() {
        return COPY;
    }

    @Override
    public @NonNull String getDisplayName() {
        return "Borg repository";
    }

    @Override
    public @NonNull Microcopy getDescription() {
        return COPY.of("borg_description");
    }

    /** After the kinds of file store, as FO144 2a draws the kind cards. */
    @Override
    public int position() {
        return 40;
    }

    @Override
    public Icon getIcon() {
        return Icon.of("box-archive");
    }

    @Override
    public @NonNull Schema getSchema() {
        return SETTINGS;
    }

    /** Only an operator declares one: its helpers run on this server's own Docker. */
    @Override
    public boolean tenantsMayDeclare() {
        return false;
    }

    @Override
    public boolean keepsFiles() {
        return false;
    }

    @Override
    public void judge(@NonNull Map<String, Object> settings) {
        String address = String.valueOf(settings.get(ADDRESS.getName()));
        try {
            BorgAddress.parse(address);
        } catch (IllegalArgumentException unreadable) {
            throw Violations.ofField(ADDRESS.getName(), null, COPY.of(BorgAddress.namesIpv6(address)
                ? "borg_address_ipv6" : "borg_address_invalid"));
        }
        String key = textOf(settings.get(PRIVATE_KEY.getName()));
        if (key != null) {
            try {
                BorgKeys.publicOf(key);
            } catch (IllegalArgumentException unreadable) {
                throw Violations.ofField(PRIVATE_KEY.getName(), null, COPY.of("borg_private_key_unreadable"));
            }
        }
        String hostKey = textOf(settings.get(HOST_KEY.getName()));
        if (hostKey != null) {
            try {
                HostKeys.keyLineOf(hostKey);
            } catch (IllegalArgumentException unreadable) {
                throw Violations.ofField(HOST_KEY.getName(), null, COPY.of("borg_host_key_invalid"));
            }
        }
    }

    @Override
    public @NonNull List<URI> addresses(@NonNull Map<String, Object> settings) {
        return List.of(addressOf(settings).dialled());
    }

    @Override
    public @NonNull BorgStorageAdapter open(@NonNull String name, @NonNull Map<String, Object> settings,
                                            @NonNull OutboundUrlGuard guard) {
        return new BorgStorageAdapter(settingsOf(name, settings, knownIdOf(name)), guard);
    }

    @Override
    public @NonNull List<StorageFact> facts(@NonNull Map<String, Object> settings) {
        BorgAddress address = addressOf(settings);
        List<StorageFact> facts = new ArrayList<>();
        facts.add(StorageFact.listed(ADDRESS_LABEL, address.spelled(),
            COPY.of("borg_address_listed").withArg("value", address.spelled())));
        // The list's second line under the address (FO144 1): what it keeps; never a fact of the page's Where card.
        facts.add(StorageFact.listed(COPY.of("borg_keeps_label"), "",
            COPY.of("borg_keeps_listed").withArg("rule", BorgKeepWords.rule(BorgBackups.keepOf(settings), false))));
        String hostKey = textOf(settings.get(HOST_KEY.getName()));
        if (hostKey != null) {
            facts.add(new StorageFact(HOST_KEY_LABEL, BorgRepository.fingerprintOf(hostKey)));
        }
        facts.add(new StorageFact(OWN_KEY_LABEL, ownPublicKey(settings)));
        return facts;
    }

    @Override
    public @NonNull StorageConfirmation<BorgStorageAdapter> confirmation() {
        return CONFIRMATION;
    }

    /**
     * What a Save of a Borg storage settled outside the write's transaction, for the write to keep.
     *
     * @param refused      the check that refused the Save, in the Test's words; null when it is settled
     * @param settings     the settings the storage keeps from now on (its key, the passphrase, the repository key)
     *                     beside the ones it was given; null when it keeps what it holds
     * @param repository   what it read of the repository; null when it keeps what it holds
     * @param wroteNothing whether a refused Save is known to have written nothing on the repository's server
     */
    public record Settled(@Nullable StorageCheck refused, @Nullable Map<String, Object> settings,
                          @Nullable Map<String, Object> repository, boolean wroteNothing) {

        @Override
        public @NonNull String toString() {
            return "Settled[" + (this.refused != null ? "refused" : String.valueOf(this.repository)) + "]";
        }
    }

    /**
     * The Save of a Borg storage whose trial passed: a storage holding a repository already is checked once more
     * against the repository's id it holds; any other creates the repository or attaches the one there. It reaches
     * the repository's server, so it runs before the write's transaction; the write keeps what it answers.
     *
     * @param id the stored storage's id, null for a new one
     */
    public static @NonNull Settled settle(@Nullable Object id, @NonNull DeclaredStorage declaration) {
        Map<String, Object> settings = StorageKinds.settings(INSTANCE, declaration.settings());
        OutboundUrlGuard guard = StorageKinds.guardFor(declaration);
        Row stored = id == null ? null : Models.get(BackupTargetModel.class).findById(id);
        Map<String, Object> held = stored == null ? Map.of() : RawValues.map(stored.get(BackupTargetModel.REPOSITORY));
        String knownId = textOf(held.get(BorgRepository.ID));
        if (knownId != null) {
            BorgRepository.Checked checked = BorgRepository.check(settingsOf(declaration.name(), settings, knownId),
                guard);
            return new Settled(checked.check().isUsable() ? null : checked.check(), null, null, true);
        }
        BorgRepository.Settings given = settingsOf(declaration.name(), settings, null);
        BorgRepository.Saved saved;
        try {
            saved = BorgRepository.save(given, guard);
        } catch (BorgRepository.BorgRefusal refused) {
            return new Settled(refused.check(), null, null, refused.wroteNothing());
        }
        Map<String, Object> written = new LinkedHashMap<>();
        written.put(PRIVATE_KEY.getName(), given.privateKey());
        written.put(PASSPHRASE.getName(), saved.passphrase());
        written.put(REPOSITORY_KEY.getName(), saved.repositoryKey());
        return new Settled(null, written, saved.repository(), false);
    }

    /**
     * @return whether two declarations name the same repository the same way: its address, the server's key, the key
     *         and passphrase given and the repository key given, as typed (never as resolved from what is pending)
     */
    public static boolean sameRepository(@NonNull DeclaredStorage one, @NonNull DeclaredStorage other) {
        for (String entry : List.of(ADDRESS.getName(), HOST_KEY.getName(), PRIVATE_KEY.getName(),
                PASSPHRASE.getName(), REPOSITORY_KEY.getName())) {
            if (!Objects.equals(textOf(one.settings().get(entry)), textOf(other.settings().get(entry)))) {
                return false;
            }
        }
        return one.name().equals(other.name());
    }

    /** @return the public key a person adds at the repository's server: the storage's own, else the pending one */
    public static @NonNull String ownPublicKey(@NonNull Map<String, Object> settings) {
        String key = textOf(settings.get(PRIVATE_KEY.getName()));
        return (key == null ? BorgKeys.pendingPublicKey() : BorgKeys.publicOf(key)).fileLine();
    }

    /** @return the settings the edit context's record stores when it is a Borg storage, else none (a create form) */
    private static @NonNull Map<String, Object> storedSettings(@NonNull EditContext context) {
        return context.record() instanceof Row row && ID.equals(HohenheimStorages.kindOf(row))
            ? RawValues.map(row.get(BackupTargetModel.SETTINGS)) : Map.of();
    }

    /** @return the address the settings name, judged already by {@link #judge} */
    static @NonNull BorgAddress addressOf(@NonNull Map<String, Object> settings) {
        return BorgAddress.parse(String.valueOf(settings.get(ADDRESS.getName())));
    }

    /**
     * @return what a check of these settings is given; a storage given no passphrase is given the one Hohenheim kept
     *         for a repository it created at that address, if any
     */
    static BorgRepository.@NonNull Settings settingsOf(@NonNull String name, @NonNull Map<String, Object> settings,
                                                      @Nullable String knownId) {
        String key = textOf(settings.get(PRIVATE_KEY.getName()));
        BorgAddress address = addressOf(settings);
        String passphrase = textOf(settings.get(PASSPHRASE.getName()));
        return new BorgRepository.Settings(name, HostModel.LOCAL_HOST_NAME, address,
            textOf(settings.get(HOST_KEY.getName())), key != null ? key : BorgKeys.pendingPrivateKey(),
            passphrase != null ? passphrase : BorgKeys.heldPassphrase(address),
            textOf(settings.get(REPOSITORY_KEY.getName())), knownId);
    }

    /** @return the repository id the saved storage of that name holds, null for none */
    private static @Nullable String knownIdOf(@NonNull String name) {
        Row row = Models.get(BackupTargetModel.class).find().where(BackupTargetModel.NAME.eq(name)).first();
        return row == null || !ID.equals(HohenheimStorages.kindOf(row)) ? null
            : textOf(RawValues.map(row.get(BackupTargetModel.REPOSITORY)).get(BorgRepository.ID));
    }

    /** @return a setting's text, a secret's revealed; null for none or blank */
    public static @Nullable String textOf(@Nullable Object value) {
        String text = value instanceof Secret secret ? secret.reveal() : value == null ? null : String.valueOf(value);
        return text == null || text.isBlank() ? null : text;
    }
}
