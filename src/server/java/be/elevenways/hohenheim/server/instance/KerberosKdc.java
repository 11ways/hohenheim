package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.KerberosKdcOperations;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PortFrom;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.docker.ContainerSettings;
import be.elevenways.hohenheim.server.runtime.ExecSupport;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Hohenheim's Kerberos KDC as an app like any other: a container made from the "Kerberos KDC" starter template on the
 * built-in kerberos-kdc image (MIT krb5kdc and kadmind from Debian's packages, run as their own user), its database in
 * a data folder only Hohenheim writes, its realm a question of the template, its master key a secret delivered as a
 * file, and the two acts only a KDC app takes: a kdb5_util dump loaded with the stash of the KDC it was made on, and a
 * principal's keytab kept as a secret.
 *
 * AIDEV-NOTE: no key of the realm is ever in the app's environment ({@code docker inspect}, every process's environ):
 * the master password and a loaded stash are FILE-delivered secrets (VariableDelivery.FILE), staged into the created
 * container and removed by its launcher (images/kerberos-kdc/hohenheim-kdc) once read, and an exported keytab is KEPT,
 * never delivered. A stop and every hour dump the database into the data folder (backup/kdc.dump), so a backup carries
 * a dump at most an hour older than the database files beside it, and the key that opens it is never in the folder.
 *
 * AIDEV-NOTE: a keytab is extracted with kadmin.local's {@code ktadd -norandkey}: a plain ktadd gives the principal new
 * random keys, which would lock out every machine already holding its keytab (the NAS's own nfs principal).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KerberosKdc {

    /** The built-in runtime image (RuntimeImageSeeder) the app runs on. */
    public static final String RUNTIME_IMAGE = "kerberos-kdc";

    /** The local image repository of {@link #RUNTIME_IMAGE}: every server builds it, no registry serves it. */
    public static final String IMAGE = "hohenheim/kerberos-kdc";

    /** The packaged build context of {@link #RUNTIME_IMAGE}, whose hash is its tag ({@link #reference}). */
    static final String BUILD_CONTEXT = "images/kerberos-kdc";

    /** The template's question naming the realm, which its config files read. */
    public static final String REALM_VARIABLE = "KDC_REALM";

    /** The generated secret a new realm's database is made with, and its stash from then on. */
    public static final String MASTER_PASSWORD_VARIABLE = "KDC_MASTER_PASSWORD";

    /** The secret holding a loaded KDC's stash file in base64; the launcher prefers it to the master password. */
    public static final String STASH_VARIABLE = "KDC_STASH";

    /** The app's database folder, which only the app and its acts write (InstanceVolumeModel.MANAGED). */
    public static final String DATA_VOLUME = "data";
    public static final String DATA_PATH = "/var/lib/krb5kdc";

    /** The folder a dump and a stash are uploaded into before a load, through the app's files or SFTP. */
    public static final String LOAD_VOLUME = "load";
    public static final String LOAD_PATH = "/var/lib/krb5kdc-load";

    /** Where the launcher lays the master key: in the container, outside the data folder. */
    static final String STASH_PATH = "/etc/krb5kdc/stash";

    /** The image's program, which also runs a command as the daemons' user and holds and resumes them. */
    public static final String PROGRAM = "/usr/local/sbin/hohenheim-kdc";

    /** The program's own folder in the app, the daemons' user's alone: a keytab is made there and removed. */
    static final String STATE_PATH = "/run/hohenheim-kdc";

    /** The dumps the database is kept as: every stop and every hour, and before every load. */
    static final String BACKUP_PATH = DATA_PATH + "/backup";
    public static final String STOP_DUMP = BACKUP_PATH + "/kdc.dump";
    static final String BEFORE_LOAD_PREFIX = "before-load-";

    /** How many dumps of a database a load replaced are kept, the newest. */
    static final int KEPT_BEFORE_LOAD = 3;

    /** How long a stop waits for the dump the program writes before the daemons are killed. */
    static final int STOP_GRACE_SECONDS = 60;

    /** The capability the launcher signals the daemons' user with, at a stop and a hold. */
    static final List<String> CAPABILITIES = List.of("KILL");

    /** How the realm's keys reach the app: as files its launcher reads and removes, never its environment. */
    static final Map<String, VariableDelivery> DELIVERIES = Map.of(MASTER_PASSWORD_VARIABLE, VariableDelivery.FILE,
        STASH_VARIABLE, VariableDelivery.FILE);

    /** The app's folders: the database one Hohenheim alone writes, and the load folder beside it. */
    static final List<InstanceTemplates.VolumeDeclaration> VOLUMES = List.of(
        new InstanceTemplates.VolumeDeclaration(DATA_VOLUME, DATA_PATH, null, false, false, true),
        new InstanceTemplates.VolumeDeclaration(LOAD_VOLUME, LOAD_PATH, null, false, false, false));

    /** The ledger key the starter template is seeded under. */
    static final String LEDGER_KEY = "hohenheim.kerberos-kdc-template";

    static final String KDC_CONF_PATH = "/etc/krb5kdc/kdc.conf";
    static final String KADM5_ACL_PATH = "/etc/krb5kdc/kadm5.acl";
    static final String KRB5_CONF_PATH = "/etc/krb5.conf";

    /** The app's Kerberos, kpasswd and kadmin ports, which only the local network should reach. */
    static final Set<Integer> PORTS = Set.of(88, 464, 749);

    /** The KDC's own configuration, its realm the template's question. */
    static final String KDC_CONF = "[kdcdefaults]\n"
        + "    kdc_ports = 88\n"
        + "    kdc_tcp_ports = 88\n"
        + "\n"
        + "[realms]\n"
        + "    {{" + REALM_VARIABLE + "}} = {\n"
        + "        database_name = " + DATA_PATH + "/principal\n"
        + "        acl_file = " + KADM5_ACL_PATH + "\n"
        + "        key_stash_file = " + STASH_PATH + "\n"
        + "        kadmind_port = 749\n"
        + "        kpasswd_port = 464\n"
        + "        max_life = 10h 0m 0s\n"
        + "        max_renewable_life = 7d 0h 0m 0s\n"
        + "        default_principal_flags = +preauth\n"
        + "    }\n"
        + "\n"
        + "[logging]\n"
        + "    kdc = STDERR\n"
        + "    admin_server = STDERR\n"
        + "    default = STDERR\n";

    /** Who may administer the realm through kadmind: its admin principals. */
    static final String KADM5_ACL = "*/admin@{{" + REALM_VARIABLE + "}} *\n";

    /** The libraries' configuration inside the app: its own realm, served by itself. */
    static final String KRB5_CONF = "[libdefaults]\n"
        + "    default_realm = {{" + REALM_VARIABLE + "}}\n"
        + "\n"
        + "[realms]\n"
        + "    {{" + REALM_VARIABLE + "}} = {\n"
        + "        kdc = 127.0.0.1\n"
        + "        admin_server = 127.0.0.1\n"
        + "    }\n";

    /** A realm as the template's question takes it. */
    static final String REALM_PATTERN = "[A-Z0-9][A-Z0-9.-]*";

    /** A principal a keytab is asked for: no space, quote or other word kadmin.local's query would split on. */
    private static final Pattern PRINCIPAL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/@-]{0,254}");

    /** A secret variable's key, as the variable writer takes one. */
    private static final Pattern SECRET_KEY = Pattern.compile("[A-Z][A-Z0-9_]{0,127}");

    /** A path in the load folder: plain, absolute, no way out of it. */
    private static final Pattern PLAIN_PATH = Pattern.compile("[A-Za-z0-9._/@+-]+");

    /** The largest stash or keytab this takes: a stash is under 100 bytes, a host's keytab a few hundred. */
    private static final int MOST_BYTES = 64 * 1024;

    /** How long one kdb5_util or kadmin.local run inside the app may take. */
    private static final long EXEC_TIMEOUT_MS = 2 * 60 * 1000;

    private KerberosKdc() {
    }

    /** The image reference, tagged by a hash of the packaged context: an edit of the image is a new tag. */
    public static @NonNull String reference() {
        return IMAGE + ":" + Tag.VALUE;
    }

    /** The content tag, computed once: the packaged context does not change while the server runs. */
    private static final class Tag {
        static final String VALUE = RuntimeImages.contextFingerprint(BUILD_CONTEXT, RUNTIME_IMAGE).substring(0, 16);
    }

    /** @return whether the app runs the KDC image, whichever build of it, so it takes a load and a keytab export */
    public static boolean isKdc(@NonNull Row app) {
        if (!DockerContainerKind.ID.toString().equals(app.get(InstanceModel.KIND))) {
            return false;
        }
        String reference = ContainerSettings.imageReference(InstanceModel.settingsOf(app));
        return reference != null && (reference.equals(IMAGE) || reference.startsWith(IMAGE + ":"));
    }

    /**
     * The keytab a keytab export kept in the KDC app's secret {@code secret}, for a server's Kerberos to take.
     *
     * AIDEV-NOTE: only a KEPT secret under a name an export may write is a keytab; the realm's master password and
     * stash are FILE-delivered secrets of the same app and must never come out this way.
     *
     * @return the keytab in base64, null when the app keeps no keytab under that name
     */
    public static @Nullable String keytabOf(int appId, @NonNull String secret) {
        if (!keytabSecretName(secret)) {
            return null;
        }
        String kept = new InstanceVariables().keptValue(appId, secret);
        return kept == null || kept.isBlank() ? null : kept;
    }

    /** @return whether an export may keep a keytab under {@code secret}: a secret key the app's own three never are */
    private static boolean keytabSecretName(@NonNull String secret) {
        return SECRET_KEY.matcher(secret).matches() && !secret.equals(STASH_VARIABLE)
            && !secret.equals(MASTER_PASSWORD_VARIABLE) && !secret.equals(REALM_VARIABLE);
    }

    /**
     * The keytab a caller names where a KDC app keeps it, as {@code <app code>:<secret>}, for a server's Kerberos or a
     * Kerberos folder of it: the bytes travel from the app's kept secret to the server's helper and are never answered,
     * logged or named in a refusal.
     *
     * AIDEV-NOTE: who may administer the server is the caller's own gate (server_kerberos_set's operator gate, a
     * folder's create under its server); this judges the app: a code the caller cannot read names no app, and one it
     * reads but may not manage is refused, as an administrator alone keeps a keytab there (app_kerberos act=keytab).
     *
     * @param field     the argument it came in, which a refusal names
     * @param reference {@code <app code>:<secret>}
     * @param alsoGiven whether a keytab was given as text beside it, which is refused
     * @return the keytab in base64
     * @throws Violations naming the field: no such shape, both given, no app the caller reads, one it may not manage,
     *                    one that runs no KDC, or no keytab kept under that secret
     */
    public static @NonNull String keytabFrom(@NonNull String field, @NonNull String reference, boolean alsoGiven,
                                             @Nullable AccessContext caller) {
        String given = reference.strip();
        int colon = given.lastIndexOf(':');
        String code = colon < 0 ? "" : given.substring(0, colon).strip();
        String secret = colon < 0 ? "" : given.substring(colon + 1).strip();
        if (code.isEmpty() || !SECRET_KEY.matcher(secret).matches()) {
            throw Violations.ofField(field, reference, HohenheimMicrocopy.VIOLATIONS.of("keytab_from_shape"));
        }
        if (alsoGiven) {
            throw Violations.ofField(field, reference, HohenheimMicrocopy.VIOLATIONS.of("keytab_from_beside_keytab"));
        }
        String key = caller == null ? null : RecordCodes.keyOfReadableCode(InstanceModel.MODEL_ID, code, caller);
        Row app = key == null ? null : Models.get(InstanceModel.class).findById(Integer.valueOf(key));
        if (caller == null || app == null) {
            throw Violations.ofField(field, reference, HohenheimMicrocopy.VIOLATIONS.of("keytab_from_no_app")
                .withArg("code", code));
        }
        int appId = app.get(InstanceModel.ID);
        String name = InstanceModel.nameOf(app);
        if (!HohenheimAccess.canManageInstance(caller, appId)) {
            throw Violations.ofField(field, reference, HohenheimMicrocopy.VIOLATIONS.of("keytab_from_not_yours")
                .withArg("app", name));
        }
        if (!isKdc(app)) {
            throw Violations.ofField(field, reference, HohenheimMicrocopy.VIOLATIONS.of("kdc_not_a_kdc")
                .withArg("name", name));
        }
        String keytab = keytabOf(appId, secret);
        if (keytab == null) {
            throw Violations.ofField(field, reference, HohenheimMicrocopy.VIOLATIONS.of("keytab_from_no_secret")
                .withArg("app", name).withArg("secret", secret));
        }
        return keytab;
    }

    /**
     * The template's settings: the Kerberos ports published to the server's local network alone on their own numbers
     * and a small memory, both the operator's from then on, and what the code owns ({@link #owned}).
     */
    static @NonNull Map<String, Object> settings() {
        Map<String, Object> ports = new LinkedHashMap<>();
        String local = PortFrom.SEPARATOR + PortFrom.LOCAL;
        ports.put("kerberos", "88:88/" + PublishedPort.TCP + local);
        ports.put("kerberos_udp", "88:88/" + PublishedPort.UDP + local);
        ports.put("kpasswd", "464:464/" + PublishedPort.TCP + local);
        ports.put("kpasswd_udp", "464:464/" + PublishedPort.UDP + local);
        ports.put("kadmin", "749:749/" + PublishedPort.TCP + local);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put(InstanceKindFields.IMAGE, IMAGE);
        settings.put(PublishedPort.FIELD, ports);
        settings.put(InstanceKindFields.MEMORY_LIMIT_MB, 128);
        settings.putAll(owned());
        return settings;
    }

    /**
     * What the code owns of a KDC template's and app's settings, which every boot puts back
     * (KerberosKdcTemplateSeeder.follow): the image at its current build, the capabilities its launcher needs and a
     * stop long enough for the dump every stop writes.
     */
    static @NonNull Map<String, Object> owned() {
        Map<String, Object> owned = new LinkedHashMap<>();
        owned.put("tag", Tag.VALUE);
        owned.put(DockerContainerKind.CAPABILITIES.getName(), CAPABILITIES);
        owned.put(InstanceKindFields.STOP_GRACE, STOP_GRACE_SECONDS);
        return owned;
    }

    /**
     * What a KDC app's settings warn of who may reach it: its Kerberos, kpasswd or kadmin ports open beyond the local
     * network, where anyone who reaches them may guess passwords of the realm's accounts.
     *
     * @return the warning naming those ports, null for any other app or a KDC open to its local network alone
     */
    static @Nullable Microcopy reachCaution(@NonNull Row app) {
        if (!isKdc(app)) {
            return null;
        }
        List<String> wide = new ArrayList<>();
        try {
            for (PublishedPort port : PublishedPort.of(InstanceModel.settingsOf(app))) {
                PortFrom from = port.from();
                boolean localAlone = from != null && from.localNetwork() && from.addresses().isEmpty();
                if (PORTS.contains(port.containerPort()) && !port.loopback() && !localAlone) {
                    wide.add(port.name());
                }
            }
        } catch (Violations unreadable) {
            // A spelling nobody reads publishes nothing; its own refusal says so where it is written.
            return null;
        }
        return wide.isEmpty() ? null
            : HohenheimMicrocopy.OWN_NETWORK.of("kdc_reach_wide").withArg("ports", String.join(", ", wide));
    }

    // -- the load -------------------------------------------------------------------------------------------------------

    /**
     * Loads a kdb5_util dump into the running KDC app with the daemons held: the database it replaces dumped first
     * (the newest {@value #KEPT_BEFORE_LOAD} such dumps kept), the dumped KDC's stash kept as the app's secret before
     * the database is replaced, the principals read back and a key taken out of the loaded database (both open only
     * with the right master key) and counted against the dump's, and the stash file removed from the load folder before
     * the load counts; then the dump is removed from the load folder too, and the app restarts on it. A load that does
     * not verify, or whose stash file stays in the load folder, puts the former database, stash and secret back; a dump
     * that stays is said in the answer, the load kept.
     *
     * @throws Violations every refusal in words: an app that is no KDC or does not run, a dump or stash outside its load
     *                    folder (through a link too) or unreadable, a load or a read-back that failed (the former
     *                    database then back in place), and a former database that could not be put back (where its
     *                    dump lies)
     */
    public static KerberosKdcOperations.@NonNull Loaded load(@NonNull Row app,
                                                              KerberosKdcOperations.@NonNull LoadInput input) {
        String dump = loadPath(KerberosKdcOperations.DUMP.getName(), input.dump());
        String stash = input.stash() == null || input.stash().isBlank() ? null
            : loadPath(KerberosKdcOperations.STASH.getName(), input.stash());
        int appId = app.get(InstanceModel.ID);
        InstanceService service = new InstanceService();
        KerberosKdcOperations.Loaded loaded = service.operations().exclusive(appId,
            InstanceOperationLock.Contention.REFUSE, () -> loadHeld(service, appId, dump, stash));
        Blast.log("KDC: app", appId, "loaded", loaded.principals().size(), "principals from", loaded.dump());
        // The restart stages the kept stash from the app's secret: what every later start of it reads.
        service.restart(appId, DeployTrigger.MANUAL);
        return loaded;
    }

    private static KerberosKdcOperations.@NonNull Loaded loadHeld(@NonNull InstanceService service, int appId,
                                                                  @NonNull String givenDump,
                                                                  @Nullable String givenStash) {
        Running kdc = Running.of(service.resolve(appId));
        // Every step below works on the files' real paths, read inside the app: never a link out of the load folder.
        String dump = kdc.inLoadFolder(KerberosKdcOperations.DUMP.getName(), givenDump);
        String stashPath = givenStash == null ? null
            : kdc.inLoadFolder(KerberosKdcOperations.STASH.getName(), givenStash);
        int dumped = kdc.principalsIn(dump);
        byte[] stash = stashPath == null ? null : kdc.stashIn(stashPath);
        String realm = new InstanceVariables().valuesFor(appId).get(REALM_VARIABLE);
        kdc.hold();
        InstanceVariables variables = new InstanceVariables();
        String formerSecret = variables.heldValue(appId, STASH_VARIABLE);
        byte[] formerStash = null;
        String before = null;
        boolean replacing = false;
        List<String> principals;
        try {
            boolean hadDatabase = kdc.ok("test", "-e", DATA_PATH + "/principal");
            formerStash = kdc.read(STASH_PATH);
            before = hadDatabase ? kdc.dumpBeforeLoad() : null;
            replacing = true;
            if (stash != null) {
                // Kept before the database is replaced: a restart from here on never meets a key its database lacks.
                variables.setSecret(appId, STASH_VARIABLE, Base64.getEncoder().encodeToString(stash),
                    VariableDelivery.FILE);
                kdc.write(STASH_PATH, stash);
            }
            kdc.requireAs("kdc_load_failed", "kdb5_util", "load", dump);
            principals = kdc.principals();
            if (principals.size() != dumped) {
                throw Violations.ofForm(kdc.refusal("kdc_load_count", null)
                    .withArg("dumped", dumped).withArg("read", principals.size()));
            }
            kdc.proveKeys(realm);
            // Read once, the key leaves the load folder (which a backup carries and the files tab lists) before the load
            // counts: one that stays takes the whole load back, said with where it lies, never kept in silence.
            if (stashPath != null && !kdc.removed(stashPath)) {
                throw Violations.ofForm(kdc.refusal("kdc_load_stash_left", null).withArg("path", stashPath));
            }
        } catch (Violations refused) {
            if (replacing && stash != null) {
                if (formerSecret == null) {
                    variables.removeValue(appId, null, STASH_VARIABLE);
                } else {
                    variables.setSecret(appId, STASH_VARIABLE, formerSecret, VariableDelivery.FILE);
                }
            }
            // A former database that cannot be put back keeps the daemons held, and its refusal says where its dump is.
            if (replacing) {
                kdc.putBack(formerStash, before);
            }
            kdc.resume();
            throw refused;
        }
        if (stash != null) {
            InstanceVariables.recordSet(appId, STASH_VARIABLE);
            // The master password made the database the load replaced; the stash is the key from now on.
            if (variables.heldValue(appId, MASTER_PASSWORD_VARIABLE) != null) {
                variables.unset(appId, MASTER_PASSWORD_VARIABLE);
            }
        }
        // The dump holds every principal's keys too: once the load counts it leaves the load folder as well, LAST, after
        // everything that can still fail, so a load that failed always still has its dump. One that stays is said in
        // the answer with where it lies; the load it fed is good, so it is never taken back for it.
        boolean dumpRemoved;
        try {
            dumpRemoved = kdc.removed(dump);
        } catch (Violations failed) {
            Blast.log("KDC: app", appId, "could not remove the loaded dump", dump, "-", failed.getMessage());
            dumpRemoved = false;
        }
        return new KerberosKdcOperations.Loaded(principals, stash != null, before, dump, dumpRemoved);
    }

    // -- the keytab -----------------------------------------------------------------------------------------------------

    /**
     * Keeps a principal's keytab as a secret of the running KDC app that never reaches it, its keys and their version
     * unchanged; the keytab is made in the program's own folder, read out of the app and removed, never answered or
     * logged.
     *
     * @throws Violations every refusal in words: an app that is no KDC or does not run, a principal that is no name or
     *                    the realm does not hold, a secret key that is no variable key, a keytab file that stays
     */
    public static KerberosKdcOperations.@NonNull KeytabKept exportKeytab(@NonNull Row app,
                                                                         KerberosKdcOperations.@NonNull KeytabInput input) {
        String principal = input.principal() == null ? "" : input.principal().strip();
        if (!PRINCIPAL.matcher(principal).matches()) {
            throw Violations.ofField(KerberosKdcOperations.PRINCIPAL.getName(), input.principal(),
                HohenheimMicrocopy.VIOLATIONS.of("kdc_principal_invalid"));
        }
        String secret = input.secret() == null || input.secret().isBlank() ? secretFor(principal)
            : input.secret().strip();
        if (!keytabSecretName(secret)) {
            throw Violations.ofField(KerberosKdcOperations.SECRET.getName(), input.secret(),
                HohenheimMicrocopy.VIOLATIONS.of("kdc_keytab_secret_invalid"));
        }
        int appId = app.get(InstanceModel.ID);
        InstanceService service = new InstanceService();
        return service.operations().exclusive(appId, InstanceOperationLock.Contention.REFUSE, () -> {
            Running kdc = Running.of(service.resolve(appId));
            String found = kdc.principal(principal);
            Keytab keytab = kdc.keytab("kdc_keytab_failed", found);
            if (keytab.bytes() == null || keytab.bytes().length == 0 || keytab.keys() == 0) {
                throw Violations.ofForm(kdc.refusal("kdc_keytab_empty", null).withArg("principal", found));
            }
            new InstanceVariables().setSecret(appId, secret, Base64.getEncoder().encodeToString(keytab.bytes()),
                VariableDelivery.KEPT);
            InstanceVariables.recordSet(appId, secret);
            return new KerberosKdcOperations.KeytabKept(found, secret, keytab.keys(), keytab.kvno());
        });
    }

    /** @return the secret key a principal's keytab is kept under when none is named: KEYTAB_ and its name */
    static @NonNull String secretFor(@NonNull String principal) {
        String name = principal.contains("@") ? principal.substring(0, principal.indexOf('@')) : principal;
        String key = "KEYTAB_" + name.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_");
        return key.length() > 128 ? key.substring(0, 128) : key;
    }

    // -- inputs ---------------------------------------------------------------------------------------------------------

    /**
     * @return the file's path, refused unless it is a plain absolute path inside the app's load folder; its second half,
     *         {@link Running#inLoadFolder}, follows its links inside the app once the app is reached
     */
    static @NonNull String loadPath(@NonNull String field, @Nullable String given) {
        String path = given == null ? "" : given.strip();
        boolean inside = path.startsWith(LOAD_PATH + "/") && !path.contains("/../") && !path.endsWith("/..")
            && !path.contains("/./") && !path.contains("//") && PLAIN_PATH.matcher(path).matches();
        if (!inside) {
            throw Violations.ofField(field, given,
                HohenheimMicrocopy.VIOLATIONS.of("kdc_load_outside").withArg("folder", LOAD_PATH));
        }
        return path;
    }

    /** A keytab read out of the app: its bytes, how many keys it holds and their version. */
    private record Keytab(byte @Nullable [] bytes, int keys, int kvno) {
    }

    /** The KDC app's running container, through the runtime's own exec and file lanes, which log nothing they carry. */
    private record Running(@NonNull Row app, InstanceService.@NonNull Resolved resolved, @NonNull ExecSupport exec,
                           @NonNull InstanceFileSupport files) {

        /** @throws Violations when the app is no KDC, does not run, or its runtime cannot run a command in it */
        static @NonNull Running of(InstanceService.@NonNull Resolved resolved) {
            Row app = resolved.row();
            if (!isKdc(app)) {
                throw HohenheimViolations.instanceRefusal("kdc_not_a_kdc", app, null);
            }
            InstanceOperationGuard.requireOperable(app);
            if (!(resolved.runtime() instanceof ExecSupport exec)
                    || !(resolved.runtime() instanceof InstanceFileSupport files)) {
                throw HohenheimViolations.instanceRefusal("kdc_not_a_kdc", app, null);
            }
            if (!resolved.liveStatus().running()) {
                throw HohenheimViolations.instanceRefusal("kdc_not_running", app, null);
            }
            return new Running(app, resolved, exec, files);
        }

        /** @return how the command, run as root in the app, ended; a runtime that could not run it is a refusal */
        ExecSupport.@NonNull ExecOutcome run(@NonNull String... command) {
            try {
                return this.exec.runExec(this.resolved.spec(), List.of(command), EXEC_TIMEOUT_MS);
            } catch (IOException failed) {
                throw Violations.ofForm(this.refusal("kdc_command_failed", failed));
            }
        }

        /** @return how the command, run as the daemons' user, ended: what it makes stays theirs */
        ExecSupport.@NonNull ExecOutcome runAs(@NonNull String... command) {
            List<String> argv = new ArrayList<>(List.of(PROGRAM, "as"));
            argv.addAll(List.of(command));
            return this.run(argv.toArray(String[]::new));
        }

        boolean ok(@NonNull String... command) {
            return this.run(command).succeeded();
        }

        /** Runs the command as the daemons' user, refused under {@code key} with its own output when it fails. */
        void requireAs(@NonNull String key, @NonNull String... command) {
            ExecSupport.ExecOutcome outcome = this.runAs(command);
            if (!outcome.succeeded()) {
                throw Violations.ofForm(this.refusal(key, new IOException(outcome.outputTail().strip())));
            }
        }

        /** Stops both daemons, so nothing writes the database while a load replaces it. */
        void hold() {
            ExecSupport.ExecOutcome held = this.run(PROGRAM, "hold");
            if (!held.succeeded()) {
                throw Violations.ofForm(this.refusal("kdc_hold_failed", new IOException(held.outputTail().strip())));
            }
        }

        /** Starts both daemons again after a load that was refused. */
        void resume() {
            ExecSupport.ExecOutcome resumed = this.run(PROGRAM, "resume");
            if (!resumed.succeeded()) {
                throw Violations.ofForm(this.refusal("kdc_hold_failed",
                    new IOException(resumed.outputTail().strip())));
            }
        }

        /** @return how many principals a dump holds, refused when it is no file of the app or holds none */
        int principalsIn(@NonNull String dump) {
            ExecSupport.ExecOutcome counted = this.runAs("grep", "-c", "^princ", dump);
            String count = counted.outputTail().strip();
            if (counted.exitCode() > 1 || !count.matches("\\d+")) {
                throw Violations.ofField(KerberosKdcOperations.DUMP.getName(), dump,
                    HohenheimViolations.instanceRefusalText("kdc_dump_unreadable", this.app,
                        new IOException(count)).withArg("dump", dump));
            }
            if (Integer.parseInt(count) == 0) {
                throw Violations.ofField(KerberosKdcOperations.DUMP.getName(), dump,
                    HohenheimMicrocopy.VIOLATIONS.of("kdc_dump_empty").withArg("dump", dump));
            }
            return Integer.parseInt(count);
        }

        /** @return the stash file's bytes, refused when there is none or it is no stash's size */
        byte @NonNull [] stashIn(@NonNull String path) {
            byte[] stash = this.read(path);
            if (stash == null || stash.length < 8 || stash.length > MOST_BYTES) {
                throw Violations.ofField(KerberosKdcOperations.STASH.getName(), path,
                    HohenheimMicrocopy.VIOLATIONS.of("kdc_stash_invalid").withArg("path", path));
            }
            return stash;
        }

        /**
         * Dumps the database a load replaces as {@code backup/before-load-STAMP.dump} and keeps the newest
         * {@value #KEPT_BEFORE_LOAD} of them.
         *
         * @return the dump's path
         */
        @NonNull String dumpBeforeLoad() {
            // Stamped with when the load began in epoch milliseconds: a machine's name, sorting as the loads ran.
            String name = BEFORE_LOAD_PREFIX + Now.millis() + ".dump";
            String path = BACKUP_PATH + "/" + name;
            this.requireAs("kdc_load_failed", "kdb5_util", "dump", path);
            this.runAs("rm", "-f", "--", path + ".dump_ok");
            ExecSupport.ExecOutcome listed = this.run("ls", "-1", BACKUP_PATH);
            List<String> kept = new ArrayList<>();
            for (String line : listed.outputTail().split("\n")) {
                String each = line.strip();
                if (each.startsWith(BEFORE_LOAD_PREFIX) && each.endsWith(".dump")) {
                    kept.add(each);
                }
            }
            kept.sort(null);
            for (int i = 0; i < kept.size() - KEPT_BEFORE_LOAD; i++) {
                this.runAs("rm", "-f", "--", BACKUP_PATH + "/" + kept.get(i));
            }
            return path;
        }

        /** @return the principals the database holds, read through kadmin.local with the stash beside it */
        @NonNull List<String> principals() {
            ExecSupport.ExecOutcome listed = this.runAs("kadmin.local", "-q", "listprincs");
            if (!listed.succeeded()) {
                throw Violations.ofForm(this.refusal("kdc_load_master_key",
                    new IOException(listed.outputTail().strip())));
            }
            List<String> names = new ArrayList<>();
            for (String line : listed.outputTail().split("\n")) {
                String name = line.strip();
                if (!name.isEmpty() && !name.contains(" ") && name.contains("@")) {
                    names.add(name);
                }
            }
            return names;
        }

        /**
         * Takes the realm's ticket-granting key out of the loaded database into a keytab, which only the right master key
         * decrypts, and removes it: a listing reads names alone, which a database opened with a wrong key may still give.
         *
         * @throws Violations {@code kdc_load_master_key} when no key comes out, {@code kdc_file_left} when the keytab
         *                    stays
         */
        void proveKeys(@Nullable String realm) {
            String principal = "krbtgt/" + realm + "@" + realm;
            Keytab probe = this.keytab("kdc_load_master_key", principal);
            if (probe.keys() == 0) {
                throw Violations.ofForm(this.refusal("kdc_load_master_key",
                    new IOException("no key of " + principal + " could be read")));
            }
        }

        /** @return the principal's full name as the realm holds it, refused when it holds none of that name */
        @NonNull String principal(@NonNull String asked) {
            ExecSupport.ExecOutcome read = this.runAs("kadmin.local", "-q", "getprinc " + asked);
            for (String line : read.outputTail().split("\n")) {
                if (line.startsWith("Principal: ")) {
                    return line.substring("Principal: ".length()).strip();
                }
            }
            throw Violations.ofField(KerberosKdcOperations.PRINCIPAL.getName(), asked,
                HohenheimMicrocopy.VIOLATIONS.of("kdc_principal_unknown").withArg("principal", asked));
        }

        /**
         * The principal's keytab, its keys unchanged ({@code -norandkey}), made in the program's own folder, read and
         * removed again.
         *
         * @throws Violations under {@code key} when kadmin.local fails, {@code kdc_file_left} when the file stays
         */
        @NonNull Keytab keytab(@NonNull String key, @NonNull String principal) {
            String file = STATE_PATH + "/keytab-" + SecureTokens.randomToken(9).replaceAll("[^A-Za-z0-9]", "x")
                + ".keytab";
            byte[] bytes = null;
            int keys = 0;
            int kvno = 0;
            Violations failed = null;
            try {
                // -norandkey: the keys stay the principal's own (see the class note).
                this.requireAs(key, "kadmin.local", "-q", "ktadd -k " + file + " -norandkey " + principal);
                bytes = this.read(file);
                ExecSupport.ExecOutcome listed = this.runAs("klist", "-k", file);
                for (String line : listed.outputTail().split("\n")) {
                    String[] words = line.strip().split("\\s+");
                    if (words.length == 2 && words[1].equals(principal) && words[0].matches("\\d+")) {
                        keys++;
                        kvno = Integer.parseInt(words[0]);
                    }
                }
            } catch (Violations refused) {
                failed = refused;
            }
            // A key left in the app is said before anything else: the operator must take it away.
            if (!this.removed(file)) {
                throw Violations.ofForm(this.refusal("kdc_file_left", null).withArg("path", file));
            }
            if (failed != null) {
                throw failed;
            }
            return new Keytab(bytes, keys, kvno);
        }

        /** @return whether the file is gone from the app, removed now or never there */
        boolean removed(@NonNull String path) {
            this.run("rm", "-f", "--", path);
            return !this.ok("test", "-e", path);
        }

        /**
         * {@link KerberosKdc#loadPath}'s second half, asked inside the app: the file's real path with every link
         * followed, refused unless it lies inside the load folder's own real path.
         *
         * AIDEV-NOTE: {@link #removed} runs rm and {@link #read} reads as root, so a link in the load folder (to a
         * folder or a file) would reach the rest of the app; the load works on the path this returns, never the given.
         *
         * @throws Violations under {@code field}: {@code kdc_load_missing} for no such file, {@code
         *                    kdc_load_links_outside} naming where a link leads out
         */
        @NonNull String inLoadFolder(@NonNull String field, @NonNull String checked) {
            ExecSupport.ExecOutcome real = this.run("realpath", "-e", "--", LOAD_PATH, checked);
            List<String> lines = real.succeeded() ? real.outputTail().strip().lines().toList() : List.of();
            if (lines.size() != 2) {
                throw Violations.ofField(field, checked, HohenheimMicrocopy.VIOLATIONS.of("kdc_load_missing")
                    .withArg("path", checked).withArg("folder", LOAD_PATH));
            }
            String target = lines.get(1);
            if (!target.startsWith(lines.get(0) + "/")) {
                throw Violations.ofField(field, checked, HohenheimMicrocopy.VIOLATIONS.of("kdc_load_links_outside")
                    .withArg("path", checked).withArg("folder", LOAD_PATH).withArg("target", target));
            }
            return target;
        }

        /** @return the file's bytes, null when there is none */
        byte @Nullable [] read(@NonNull String path) {
            try {
                return this.files.readFile(this.resolved.spec().handle(), path, MOST_BYTES);
            } catch (FileNotFoundException none) {
                return null;
            } catch (IOException failed) {
                throw Violations.ofForm(this.refusal("kdc_command_failed", failed));
            }
        }

        /** Writes the stash file, the daemons' user's alone. */
        void write(@NonNull String path, byte @NonNull [] content) {
            try {
                this.files.writeFile(this.resolved.spec().handle(), path, content, "0600",
                    this.resolved.spec().ownerLabels());
            } catch (IOException failed) {
                throw Violations.ofForm(this.refusal("kdc_command_failed", failed));
            }
            this.run("chown", "krb5kdc:krb5kdc", path);
        }

        /**
         * Puts the database and stash a load replaced back: the former stash, then its dump loaded again and read back
         * (or, where there was none, the loaded one destroyed).
         *
         * @throws Violations {@code kdc_rollback_failed} naming where the former database's dump lies, the daemons still
         *                    held
         */
        void putBack(byte @Nullable [] formerStash, @Nullable String before) {
            try {
                if (formerStash != null) {
                    this.write(STASH_PATH, formerStash);
                }
                if (before != null) {
                    this.requireAs("kdc_load_failed", "kdb5_util", "load", before);
                    this.principals();
                } else {
                    this.runAs("kdb5_util", "destroy", "-f");
                }
            } catch (Violations failed) {
                Blast.log("KDC: app", this.app.get(InstanceModel.ID), "could not put its former database back -",
                    HohenheimViolations.reasonOf(failed));
                throw Violations.ofForm(this.refusal("kdc_rollback_failed", failed)
                    .withArg("dump", before == null ? "" : before));
            }
        }

        /** @return a refusal's words naming the app, with the failure's words as its reason */
        @NonNull Microcopy refusal(@NonNull String key, @Nullable Throwable cause) {
            return HohenheimViolations.instanceRefusalText(key, this.app, cause == null ? new IOException("") : cause);
        }
    }
}
