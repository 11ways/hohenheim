package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.NfsOpeningModel;
import be.elevenways.hohenheim.model.ProjectInvitationModel;
import be.elevenways.hohenheim.model.ArtifactOperationModel;
import be.elevenways.hohenheim.model.ArtifactSourceModel;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.BackupConnectLinkModel;
import be.elevenways.hohenheim.model.BackupPlaceCopyModel;
import be.elevenways.hohenheim.model.BackupPlaceKeyModel;
import be.elevenways.hohenheim.model.BackupPlaceModel;
import be.elevenways.hohenheim.model.KeptServerNameModel;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.CertificateHandOverModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.ControllerIdentityModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.DevHandleModel;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.FolderMoveModel;
import be.elevenways.hohenheim.model.FolderSplitModel;
import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.HostAlertLatchModel;
import be.elevenways.hohenheim.model.InstallMediaFetchModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceLogModel;
import be.elevenways.hohenheim.model.LinkedServerCodeModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.PortAllocationModel;
import be.elevenways.hohenheim.model.PreviewDeploymentModel;
import be.elevenways.hohenheim.model.ReconcileFindingModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.ReleasedRouteClaimModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.model.SiteSessionModel;
import be.elevenways.hohenheim.model.SpamserviceInstallationModel;
import be.elevenways.hohenheim.model.StackDeploymentModel;
import be.elevenways.hohenheim.model.SystemUserModel;
import be.elevenways.hohenheim.model.WebhookDeliveryModel;
import be.elevenways.hohenheim.model.GuestNameServerModel;
import be.elevenways.hohenheim.model.KnownAddressModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.model.NetworkNameModel;
import be.elevenways.hohenheim.model.SandboxAccessModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.SharedGroupReleaseModel;
import be.elevenways.hohenheim.model.ServerSystemModel;
import be.elevenways.hohenheim.model.SpeedRunModel;
import be.elevenways.hohenheim.model.SpeedWeeklyModel;
import be.elevenways.hohenheim.model.SshCheckModel;
import be.elevenways.hohenheim.model.SshProgramModel;
import be.elevenways.hohenheim.model.SshRecorderModel;
import be.elevenways.hohenheim.model.SshSignInModel;
import be.elevenways.hohenheim.model.SshTrapLineModel;
import be.elevenways.hohenheim.model.SshTrapModel;
import be.elevenways.hohenheim.model.SshTrapTryModel;
import be.elevenways.hohenheim.model.SshTrapVisitModel;
import be.elevenways.hohenheim.model.SystemUpdateRunModel;
import be.elevenways.hohenheim.server.cluster.ClusterHandlers;
import be.elevenways.hohenheim.server.cms.AppStates;
import be.elevenways.hohenheim.server.cms.CertificateStates;
import be.elevenways.hohenheim.server.cms.DatabaseEngineStates;
import be.elevenways.hohenheim.server.cms.DatabaseStates;
import be.elevenways.hohenheim.server.cms.GitConnectionHolds;
import be.elevenways.hohenheim.server.cms.SiteStates;
import be.elevenways.hohenheim.server.host.system.SystemStates;
import be.elevenways.hohenheim.server.speed.SpeedStates;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.StoredDocumentValues;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.FieldRedaction;
import be.elevenways.zenit.common.orm.field.RowDeparture;
import be.elevenways.zenit.common.orm.field.SchemaField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import be.elevenways.zenit.common.orm.migration.Migration;
import be.elevenways.zenit.server.orm.migration.MigrationChecksum;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import be.elevenways.zenit.server.peer.SharedStates;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which kinds a linked master keeps a record of: every model of {@code be.elevenways.hohenheim.model} is either
 * declared shared on its schema or named here as not shared, with its reason; a model in neither fails, so a new
 * model is decided on before it lands, and fails closed (unshared) until then. Every state kind this module tells its
 * master is decided the same way: it describes the record whose values it holds, or it is named here as computed.
 *
 * AIDEV-NOTE: the rule (docs/cluster.md): a kind is shared when a person or an assistant declares it, never when the
 * system produces it or when it belongs to the install itself. A shared model's title is kept in clear on the master,
 * so a shared model may override its title only when that title is reviewed here as reading no secret field. A
 * shared model's secrets never leave its owner: every one its fields declare is probed against the document sent, and
 * so is every one of the record a state kind describes against the state document told.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SharedKindsDriftTest {

    private static final Path MODELS = Path.of("src/common/java/be/elevenways/hohenheim/model");

    /** Every model a linked master keeps no record of, and why. */
    private static final Map<Class<? extends Model>, String> NOT_SHARED = Map.ofEntries(
        entry(ArtifactOperationModel.class, "produced: a build's artifact steps"),
        entry(ArtifactSourceModel.class, "produced: where a build's artifact came from"),
        entry(BackupConnectionModel.class, "produced: each connection of a computer that backs up here, as this server saw"
            + " it"),
        entry(BackupConnectLinkModel.class, "produced: the lines made to connect a computer to a place here, each good for an hour"),
        entry(BackupPlaceCopyModel.class, "produced: the copies this server took of its places for backups"),
        entry(BackupPlaceKeyModel.class, "produced: the keys the places for backups here ever had, by their fingerprint"),
        entry(BackupPlaceModel.class, "produced: what this server measured of the place a computer backs up into"),
        entry(KeptServerNameModel.class, "the install itself: names of removed servers it withholds, which crossing to"
            + " another server would tell"),
        entry(BanModel.class, "produced: the automatic blocking of addresses"),
        entry(KnownAddressModel.class, "the install itself: the addresses people signed in to it from lately"),
        entry(BuildOperationModel.class, "produced: the build history"),
        entry(CertificateModel.class, "produced: issued by ACME for this server's own names"),
        entry(CertificateHandOverModel.class, "the install itself: a certificate only this server holds, handed to an"
            + " app of it"),
        entry(InstallMediaFetchModel.class, "produced: a download of install media"),
        entry(FolderMoveModel.class, "produced: the journal of a folder's move between storage areas in flight"),
        entry(FolderSplitModel.class, "produced: the state of a folder of an app becoming a volume of its own"),
        entry(DiskPoolJournalModel.class, "produced: the journal of a disk pool's operation in flight"),
        entry(InstanceLogModel.class, "produced: an app's log lines"),
        entry(PortAllocationModel.class, "produced: ports this server handed out"),
        entry(PreviewDeploymentModel.class, "produced: previews a push deploys"),
        entry(ReconcileFindingModel.class, "produced: what the reconciler found"),
        entry(ReleaseOperationModel.class, "produced: the release history"),
        entry(ReleasedRouteClaimModel.class, "produced: addresses released by this server's proxy"),
        entry(SiteOutageModel.class, "produced: the outage watch's own state"),
        entry(HostAlertLatchModel.class, "produced: the last judged state each server alert compares with"),
        entry(SiteSessionModel.class, "produced: visitors' sessions"),
        entry(StackDeploymentModel.class, "produced: a stack's deploy history"),
        entry(WebhookDeliveryModel.class, "produced: deliveries of notifications"),
        entry(ControllerIdentityModel.class, "the install itself: this database's own identity"),
        entry(SpamserviceInstallationModel.class, "the install itself: its own Spamservice installation"),
        entry(SystemUserModel.class, "the install itself: the users of its own hosts"),
        entry(LinkedServerModel.class, "the install itself: the servers it is linked to"),
        entry(LinkedServerCodeModel.class, "the install itself: the join codes it issued"),
        entry(DevHandleModel.class, "the install itself: a person's label under this server's own dev base domain,"
            + " which only this server's tunnel, certificate and DNS serve"),
        entry(ProjectInvitationModel.class, "the install itself: a person's open answer to this server's project,"
            + " whose grants are this server's own"),
        entry(SandboxModel.class, "produced: an app's short-lived task sandbox, living exactly as long as its"
            + " container"),
        entry(SandboxAccessModel.class, "produced: the record an app's sandbox key belongs to, made and removed by"
            + " SandboxKeys alone"),
        entry(SharedGroupReleaseModel.class, "produced: a group number a removed shared folder held, until its"
            + " server's ledger gives it back"),
        entry(GuestNameServerModel.class, "produced: where an app's guest asked for names before Set it to wrote"
            + " Hohenheim's server into it, kept to say and undo it"),
        entry(LocalNetworkModel.class, "the install itself: a server's own local network, one row while the server"
            + " has a LAN parent, its range read from that server"),
        entry(SpeedRunModel.class, "produced: a measurement of a machine's speed and its result, kept by the server"
            + " that measured it and asked through its master"),
        entry(ServerSystemModel.class, "produced: what a server's machine last said of its updates, asked through the"
            + " carried read server_system; its summary travels on the server's own record"),
        entry(SystemUpdateRunModel.class, "produced: an install of a server's own updates, kept where it runs and asked"
            + " through the same read"),
        entry(SshSignInModel.class, "produced: a sign-in over SSH, handed to another server by the link's own call recorded"),
        entry(SshProgramModel.class, "produced: a program started after such a sign-in, handed over with it"),
        entry(SshCheckModel.class, "produced: what a model here made of such programs, kept where it was asked"),
        entry(SshTrapModel.class, "the install itself: how this server's own SSH trap stands"),
        entry(SshTrapVisitModel.class, "produced: who got into that trap, read from its spool"),
        entry(SshTrapLineModel.class, "produced: what such a visitor did there"),
        entry(SshTrapTryModel.class, "produced: the names tried at that trap"),
        entry(SshRecorderModel.class, "produced: how far each server's recording of its sign-ins has come"),
        entry(SpeedWeeklyModel.class, "the install itself: the weekly hour a server measures its own machine at,"
            + " kept where the measuring runs"),
        // AIDEV-NOTE: the next three are declared by people, so the rule would share them; they are not shared
        // until someone declares them (docs/cluster.md), which needs its own decision and a migration's birth.
        entry(NetworkNameModel.class, "not declared yet: a name added by hand to a network"),
        entry(SharedFolderModel.class, "not declared yet: a folder of a server its apps share"),
        entry(SharedFolderUseModel.class, "not declared yet: one app's use of a shared folder"),
        entry(NfsOpeningModel.class, "not declared yet: the computers a shared folder is opened to by NFS"));

    /** The shared models whose own title override was read and reads no secret field. */
    private static final Map<Class<? extends Model>, String> REVIEWED_TITLES = Map.of(
        EnvironmentModel.class, "its own name, and with a reader its project's title: neither is secret",
        DatabaseModel.class, "its stored name without its project's prefix, a digest of the project's group: neither"
            + " is secret",
        InstanceDatabaseModel.class, "its env prefix, and with a reader its database's and its app's titles: none is"
            + " secret");

    /** Every state kind of this module whose documents hold computed facts alone, no stored value, and why. */
    private static final Map<Identifier, String> COMPUTED_STATES = Map.of(
        AppStates.KIND, "the Apps list's facts: titles (the app's, its host's, its addresses') and computed lines",
        SiteStates.SITE_KIND, "a site's TLS line and verdict, from the working certificates and the proxy",
        SiteStates.ADDRESS_KIND, "an address's points-here and HTTPS lines, from the lookup's cached answer",
        GitConnectionHolds.KIND, "the codes of the Git connections a server holds copies of and their versions");

    /** The record each state kind of this module built from a record's values describes. */
    private static final Map<Identifier, Schema> DESCRIBED_STATES = Map.of(
        DatabaseEngineStates.KIND, DatabaseEngineModel.SCHEMA,
        DatabaseStates.KIND, DatabaseModel.SCHEMA,
        CertificateStates.KIND, CertificateModel.SCHEMA,
        SpeedStates.KIND, SpeedRunModel.SCHEMA,
        SystemStates.KIND, SystemUpdateRunModel.SCHEMA);

    @Test
    void everyModelIsSharedOrNamedAsNotSharedWithItsReason() throws Exception {
        List<String> shared = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        List<String> secrets = new ArrayList<>();
        TreeSet<String> found = new TreeSet<>();
        StringBuilder births = new StringBuilder();
        for (Supplier<Migration> supplier : MigrationRunner.discoverMigrations("default")) {
            Migration migration = supplier.get();
            if (migration.getClass().getName().startsWith("be.elevenways.hohenheim.")) {
                births.append(MigrationChecksum.canonicalText(migration)).append('\n');
            }
        }
        for (Class<? extends Model> type : modelClasses()) {
            found.add(type.getSimpleName());
            Schema schema = (Schema) type.getField("SCHEMA").get(null);
            Identifier modelId = (Identifier) type.getField("MODEL_ID").get(null);
            SharedWithPeersBehaviour declared = schema.getBehaviour(SharedWithPeersBehaviour.class);
            boolean named = NOT_SHARED.containsKey(type);

            // 1. Each model is decided once: shared on its schema, or named as not shared.
            if (declared == null && !named) {
                problems.add(type.getSimpleName() + " is neither shared nor named as not shared");
            }
            if (declared != null && named) {
                problems.add(type.getSimpleName() + " is shared and named as not shared");
            }
            if (declared == null) {
                continue;
            }
            shared.add(type.getSimpleName());

            // 2. A declaration names its own model.
            if (!declared.modelId().equals(modelId)) {
                problems.add(type.getSimpleName() + " declares " + declared.modelId() + ", not its own id " + modelId);
            }

            // 3. Its title is kept in clear: no secret display field, and an override only when it was reviewed.
            for (Field<?, ?> field : schema.getDisplayFields()) {
                if (field.isSecret() || field.isEncrypted()) {
                    problems.add(type.getSimpleName() + " is titled by the secret field " + field.getName());
                }
            }
            if (overridesTitle(type) && !REVIEWED_TITLES.containsKey(type)) {
                problems.add(type.getSimpleName() + " overrides its title, which the master keeps in clear: read it"
                    + " and review it here");
            }

            // 4. The stored generation it carries is born by a migration of this module.
            if (births.indexOf("data:birth " + modelId + " generation@1") < 0) {
                problems.add(type.getSimpleName() + " is shared, but no migration births " + modelId
                    + "'s generation: add StoredGenerations.birthStep to the open migration");
            }

            // 6. No secret of it travels: each field its own facts call secret (a secret, encrypted or opaque value,
            //    a list of secret items) and each secret sub-field of a JSON field's schemas is left out of the
            //    document a linked master is sent, by StoredDocumentValues.withoutSecrets alone, never by a list.
            for (Field<?, ?> field : schema.getFields().values()) {
                secretProbes(field).forEach((secret, probe) -> {
                    String sent = String.valueOf(StoredDocumentValues.withoutSecrets(schema, probe,
                        RowDeparture.KEPT_RECORD));
                    if (sent.contains(PROBE)) {
                        problems.add(type.getSimpleName() + "'s secret " + secret + " would travel: " + sent);
                    }
                    secrets.add(modelId + "." + secret);
                });
            }
        }

        // 5. Nothing named here is gone or unknown.
        for (Class<? extends Model> type : NOT_SHARED.keySet()) {
            if (!found.contains(type.getSimpleName())) {
                problems.add(type.getSimpleName() + " is named as not shared but is no model of the package");
            }
        }
        assertThat(secrets).as("the probe reaches the shared kinds' secrets").contains(
            "hohenheim:database_engine.root_password", "hohenheim:database.db_password",
            "hohenheim:instance_variable.secret_value", "hohenheim:git_provider.access_token",
            "hohenheim:vpn_connection.access_token");
        assertThat(problems).as("the split of shared and not shared kinds").isEmpty();
        assertThat(shared).as("the shared kinds").hasSize(54);
    }

    @Test
    void everyStateKindDescribesItsRecordOrIsNamedAsComputed() {
        ClusterHandlers.offerStates();
        List<String> problems = new ArrayList<>();
        List<String> secrets = new ArrayList<>();
        List<Identifier> own = new ArrayList<>();
        for (Identifier kind : SharedStates.kinds()) {
            if (kind.getNamespace().equals(HohenheimIds.PRODUCT.namespace())) {
                own.add(kind);
            }
        }
        for (Identifier kind : own) {
            Schema describes = SharedStates.describes(kind);

            // 1. Each state kind is decided once: it describes the record it was declared with, or it is named as
            //    computed, never both and never neither.
            if (describes == null && !COMPUTED_STATES.containsKey(kind)) {
                problems.add(kind + " describes no record and is not named as computed");
            }
            if (describes != null && COMPUTED_STATES.containsKey(kind)) {
                problems.add(kind + " describes a record and is named as computed");
            }
            if (describes != null && describes != DESCRIBED_STATES.get(kind)) {
                problems.add(kind + " describes another record than the one named here");
            }
            if (describes == null) {
                continue;
            }

            // 2. No secret of the record it describes is told: each one its fields declare, whole or nested, is left
            //    out by the one rule core tells every such document by, whatever its producer picked; a fact of the
            //    kind's own beside it is told.
            for (Field<?, ?> field : describes.getFields().values()) {
                secretProbes(field).forEach((secret, probe) -> {
                    Map<String, Object> told = new LinkedHashMap<>(probe);
                    told.put("health", TOLD_FACT);
                    String sent = String.valueOf(StoredDocumentValues.withoutSecrets(describes, told,
                        RowDeparture.TOLD_STATE));
                    if (sent.contains(PROBE) || !sent.contains(TOLD_FACT)) {
                        problems.add(kind + " would tell its record's secret " + secret + ": " + sent);
                    }
                    secrets.add(kind + "." + secret);
                });
            }
        }

        // 3. Nothing named here is gone.
        for (Identifier kind : COMPUTED_STATES.keySet()) {
            if (!own.contains(kind)) {
                problems.add(kind + " is named as computed but is no state kind this module tells");
            }
        }
        assertThat(secrets).as("the probe reaches the described records' secrets").contains(
            DatabaseEngineStates.KIND + ".root_password", DatabaseStates.KIND + ".db_password",
            CertificateStates.KIND + ".private_key_pem");
        assertThat(problems).as("the split of described and computed state kinds").isEmpty();
        assertThat(own).as("the state kinds").hasSize(COMPUTED_STATES.size() + DESCRIBED_STATES.size());
    }

    /** What a probe document carries in place of a secret value. */
    private static final String PROBE = "travel-probe";

    /** What a probe document carries as a state kind's own fact. */
    private static final String TOLD_FACT = "told-fact";

    /**
     * @return per secret the field holds (itself, or a secret sub-field of one of its schemas), a document holding
     *         {@link #PROBE} there in each shape a value of it may take
     */
    private static @NonNull Map<String, Map<String, Object>> secretProbes(@NonNull Field<?, ?> field) {
        Map<String, Map<String, Object>> probes = new LinkedHashMap<>();
        String name = field.getName();
        if (FieldRedaction.redactsWholeValue(field)) {
            probes.put(name, Map.of(name, field.isLocalized() ? Map.of("en", PROBE) : PROBE));
        } else if (field instanceof SchemaField json) {
            for (Schema candidate : json.possibleSchemas()) {
                for (Field<?, ?> sub : candidate.getFields().values()) {
                    if (FieldRedaction.redactsWholeValue(sub)) {
                        probes.put(name + "." + sub.getName(), Map.of(name, Map.of(sub.getName(), PROBE)));
                        probes.put(name + "[]." + sub.getName(),
                            Map.of(name, List.of(Map.of(sub.getName(), PROBE))));
                    }
                }
            }
        }
        return probes;
    }

    /** @return every concrete model class of the model package, from its sources */
    @SuppressWarnings("unchecked")
    private static List<Class<? extends Model>> modelClasses() throws IOException, ClassNotFoundException {
        List<Class<? extends Model>> types = new ArrayList<>();
        try (Stream<Path> files = Files.list(MODELS)) {
            for (Path file : files.sorted().toList()) {
                String name = file.getFileName().toString();
                if (!name.endsWith(".java")) {
                    continue;
                }
                Class<?> type = Class.forName("be.elevenways.hohenheim.model." + name.substring(0, name.length() - 5));
                if (Model.class.isAssignableFrom(type) && !Modifier.isAbstract(type.getModifiers())) {
                    types.add((Class<? extends Model>) type);
                }
            }
        }
        return types;
    }

    /** @return whether the model declares its own title */
    private static boolean overridesTitle(Class<?> type) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals("resolveDisplayTitle") || method.getName().equals("resolveDisplayTitles")) {
                return true;
            }
        }
        return false;
    }
}
