package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.KerberosKdcOperations;
import be.elevenways.hohenheim.instance.StarterTemplate;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.InstanceFiles;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.instance.AppReach;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstanceResize;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.KerberosKdc;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A Kerberos KDC app on the REAL remote Docker daemon of the primary live host: made from its starter template on the
 * image the server builds, a realm of its own made at its first start with no key in any environment, its data folder
 * read but never written by the file manager, its ports reached by the server's loopback and refused to a guest off
 * the local network until its reach names it, a database dumped from a throwaway KDC loaded with that KDC's stash file
 * (a wrong stash and a foreign database without one refused with the former database kept), a user's kinit from
 * another guest, a host keytab kept as a secret that never reaches the app with its keys unchanged and a kinit -k with
 * it, that keytab taken by its name for a fresh server's Kerberos, whose missing programs are installed first, the
 * database dumped by a stop and the newest three replaced databases kept.
 *
 * AIDEV-NOTE: the throwaway KDCs and the client are plain containers of the same image on the host's own daemon,
 * named kdc1-*; the client sits on Docker's default bridge, off the server's local network, which the reach step uses.
 * The fresh server is the Debian 13 VM krb2-fresh (768 MiB), launched at the class's start so it boots meanwhile,
 * reached by incus exec as root with the installer's helper of this tree, and deleted after.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real remote Docker daemon; runs via `zenit-dev test --all`
class KerberosKdcLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on this name. */
    private static final String HOST = "kdc1-live-docker";

    private static final String REALM = "KDC1.TEST";
    private static final String SOURCE = "kdc1-source";
    private static final String CLIENT = "kdc1-client";
    private static final String FOREIGN = "kdc1-foreign";
    private static final String IMAGE = KerberosKdc.reference();
    private static final String LOAD = KerberosKdc.LOAD_PATH;
    private static final String PROGRAM = KerberosKdc.PROGRAM;
    private static final String NFS = "nfs/client.kdc1.test";

    /** A fresh Debian 13 server of this wave's own: a VM without krb5-user or nfs-common, reached by incus exec. */
    private static final String FRESH = "krb2-fresh";
    private static final String FRESH_SERVER = "kdc1-live-krb2-fresh";

    /** The btrfs filesystem the throwaway volume root is carved out of. */
    private static final String POOL = System.getProperty(
        "hohenheim.live.btrfs.path", "/var/lib/incus/storage-pools/default");

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static Boolean savedNftables;
    private static String savedVolumeRoot;
    private static String volumeRoot;
    private static Integer appId;
    private static HostShell.Shells shellsBefore;
    private static Integer freshId;

    @BeforeAll
    static void setUp() {
        remote = LiveIncusHost.requireSshLane();
        // Launched first, so it boots while the app is made; given its helper and its shell at step 7b.
        host("incus delete -f " + FRESH + " >/dev/null 2>&1; incus launch images:debian/13 " + FRESH
            + " --vm -c limits.memory=768MiB -c limits.cpu=1 >/dev/null && echo launched");
        datasource = APP.database();
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        // The app's data folder needs a volume root that quotas: a throwaway one on the host's btrfs pool.
        volumeRoot = POOL + "/kdc1-volumes-" + UUID.randomUUID();
        savedVolumeRoot = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Storage.VOLUME_ROOT);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, volumeRoot);
        Db.run(datasource, () -> {
            remote.enrollDockerThroughProduct(HOST);
            host("mkdir -p " + HostShell.quote(volumeRoot));
            VolumeBackends.Detection detection = VolumeBackends.runAndStore(HOST);
            LiveLane.require(LiveLane.Need.REMOTE_HOST, detection.backend() == HostFixtures.btrfs(),
                "the live volume root is not on btrfs: " + detection.detail());
        });
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null && appId != null) {
            Db.run(datasource, () -> {
                try {
                    new InstanceService().destroyWithData(appId);
                } catch (RuntimeException alreadyGone) {
                    System.out.println("=== cleanup: instance " + appId + " -> " + alreadyGone.getMessage());
                }
            });
        }
        if (datasource != null && freshId != null) {
            Db.run(datasource, () -> HostFixtures.remove(freshId));
        }
        if (shellsBefore != null) {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Storage.VOLUME_ROOT, savedVolumeRoot);
        if (remote != null) {
            try {
                System.out.println("=== cleanup: " + remote.hostCommand(120, "incus delete -f " + FRESH
                    + " >/dev/null 2>&1; echo the fresh server gone"));
            } catch (IOException failed) {
                System.out.println("=== cleanup: the fresh server -> " + failed.getMessage());
            }
            try {
                String base = volumeRoot.substring(volumeRoot.lastIndexOf('/') + 1);
                System.out.println("=== cleanup: " + remote.hostCommand(120, "docker rm -f " + SOURCE + " " + CLIENT
                    + " " + FOREIGN + " >/dev/null 2>&1; docker rmi " + IMAGE + " >/dev/null 2>&1; btrfs subvolume list -o "
                    + HostShell.quote(POOL) + " 2>/dev/null | awk '{print $NF}' | grep -F " + HostShell.quote(base)
                    + " | sort -r | while read -r p; do btrfs subvolume delete " + HostShell.quote(POOL)
                    + "/\"$p\" >/dev/null; done; rm -rf " + HostShell.quote(volumeRoot) + "; echo done"));
            } catch (IOException failed) {
                System.out.println("=== cleanup: containers -> " + failed.getMessage());
            }
            System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        }
    }

    @Test
    void aRealmIsLoadedIntoTheKdcAppAndServesAUserAndAHostKeytabFromAnotherGuest() {
        Db.run(datasource, () -> {
            Row server = Models.get(HostModel.class).findByName(HOST);
            String address = HostKeys.parseTarget(server.get(HostModel.SSH_TARGET)).host();
            InstanceService service = new InstanceService();
            InstanceVariables variables = new InstanceVariables();

            // 1. The app made from the starter on this server: its image built here, its realm's database made at its
            //    first start with the generated master password, which reaches the app as a file its launcher removes:
            //    no process of the app (tini, the launcher, both daemons) and no line of the container's own
            //    environment holds a key, and the daemons run as their own user.
            Row template = Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.NAME.eq(StarterTemplate.KERBEROS_KDC.familyName()))
                .where(InstanceTemplateModel.SOURCE.eq(InstanceTemplateModel.SOURCE_STARTER)).first();
            appId = new InstanceTemplates().createFromTemplate(template, "kdc1-kdc", server.get(HostModel.ID),
                Map.of("KDC_REALM", REALM), TenantConduits.operator());
            String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, appId);
            service.deploy(appId);
            Poll.until("the app's realm is made", Duration.ofSeconds(90), Duration.ofSeconds(2),
                () -> principalsInApp(handle).contains("krbtgt/" + REALM + "@" + REALM));
            assertNoKeyDelivered(handle, "step 1");
            assertThat(host("docker exec " + handle + " sh -c " + HostShell.quote("for d in /proc/[0-9]*; do"
                    + " case \"$(tr '\\0' ' ' < $d/cmdline 2>/dev/null)\" in krb5kdc*|kadmind*)"
                    + " awk '/^Uid/{print $2}' $d/status ;; esac; done")))
                .as("step 1: both daemons run as the krb5kdc user").isEqualTo("750\n750");
            assertThat(host("docker exec " + handle + " ls /var/lib/krb5kdc")).as("step 1: the key is not in the"
                + " data folder").contains("principal").doesNotContain("stash");

            // 2. The data folder is read in the file manager and never written there; a throwaway KDC of the same
            //    realm with its own master key, a user and a host principal, dumped, and its dump and stash file
            //    uploaded into the load folder as an operator does.
            InstanceFiles files = new InstanceFiles();
            assertThat(files.list(FileRoot.app(appId), "/var/lib/krb5kdc").entries()).as("step 2: read")
                .isNotEmpty();
            Violations written = catchThrowableOfType(Violations.class, () -> files.write(FileRoot.app(appId),
                "/var/lib/krb5kdc/principal", new byte[] {1}));
            assertThat((Object) written).as("step 2: never written there").isNotNull();
            assertThat(written.all().getFirst().message().key()).isEqualTo("files_managed_volume");
            host("docker rm -f " + SOURCE + " " + CLIENT + " " + FOREIGN + " >/dev/null 2>&1; docker run -d --name "
                + SOURCE + " --memory 96m --entrypoint sleep " + IMAGE + " 900");
            String dump = sourceKdc(SOURCE, "source-master");
            byte[] stash = Base64.getDecoder().decode(host("docker exec " + SOURCE
                + " base64 -w0 /etc/krb5kdc/stash"));
            long dumped = dump.lines().filter(line -> line.startsWith("princ")).count();
            files.write(FileRoot.app(appId), LOAD + "/source.dump", dump.getBytes(StandardCharsets.UTF_8));

            // 3. Who may reach it: the server itself on its loopback (its readiness probe's way), and nothing off the
            //    local network: a guest on Docker's default bridge neither connects to kadmin nor gets a ticket,
            //    until its reach names it, which the Network tab then warns of in words.
            assertThat(host("timeout 3 bash -c 'echo > /dev/tcp/127.0.0.1/749' && echo open || echo closed"))
                .as("step 3: the server reaches kadmin on its loopback").isEqualTo("open");
            assertThat(kinitFrom(address, "timeout 3 bash -c 'echo > /dev/tcp/" + address
                    + "/749' && echo open || echo closed"))
                .as("step 3: a guest off the local network does not").contains("closed").doesNotContain("open");
            assertThat(kinitFrom(address, "echo alice-secret | kinit alice@" + REALM))
                .as("step 3: nor gets a ticket").doesNotContain("Default principal");
            assertThat(AppReach.caution(row())).as("step 3: to the local network alone, no warning").isNull();
            reachAlso("172.17.0.0/16");
            assertThat(row().get(InstanceModel.SETTINGS).toString()).contains("172.17.0.0/16");
            assertThat(TenantConduits.operator().text(Objects.requireNonNull(AppReach.caution(row()))))
                .as("step 3: wider, said in words").contains("kerberos").contains("beyond the local network");

            // 4. A load that does not open is refused in words and changes nothing: a stash that is not the dumped
            //    KDC's, and a foreign database with no stash at all (the app's own key does not open it). The app
            //    keeps its database, holds no stash secret, and runs again.
            files.write(FileRoot.app(appId), LOAD + "/wrong.stash", new byte[75]);
            assertLoadRefused(new KerberosKdcOperations.LoadInput(LOAD + "/source.dump", LOAD + "/wrong.stash"),
                "step 4: a wrong stash", handle);
            host("docker run -d --name " + FOREIGN + " --memory 96m --entrypoint sleep " + IMAGE + " 900");
            files.write(FileRoot.app(appId), LOAD + "/foreign.dump",
                sourceKdc(FOREIGN, "foreign-master").getBytes(StandardCharsets.UTF_8));
            assertLoadRefused(new KerberosKdcOperations.LoadInput(LOAD + "/foreign.dump", null),
                "step 4: a foreign database with no stash", handle);

            // 4b. A link in the load folder that leads out of it is refused in words, for the dump and the stash alike,
            //     before anything is read, held or removed: the file it reaches stays where it was.
            host("docker exec " + handle + " ln -sfn /etc " + LOAD + "/out");
            for (KerberosKdcOperations.LoadInput linked : List.of(
                    new KerberosKdcOperations.LoadInput(LOAD + "/out/hostname", null),
                    new KerberosKdcOperations.LoadInput(LOAD + "/source.dump", LOAD + "/out/hostname"))) {
                Violations refused = catchThrowableOfType(Violations.class, () -> KerberosKdc.load(row(), linked));
                assertThat((Object) refused).as("step 4b: a link out refused, " + linked).isNotNull();
                assertThat(refused.all().getFirst().message().key()).as("step 4b: THE ASSERTION, as a link out")
                    .isEqualTo("kdc_load_links_outside");
            }
            assertThat(host("docker exec " + handle + " sh -c 'test -s /etc/hostname && echo kept'"))
                .as("step 4b: the file the link reaches stays").contains("kept");
            host("docker exec " + handle + " rm " + LOAD + "/out");

            // 5. The dump with its stash file: read back, counted and a key taken out with the master key, the stash
            //    kept as the app's secret delivered as a file (never in its environment), the master password gone,
            //    the database it replaced kept as a dump, the stash file and the dump itself removed from the load
            //    folder, and the app restarted on the loaded database.
            files.write(FileRoot.app(appId), LOAD + "/source.stash", stash);
            KerberosKdcOperations.Loaded loaded = KerberosKdc.load(row(),
                new KerberosKdcOperations.LoadInput(LOAD + "/source.dump", LOAD + "/source.stash"));
            assertThat(loaded.principals()).as("step 5: every dumped principal read back").hasSize((int) dumped)
                .contains("alice@" + REALM, NFS + "@" + REALM);
            assertThat(loaded.masterKey()).isTrue();
            assertThat(loaded.before()).as("step 5: the replaced database kept as a dump")
                .startsWith("/var/lib/krb5kdc/backup/before-load-");
            assertThat(host("docker exec " + handle + " ls " + LOAD)).as("step 5: neither key file stays in the load"
                + " folder").doesNotContain("source.stash").doesNotContain("source.dump");
            assertThat(loaded.dumpRemoved()).as("step 5: and the answer says the dump went").isTrue();
            assertThat(variables.heldValue(appId, KerberosKdc.STASH_VARIABLE)).as("step 5: the stash is the app's")
                .isEqualTo(Base64.getEncoder().encodeToString(stash));
            assertThat(variables.filesFor(appId)).as("step 5: delivered as a file alone")
                .containsOnlyKeys(KerberosKdc.STASH_VARIABLE);
            assertThat(variables.valuesFor(appId)).doesNotContainKeys(KerberosKdc.STASH_VARIABLE,
                KerberosKdc.MASTER_PASSWORD_VARIABLE);
            Poll.until("the app runs on the loaded database", Duration.ofSeconds(90), Duration.ofSeconds(2),
                () -> principalsInApp(handle).contains("alice@" + REALM));
            assertNoKeyDelivered(handle, "step 5");

            // 6. A user's kinit from the other guest, through the app's published Kerberos port.
            Poll.until("alice's ticket from the client", Duration.ofSeconds(60), Duration.ofSeconds(3),
                () -> kinitFrom(address, "echo alice-secret | kinit alice@" + REALM + " && klist")
                    .contains("Default principal: alice@" + REALM));

            // 7. The host's keytab kept as the app's secret that never reaches it, its keys unchanged, never
            //    answered, no keytab file left in the app; a kinit -k with it from the other guest.
            String versionBefore = keyVersions(handle);
            KerberosKdcOperations.KeytabKept kept = KerberosKdc.exportKeytab(row(),
                new KerberosKdcOperations.KeytabInput(NFS, null));
            assertThat(kept.principal()).isEqualTo(NFS + "@" + REALM);
            assertThat(kept.secret()).isEqualTo("KEYTAB_NFS_CLIENT_KDC1_TEST");
            assertThat(kept.keys()).as("step 7: a key per encryption type").isGreaterThanOrEqualTo(1);
            assertThat(kept.kvno()).as("step 7: its version").isEqualTo(1);
            assertThat(keyVersions(handle)).as("step 7: its keys unchanged by the export").isEqualTo(versionBefore)
                .contains("vno 1");
            Row keptRow = Models.get(InstanceVariableModel.class).find()
                .where(InstanceVariableModel.INSTANCE_ID.eq(appId))
                .where(InstanceVariableModel.KEY.eq(kept.secret())).first();
            assertThat((String) keptRow.get(InstanceVariableModel.KIND)).as("step 7: kept as a secret")
                .isEqualTo(InstanceVariableModel.KIND_SECRET);
            assertThat((String) keptRow.get(InstanceVariableModel.DELIVERY)).as("step 7: never delivered")
                .isEqualTo("kept");
            assertThat(variables.valuesFor(appId)).doesNotContainKey(kept.secret());
            assertThat(variables.filesFor(appId)).doesNotContainKey(kept.secret());
            assertThat(host("docker exec " + handle + " ls -A /run/hohenheim-kdc")).as("step 7: no keytab left")
                .doesNotContain(".keytab");
            String keytab = KerberosKdc.keytabOf(appId, kept.secret());
            assertThat(Base64.getDecoder().decode(keytab)).as("step 7: a keytab (version 0x0502)")
                .startsWith((byte) 5, (byte) 2);
            String keyed = clientRun(address, keytab, "base64 -d > /tmp/host.keytab && kinit -k -t /tmp/host.keytab "
                + NFS + "@" + REALM + " && klist");
            assertThat(keyed).as("step 7: kinit -k with the kept keytab")
                .contains("Default principal: " + NFS + "@" + REALM);

            // 7b. A fresh Debian 13 server, a VM without krb5-user or nfs-common, is given its NFS Kerberos with the
            //     host keytab this app keeps, named by the app's code and the secret: the programs it runs are
            //     installed through its own helper first, and said, then its Kerberos is set there; with the keytab and
            //     the krb5.conf its helper wrote, it gets the host principal's ticket from this app.
            Row fresh = freshServer();
            assertThat(onFresh("for p in kinit klist rpc.gssd nfsidmap mount.nfs; do command -v $p; done; true"))
                .as("step 7b: none of its programs there yet").isEmpty();
            reachAlso(incusBlock());
            String named = McpCalls.code(InstanceModel.MODEL_ID, appId, TenantConduits.operator()) + ":"
                + kept.secret();
            String fromApp = KerberosKdc.keytabFrom("keytab_from", named, false, TenantConduits.operator());
            assertThat(fromApp).as("step 7b: the app's keytab, by its name").isEqualTo(keytab);
            String said = TenantConduits.operator().text(RemoteFolders.setKerberos(fresh, REALM, "kdc1.test", address,
                fromApp, false));
            System.out.println("=== step 7b: " + said);
            assertThat(said).as("step 7b: THE ASSERTION, its programs installed first and said, then set")
                .contains("kinit is installed on " + FRESH_SERVER).contains("rpc.gssd is installed on " + FRESH_SERVER)
                .contains("signs in to " + REALM).doesNotContain(fromApp);
            assertThat(onFresh("for p in kinit klist rpc.gssd nfsidmap mount.nfs; do command -v $p >/dev/null"
                    + " && echo $p; done; systemctl is-active rpc-gssd"))
                .as("step 7b: its programs there, rpc.gssd running").isEqualTo("kinit\nklist\nrpc.gssd\nnfsidmap\nmount.nfs"
                    + "\nactive");
            Poll.until("step 7b: the host principal's ticket on the fresh server", Duration.ofSeconds(60),
                Duration.ofSeconds(3), () -> onFresh("export KRB5_CONFIG=/etc/hohenheim/kerberos/krb5.conf; kinit -k"
                    + " -t /etc/hohenheim/kerberos/krb5.keytab -c /tmp/krb2.cc " + NFS + "@" + REALM
                    + " 2>&1 && klist -c /tmp/krb2.cc").contains("Default principal: " + NFS + "@" + REALM));

            // 8. A stop dumps the database into the data folder, which a backup carries; the app comes back on its
            //    kept stash with no key in its environment, and a later load keeps the newest three dumps of the
            //    databases loads replaced.
            service.stop(appId);
            service.start(appId, DeployTrigger.MANUAL);
            Poll.until("the app runs again", Duration.ofSeconds(90), Duration.ofSeconds(2),
                () -> principalsInApp(handle).contains("alice@" + REALM));
            assertThat(host("docker exec " + handle + " grep -c ^princ " + KerberosKdc.STOP_DUMP))
                .as("step 8: the stop's dump holds every principal").isEqualTo(String.valueOf(dumped));
            assertNoKeyDelivered(handle, "step 8");
            files.write(FileRoot.app(appId), LOAD + "/source.dump", dump.getBytes(StandardCharsets.UTF_8));
            files.write(FileRoot.app(appId), LOAD + "/wrong.stash", new byte[75]);
            assertLoadRefused(new KerberosKdcOperations.LoadInput(LOAD + "/source.dump", LOAD + "/wrong.stash"),
                "step 8: a fourth load", handle);
            assertThat(host("docker exec " + handle + " ls /var/lib/krb5kdc/backup").lines()
                    .filter(line -> line.startsWith("before-load-")).count())
                .as("step 8: the newest three replaced databases kept").isEqualTo(3L);
        });
    }

    /**
     * Asserts no process of the app (tini, the launcher, both daemons) and no line of the container's environment
     * holds a key of the realm, and nothing is left where a key is delivered.
     */
    private static void assertNoKeyDelivered(String handle, String step) {
        assertThat(host("docker exec " + handle + " sh -c " + HostShell.quote("n=0; k=0; for d in /proc/[0-9]*; do"
                + " [ \"${d#/proc/}\" = \"$$\" ] && continue;"
                + " case \"$(tr '\\0' ' ' < $d/cmdline 2>/dev/null)\" in"
                + " *tini*|*hohenheim-kdc*|krb5kdc*|kadmind*) n=$((n+1));"
                + " if tr '\\0' '\\n' < $d/environ | grep -q '^KDC_STASH=\\|^KDC_MASTER_PASSWORD=\\|^KEYTAB_';"
                + " then k=$((k+1)); fi ;; esac; done; echo \"$n $k\"")))
            .as(step + ": tini, the launcher and both daemons hold no key").isEqualTo("4 0");
        String environment = host("docker inspect -f " + HostShell.quote("{{range .Config.Env}}{{println .}}{{end}}")
            + " " + handle);
        assertThat(environment).as(step + ": the container's environment holds the realm")
            .contains("KDC_REALM=" + REALM);
        assertThat(environment.lines().filter(line -> line.startsWith("KDC_STASH=")
                || line.startsWith("KDC_MASTER_PASSWORD=") || line.startsWith("KEYTAB_")).toList())
            .as(step + ": and no key").isEmpty();
        assertThat(host("docker exec " + handle + " ls -A /run/secrets")).as(step + ": the delivered file is gone")
            .isEmpty();
    }

    /** Asserts a load is refused as a database that does not open, and the app keeps and serves its own. */
    private static void assertLoadRefused(KerberosKdcOperations.LoadInput input, String step, String handle) {
        Violations refused = catchThrowableOfType(Violations.class, () -> KerberosKdc.load(row(), input));
        assertThat((Object) refused).as(step + ": refused").isNotNull();
        assertThat(refused.all().getFirst().message().key()).as(step + ": as a database that does not open")
            .isEqualTo("kdc_load_master_key");
        assertThat(new InstanceVariables().heldValue(appId, KerberosKdc.STASH_VARIABLE) == null
                ? "none" : "kept")
            .as(step + ": the stash secret as it was").isEqualTo(stashWas(step));
        Poll.until(step + ": the daemons run again", Duration.ofSeconds(30), Duration.ofSeconds(1),
            () -> host("docker exec " + handle + " sh -c " + HostShell.quote("ls /run/hohenheim-kdc")).lines()
                .noneMatch("held"::equals));
    }

    /** @return whether the app held a stash secret before the refused load of {@code step}: after step 5 it does */
    private static String stashWas(String step) {
        return step.startsWith("step 8") ? "kept" : "none";
    }

    /** @return the dump of a throwaway KDC of the realm made in {@code container}, with alice and the host principal */
    private static String sourceKdc(String container, String master) {
        host("docker exec " + container + " bash -c " + HostShell.quote(krb5Conf("127.0.0.1")
            + "printf '[realms]\\n " + REALM + " = {\\n  database_name = /var/lib/krb5kdc/principal\\n"
            + "  key_stash_file = /etc/krb5kdc/stash\\n }\\n' > /etc/krb5kdc/kdc.conf\n"
            + "printf '" + master + "\\n" + master + "\\n' | kdb5_util create -s >/dev/null 2>&1\n"
            + "kadmin.local -q 'addprinc -pw alice-secret alice' >/dev/null 2>&1\n"
            + "kadmin.local -q 'addprinc -randkey " + NFS + "' >/dev/null 2>&1\n"
            + "kdb5_util dump /tmp/source.dump"));
        return host("docker exec " + container + " cat /tmp/source.dump") + "\n";
    }

    /** @return the key lines of the host principal, as kadmin.local reads them in the app as the daemons' user */
    private static String keyVersions(String handle) {
        return host("docker exec " + handle + " " + PROGRAM + " as kadmin.local -q 'getprinc " + NFS + "'").lines()
            .filter(line -> line.contains("vno ")).collect(Collectors.joining("\n"));
    }

    /** @return the principals kadmin.local lists in the app as the daemons' user, empty while it cannot */
    private static String principalsInApp(String handle) {
        try {
            return remote.hostCommand("docker exec " + handle + " " + PROGRAM + " as kadmin.local -q listprincs");
        } catch (IOException notYet) {
            return "";
        }
    }

    /** @return what a client on Docker's default bridge printed running {@code command} against the app's realm */
    private static String kinitFrom(String address, String command) {
        return clientRun(address, "", command);
    }

    /** @return what a client on Docker's default bridge printed running {@code command} with {@code input} */
    private static String clientRun(String address, String input, String command) {
        try {
            return remote.hostCommandGiving(input, 120, "docker run --rm -i --name " + CLIENT + " --memory 64m"
                + " --entrypoint bash " + IMAGE + " -c " + HostShell.quote(krb5Conf(address) + command + " 2>&1"))
                .text();
        } catch (IOException failed) {
            return failed.getMessage();
        }
    }

    /** @return the shell line writing a krb5.conf whose realm's KDC is {@code kdc}, TCP only */
    private static String krb5Conf(String kdc) {
        return "printf '[libdefaults]\\n default_realm = " + REALM + "\\n udp_preference_limit = 1\\n"
            + " kdc_timeout = 3000\\n max_retries = 1\\n[realms]\\n " + REALM + " = {\\n  kdc = " + kdc
            + "\\n  admin_server = " + kdc + "\\n }\\n' > /etc/krb5.conf\n";
    }

    /** Lets {@code block} reach every published port too, as the panel's save does: in place, its sources alone moved. */
    private static void reachAlso(String block) {
        Row row = row();
        Map<String, Object> before = InstanceModel.settingsOf(row);
        Map<String, Object> after = new LinkedHashMap<>(before);
        Map<String, Object> ports = new LinkedHashMap<>();
        RawValues.map(before.get("published_ports")).forEach((name, spec) -> ports.put(name, spec + "," + block));
        after.put("published_ports", ports);
        assertThat(InstanceResize.applyOf(before, after, InstanceModel.STATUS_RUNNING,
                InstanceKinds.getHandler("hohenheim:docker_container")))
            .as("only who may reach it moved").isEqualTo(InstanceResize.Apply.REACH);
        row.set(InstanceModel.SETTINGS, after);
        Models.get(InstanceModel.class).save(row);
        new InstanceService().applyReach(appId);
    }

    /**
     * @return the fresh server's row once its VM answers: its shell is incus exec into the VM as root, its helper the
     *         installer's text of this tree, written as the installer writes it
     */
    private static Row freshServer() {
        Poll.until("the fresh server answers", Duration.ofSeconds(120), Duration.ofSeconds(2), () -> {
            try {
                return remote.hostCommandGiving("", 20, "incus", "exec", FRESH, "--", "true").ok();
            } catch (IOException notYet) {
                return false;
            }
        });
        HostShell.Result written;
        try {
            written = remote.hostCommandGiving(HostFixtures.helperFor("/srv/krb2"), 60, "incus", "exec", FRESH, "--",
                "sh", "-c", HostShell.quote("install -d -m 0755 /usr/local/libexec/hohenheim && cat > "
                    + PrivilegedHelper.PATH + " && chmod 0755 " + PrivilegedHelper.PATH));
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
        assertThat(written.ok()).as("the fresh server's helper written: " + written.text()).isTrue();
        freshId = HostFixtures.admittedDockerHost(FRESH_SERVER, 768);
        shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        HostShell vm = new HostShell() {
            @Override
            public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                return this.runGiving(script, "", timeoutSeconds);
            }

            @Override
            public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
                try {
                    return remote.hostCommandGiving(input, timeoutSeconds, "incus", "exec", FRESH, "--", "sh", "-c",
                        HostShell.quote(script));
                } catch (IOException failed) {
                    return new Result(1, String.valueOf(failed.getMessage()));
                }
            }
        };
        HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), freshId) ? vm
            : real.of(server));
        return Models.get(HostModel.class).findById(freshId);
    }

    /** @return what a command printed as root on the fresh server, its errors beside it */
    private static String onFresh(String command) {
        try {
            return remote.hostCommandGiving("", 120, "incus", "exec", FRESH, "--", "bash", "-c",
                HostShell.quote(command)).text().trim();
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** @return the block of Daystrom's Incus bridge, which the fresh server's address is in */
    private static String incusBlock() {
        String[] address = host("incus network get incusbr0 ipv4.address").split("/");
        int prefix = Integer.parseInt(address[1]);
        long bits = 0;
        for (String octet : address[0].split("\\.")) {
            bits = (bits << 8) | Integer.parseInt(octet);
        }
        long mask = prefix == 0 ? 0 : (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
        long network = bits & mask;
        return (network >> 24) + "." + ((network >> 16) & 255) + "." + ((network >> 8) & 255) + "." + (network & 255)
            + "/" + prefix;
    }

    private static Row row() {
        return Models.get(InstanceModel.class).findById(appId);
    }

    private static String host(String command) {
        try {
            return remote.hostCommand(command);
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
    }
}
