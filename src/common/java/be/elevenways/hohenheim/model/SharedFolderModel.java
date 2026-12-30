package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordModels;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.BooleanField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * One folder of a server that several of its apps use and that people open from their own computers: its name, where
 * it lives (a storage area of the server, or another machine's folder mounted there), its size limit and the one group
 * number its writers share; the apps using it are {@link SharedFolderUseModel} rows.
 *
 * AIDEV-NOTE: it is no storage area (an area is where folders live, this is a folder) and no instance volume: every
 * {@code instance_volumes} row is snapshotted, backed up, filled from an image, moved and deleted WITH its app, and a
 * film library must get none of that through a forgotten condition (DESIGN-shared-folders section 3). Its place is
 * derived, {@code <area root>/shared/<name>}, never an all-digits first segment, so it never reads as an app's folder.
 *
 * AIDEV-NOTE: the server, the area and the group are chosen once, when it is made, and never change: every mount of
 * every app using it and every file's group hang on them (SharedFolders).
 *
 * AIDEV-NOTE: a folder on another machine ({@link #REMOTE_KIND} set) has no area, size limit or group: the other
 * machine owns its files and their numbers, and Hohenheim never changes an owner or group there (SharedFolders). Its
 * place is the helper's mount point, {@code /srv/hohenheim/remote/sf<id>} (RemoteFolders).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class SharedFolderModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("shared_folder");
    /** The shared folder model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SharedFolderModel> REF = ModelRef.of(SharedFolderModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a shared folder is named by in an assistant's tools: "SF1"; its folder over SFTP from the start. */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "SF").requiredAtBirth(folder -> true));

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The server it lives on; the apps using it are apps of that server. */
    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id").required()
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_server"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(HostModel.MODEL_ID))).build());

    /** What its maker typed: one plain path segment, unique per server and never translated. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").required()
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_name"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_name_help")).build());

    /** The storage area it lives on ({@code storage_areas}); null for the server's first area. */
    public static final IntegerField AREA_ID = SCHEMA.addField(IntegerField.builder().name("area_id").nullable(true)
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_area")).visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** Its size limit where its area enforces one; null for none, so it may fill its area. */
    public static final LongField QUOTA_BYTES = SCHEMA.addField(LongField.builder().name("quota_bytes")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_quota"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_quota_help")).byteSize(ByteUnit.BYTE)
        .absent(HohenheimMicrocopy.SHARED_FOLDER.of("sf_quota_none")).build());

    /** The group every directory of it carries, which its writers run in; allocated when it is made. */
    public static final IntegerField GROUP_ID = SCHEMA.addField(IntegerField.builder().name("group_id")
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_group")).visibleIn(EditView.DETAIL).build());

    /**
     * Why the folder's machine refused to enter it in its ledger of group numbers with its own number, the helper's
     * own words; null while the ledger holds it (SharedFolders.settleLedgers).
     */
    public static final TextField LEDGER_REFUSAL = SCHEMA.addField(TextField.builder().name("ledger_refusal")
        .label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_ledger_refusal")).visibleIn(EditView.DETAIL).build());

    /**
     * The other group numbers of the shared window its top folders carry, a JSON list: a folder made from a pool of
     * drives as they are keeps the group each of its drives' top folders came with, and its writers run in every one
     * beside {@link #GROUP_ID}; null for none. Set when it is made and never changed.
     */
    public static final TextField INNER_GROUPS = SCHEMA.addField(TextField.builder().name("inner_groups")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_inner_groups")).visibleIn(EditView.DETAIL)
        .build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** How another machine gives out the folder ({@code RemoteFolderKinds}); null for a folder on a storage area. */
    public static final StringField REMOTE_KIND = SCHEMA.addField(StringField.builder().name("remote_kind")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_kind"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_kind_help")).visibleIn(EditView.CREATE, EditView.DETAIL)
        .build());

    /** The other machine's name or address, never translated: what its NFS Kerberos principal and the mount carry. */
    public static final StringField REMOTE_ADDRESS = SCHEMA.addField(StringField.builder().name("remote_address")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_address")).placeholder("nas.example")
        .monospace().visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /**
     * The address the machine named by {@link #REMOTE_ADDRESS} is reached at, for a kind that takes one
     * (RemoteFolderKind.takesAddress); null to look the name up. Its server's helper names it so in its own block of
     * the server's /etc/hosts while the folder is mounted, as rpc.gssd needs the name to resolve.
     */
    public static final StringField REMOTE_IP = SCHEMA.addField(StringField.builder().name("remote_ip")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_ip"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_ip_help")).placeholder("192.0.2.10").monospace()
        .visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** The folder there, as the other machine gives it out: an absolute path, never translated. */
    public static final StringField REMOTE_PATH = SCHEMA.addField(StringField.builder().name("remote_path")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_path")).placeholder("/volume1/archive")
        .monospace().visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** The version of its kind it is mounted with; null for the kind's first ({@code RemoteFolderKind.versions}). */
    public static final StringField REMOTE_VERSION = SCHEMA.addField(StringField.builder().name("remote_version")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_version"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_version_help"))
        .visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** The mount's further options, a comma list the helper's remote-mount arm allows; null for none. */
    public static final StringField REMOTE_OPTIONS = SCHEMA.addField(StringField.builder().name("remote_options")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_options"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_options_help")).monospace()
        .visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** The account the other machine is signed in to with, for a kind that signs in; never translated. */
    public static final StringField REMOTE_ACCOUNT = SCHEMA.addField(StringField.builder().name("remote_account")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_account"))
        .visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** That account's password: encrypted at rest, handed to the helper on stdin alone (RemoteMounts). */
    public static final StringField REMOTE_PASSWORD = SCHEMA.addField(StringField.builder().name("remote_password")
        .nullable(true).secret().encrypted().label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_password"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_password_help"))
        .visibleIn(EditView.CREATE).build());

    /**
     * The Kerberos principal an NFS folder's files are written as (sec=krb5, krb5i or krb5p), the number of the server
     * its ticket is kept for, and its keytab, base64, encrypted at rest and handed to the helper on stdin alone.
     */
    public static final StringField REMOTE_PRINCIPAL = SCHEMA.addField(StringField.builder().name("remote_principal")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_principal"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_principal_help")).placeholder("archive@EXAMPLE.ORG")
        .monospace().visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /** The server's number {@link #REMOTE_PRINCIPAL}'s ticket is kept for: the uid its apps write the folder as. */
    public static final IntegerField REMOTE_UID = SCHEMA.addField(IntegerField.builder().name("remote_uid")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_uid"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_uid_help")).visibleIn(EditView.CREATE, EditView.DETAIL)
        .build());

    /** {@link #REMOTE_PRINCIPAL}'s keytab, base64 ({@code base64 -w0 archive.keytab}). */
    public static final StringField REMOTE_KEYTAB = SCHEMA.addField(StringField.builder().name("remote_keytab")
        .nullable(true).secret().encrypted().label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_keytab"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_keytab_help")).visibleIn(EditView.CREATE).build());

    /** Since when the other machine's folder is away (not mounted, or not answering); null while it is there. */
    public static final DateTimeField AWAY_SINCE = SCHEMA.addField(DateTimeField.builder().name("away_since")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_away_since")).visibleIn(EditView.DETAIL)
        .build());

    /**
     * Whether {@link #REMOTE_UID} may be a user who logs in on the server: its {@code /tmp/krb5cc_<uid>} is then that
     * user's own ticket cache, which Hohenheim owns from then on and replaces with the folder's principal.
     */
    public static final BooleanField HOST_USER_TICKETS = SCHEMA.addField(BooleanField.builder("host_user_tickets")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_host_user_tickets"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_host_user_tickets_help"))
        .visibleIn(EditView.CREATE, EditView.DETAIL).build());

    /**
     * What the last look at the other machine's folder found, as RemoteMounts.Facts writes it: its page and an app's
     * start read it, never the machine itself (RemoteFolders.watch stores it).
     */
    public static final TextField REMOTE_SEEN = SCHEMA.addField(TextField.builder().name("remote_seen").nullable(true)
        .build());

    /** When {@link #REMOTE_SEEN} was looked at. */
    public static final DateTimeField REMOTE_SEEN_AT = SCHEMA.addField(DateTimeField.builder().name("remote_seen_at")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_seen_at")).visibleIn(EditView.DETAIL)
        .build());

    /** How many looks in a row found it there (at most two): the apps that waited start again at the second. */
    public static final IntegerField REMOTE_THERE_RUNS = SCHEMA.addField(IntegerField.builder()
        .name("remote_there_runs").nullable(true).build());

    /** Why its last mount or ticket was refused, the helper's own words; null once it is mounted. */
    public static final TextField REMOTE_REFUSAL = SCHEMA.addField(TextField.builder().name("remote_refusal")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_refusal")).visibleIn(EditView.DETAIL)
        .build());

    /**
     * The app this folder was made for through its sandbox key, used by that app's computers alone; null for a folder of
     * its server, as every folder an operator makes. Set once, by the sandbox side, and changed by nobody.
     */
    public static final IntegerField OWNER_APP_ID = SCHEMA.addField(IntegerField.builder().name("owner_app_id")
        .nullable(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_owner"))
        .attribute(FieldAttributes.NAMES_RECORD_OF, RecordModels.supplied(() -> List.of(InstanceModel.MODEL_ID)))
        .filterable(false).build());

    /**
     * The last Repair access of the folder, as AccessRepairs keeps it (JSON): which top folder, how far it got, what it
     * counted and changed, where an interrupted one goes on; null while none ever ran. Written by an update of the row
     * alone, never a save: a walk's progress is no change of the folder's history.
     */
    public static final TextField ACCESS_REPAIR = SCHEMA.addField(TextField.builder().name("access_repair")
        .nullable(true).build());

    /** When the last Repair access of the folder ended (done, stopped or failed); null while none ever ended. */
    public static final DateTimeField ACCESS_REPAIRED_AT = SCHEMA.addField(DateTimeField.builder()
        .name("access_repaired_at").nullable(true).build());

    /**
     * Whether the folder puts right by itself, hourly, what a writer set otherwise or moved in (AccessRepairs.keep):
     * on for every folder until a person switches it off.
     */
    public static final BooleanField KEEPS_ACCESS = SCHEMA.addField(BooleanField.builder("keeps_access")
        .defaultValue(true).label(HohenheimMicrocopy.SHARED_FOLDER.of("sf_keeps_access"))
        .help(HohenheimMicrocopy.SHARED_FOLDER.of("sf_keeps_access_help")).build());

    /**
     * How the folder keeps its own access, as AccessRepairs keeps it (JSON): from when on its next walk judges, where
     * a walk under way goes on, and when it last put something right; null while it never walked for it. Written by
     * an update of the row alone, never a save.
     */
    public static final TextField ACCESS_KEPT = SCHEMA.addField(TextField.builder().name("access_kept")
        .nullable(true).build());

    /**
     * What the folder holds as its area's own accounting last measured it (the disk sweep, ObserveInstanceDisk); null
     * where the last measure could not say or none ran. Written by an update of the row alone, never a save: a measure
     * is no change of the folder's history.
     */
    public static final LongField USED_BYTES = SCHEMA.addField(LongField.builder().name("used_bytes")
        .nullable(true).byteSize(ByteUnit.BYTE).build());

    /** A measure's use and an access walk's progress are bookkeeping, no change of the folder. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .except(USED_BYTES, ACCESS_REPAIR, ACCESS_KEPT));

    static {
        AssistantNoun.declare(MODEL_ID, SharedFolderModel.class, "shared_folder");
        SCHEMA.setDisplayFields(NAME);
        // The row and the folder's making on its server commit together: a folder that could not be made, or given
        // its group, leaves no row, and the number claimed for it is given back (SharedFolders).
        SCHEMA.saveAtomically();
    }

    /** @return the shared folders of one server, by name */
    public @NonNull List<Row> findOnServer(int serverId) {
        return find().noCache().where(SERVER_ID.eq(serverId)).orderBy(NAME, SortOrder.ASC).all();
    }

    /** @return the folder named so on that server, null for none */
    public @Nullable Row findNamed(int serverId, @NonNull String name) {
        return find().noCache().where(SERVER_ID.eq(serverId)).and(NAME.eq(name)).first();
    }

    /** @return the folders the apps own, by name, read through shared_folders_owner_app_id_index */
    public @NonNull List<Row> findOwnedBy(@NonNull List<Integer> appIds) {
        if (appIds.isEmpty()) {
            return List.of();
        }
        return find().noCache().where(OWNER_APP_ID.in(appIds)).orderBy(NAME, SortOrder.ASC).all();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("shared folder", "shared folders", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("gedeelde map", "gedeelde mappen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SharedFolder"; }
    @Override public String getTableName() { return "shared_folders"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // What a deploy mounts from: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
