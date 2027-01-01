package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionSubject;
import be.elevenways.hohenheim.CertCoverage;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.auth.types.BasicAuthProviderType;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.dns.DynamicDnsService;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.network.OwnNetworkMachine;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.server.network.OwnNetworks;
import be.elevenways.hohenheim.server.runtime.GuestCardOutcome;
import be.elevenways.hohenheim.server.runtime.NetworkCard;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.hohenheim.test.DnsFixtures;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimTestBase;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.database.DumpTargetFixture;
import be.elevenways.hohenheim.test.database.EngineHandles;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.test.PanelEntryViews;
import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.CellMapper;
import be.elevenways.zenit.cms.common.resource.LineageScope;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.network.NetworkPageView;
import be.elevenways.zenit.server.storage.LocalFolderStorageKind;
import java.nio.file.Path;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.cms.common.resource.ResourceHealth;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.cms.server.render.action.RowOffer;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.conduit.ConduitAttributes;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.routing.UrlTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.setting.SettingReference;
import be.elevenways.zenit.server.operation.OperationPipeline.Offer;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.operation.SubjectReadPath;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.EndpointConduit;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every reading row-action rule of the admin lists asks its read ONCE per render, whatever the number of rows and of
 * groups: the delete availabilities of DeleteImpact, Back up now and Move to shared, Get a certificate, Revoke the
 * dyndns token, Roll back a stack, Detach install media and Stop forcing HTTPS; the presentation conditions of a
 * list's row actions (the domains list's certificate coverage, Open site); and the page-batched cells (the database
 * and engine state, the HTTPS of the Domains and Apps lists, the devices behind the Apps list's "changes not live yet",
 * the auth providers' "used by"). Each step also asserts
 * what SHOWS, with at least one row of each answer: the offers, the refusal's key and arguments, the cells, the items.
 *
 * AIDEV-NOTE: each step offers one operation over the very batch a list render builds
 * ({@code SubjectReadPath.records(source).batch}, which {@code PanelActionOffers.rowsForRender} builds per lane) and
 * counts the prepared statements naming each table the rule reads. The subject read itself names the subject's own
 * table, which no measured rule reads, so the counts below are the rule's alone: exact, and the same for one row as
 * for a page. Only the measuring thread's statements count: a zone write asks the DNS mirror a round on its own
 * thread (DnsPeerMirrors), whose read of the zones landed in the peers' measure (found 2026-12-06, red on origin).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class GroupedReadsQueryCountJourneyTest extends HohenheimTestBase {

    private static final String PREFIX = "grp2h-";

    @Test
    void theDatabaseAndEngineRulesReadOncePerPage() {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            // 1. One shared engine holding one database: its delete is dead, one read of the databases.
            Row engine = engine(cleanup, "e0");
            database(cleanup, "s0", engine);
            Measured one = measure(DatabaseParts.DELETE_ENGINE, Models.get(DatabaseEngineModel.class),
                DatabaseEngineModel.ID, List.of(engine), "managed_databases");
            assertThat(one.statements()).as("step 1: one engine, one read").isEqualTo(
                Map.of("managed_databases", 1));
            assertThat(one.offers()).as("step 1: a holding engine's delete is dead")
                .allMatch(Offer.Unavailable.class::isInstance);

            // 2. Four engines, three holding one to three databases (three groups), one empty: still one read.
            List<Row> engines = new ArrayList<>(List.of(engine));
            for (int i = 1; i <= 3; i++) {
                Row holding = engine(cleanup, "e" + i);
                for (int j = 0; j < i; j++) {
                    database(cleanup, "s" + i + "-" + j, holding);
                }
                engines.add(holding);
            }
            Row empty = engine(cleanup, "e-empty");
            engines.add(empty);
            Measured page = measure(DatabaseParts.DELETE_ENGINE, Models.get(DatabaseEngineModel.class),
                DatabaseEngineModel.ID, engines, "managed_databases");
            assertThat(page.statements()).as("step 2: five engines, four groups: the same one read")
                .isEqualTo(one.statements());
            assertThat(page.offers().subList(0, 4)).as("step 2: every holding engine is dead")
                .allMatch(Offer.Unavailable.class::isInstance);
            assertThat(page.offers().get(4)).as("step 2: the empty engine's delete is live")
                .isInstanceOf(Offer.Available.class);

            // 3. One dedicated database whose engine runs, used by one app: delete dead, back up and move live.
            Row shop = dedicated(cleanup, "d0");
            app(cleanup, "app0", shop);
            assertDatabaseReads("step 3", List.of(shop), List.of(true));

            // 4. Six dedicated databases, three used by apps: the same reads.
            List<Row> databases = new ArrayList<>(List.of(shop));
            List<Boolean> used = new ArrayList<>(List.of(true));
            for (int i = 1; i < 6; i++) {
                Row database = dedicated(cleanup, "d" + i);
                if (i % 2 == 0) {
                    app(cleanup, "app" + i, database);
                }
                databases.add(database);
                used.add(i % 2 == 0);
            }
            assertDatabaseReads("step 4", databases, used);
            assertThat(DeleteImpact.databaseInUse(databases.get(1))).as("step 4: an unused database is deletable")
                .isNull();

            // 5. A mixed Move to shared page: two free dedicated databases, one whose logical name a record on its
            //    host's shared engine already holds, and that shared record itself. The host's engine is the first
            //    mysql engine on the local host, the one moveRefusals finds.
            Row hostEngine = Objects.requireNonNull(Models.get(DatabaseEngineModel.class).find().noCache()
                .where(DatabaseEngineModel.HOST_ID.eq(HostModel.localHostId()))
                .where(DatabaseEngineModel.ENGINE.eq("mysql"))
                .orderBy(DatabaseEngineModel.ID, SortOrder.ASC).first(), "the host's shared engine");
            Row taken = dedicated(cleanup, "mvtaken");
            Row holder = database(cleanup, "mv-taken", hostEngine);
            assertThat((String) holder.get(DatabaseModel.DB_NAME)).as("step 5: the holder has the same logical name")
                .isEqualTo(taken.get(DatabaseModel.DB_NAME));
            List<Row> mixed = List.of(databases.get(1), taken, holder, databases.get(3));
            Measured moves = measure(DatabaseParts.MOVE_TO_SHARED, Models.get(DatabaseModel.class), DatabaseModel.ID,
                mixed, "managed_databases");
            assertThat(moves.offers()).as("step 5: Move to shared shows on the free databases only")
                .extracting(offer -> offer instanceof Offer.Available)
                .containsExactly(true, false, false, true);
            assertThat(moves.offers().get(1)).as("step 5: the taken name hides the move")
                .isInstanceOf(Offer.Hidden.class);
            List<Microcopy> refusals = DatabaseService.moveRefusals(mixed);
            assertThat(refusals.get(0)).as("step 5: a free database moves").isNull();
            assertThat(refusals.get(3)).as("step 5: so does the other").isNull();
            Microcopy nameTaken = Objects.requireNonNull(refusals.get(1), "step 5: the taken name is refused");
            assertThat(nameTaken.key()).as("step 5: the refusal names the taken logical name")
                .isEqualTo(HohenheimMicrocopy.VIOLATIONS.of("database_logical_name_taken").key());
            assertThat(argsOf(nameTaken, "database", "engine", "record")).as("step 5: its arguments")
                .containsExactly(String.valueOf((Object) taken.get(DatabaseModel.DB_NAME)),
                    String.valueOf((Object) hostEngine.get(DatabaseEngineModel.NAME)), PREFIX + "mv-taken");
            Microcopy shared = Objects.requireNonNull(refusals.get(2), "step 5: the shared record is refused");
            assertThat(shared.key()).as("step 5: a shared record is already shared")
                .isEqualTo(HohenheimMicrocopy.VIOLATIONS.of("database_already_shared").key());
            assertThat(argsOf(shared, "name")).as("step 5: naming itself").containsExactly(PREFIX + "mv-taken");
        } finally {
            runAll(cleanup);
        }
    }

    @Test
    void theEnvironmentImageAndPeerDeletesReadOncePerPage() {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            Row project = row(cleanup, Models.get(ProjectModel.class), Map.of(ProjectModel.NAME.getName(),
                PREFIX + "project"));

            // 1. One environment holding one variable: dead, one read per holding table.
            List<Row> environments = new ArrayList<>();
            environments.add(environment(cleanup, project, "env0", 1));
            Map<String, Integer> environmentReads = Map.of("instances", 1, "instance_variables", 1);
            Measured one = measure(EnvironmentParts.DELETE, Models.get(EnvironmentModel.class), EnvironmentModel.ID,
                environments, "instances", "instance_variables");
            assertThat(one.statements()).as("step 1: one environment").isEqualTo(environmentReads);
            assertThat(one.offers()).as("step 1: a held environment's delete is dead")
                .allMatch(Offer.Unavailable.class::isInstance);

            // 2. Five environments holding zero to four variables: the same reads.
            for (int i = 1; i < 5; i++) {
                environments.add(environment(cleanup, project, "env" + i, i - 1));
            }
            Measured page = measure(EnvironmentParts.DELETE, Models.get(EnvironmentModel.class), EnvironmentModel.ID,
                environments, "instances", "instance_variables");
            assertThat(page.statements()).as("step 2: five environments").isEqualTo(environmentReads);
            assertThat(page.offers().get(1)).as("step 2: the empty environment's delete is live")
                .isInstanceOf(Offer.Available.class);

            // 3. Runtime images, one then five: one grouped count per counted table.
            List<Row> images = new ArrayList<>();
            images.add(image(cleanup, "img0"));
            Map<String, Integer> imageReads = Map.of("instances", 1, "instance_templates", 1);
            assertThat(measure(RuntimeImageParts.DELETE, Models.get(RuntimeImageModel.class), RuntimeImageModel.ID,
                images, "instances", "instance_templates").statements()).as("step 3: one image")
                .isEqualTo(imageReads);
            for (int i = 1; i < 5; i++) {
                images.add(image(cleanup, "img" + i));
            }
            Measured imagePage = measure(RuntimeImageParts.DELETE, Models.get(RuntimeImageModel.class),
                RuntimeImageModel.ID, images, "instances", "instance_templates");
            assertThat(imagePage.statements()).as("step 3: five images").isEqualTo(imageReads);
            assertThat(imagePage.offers()).as("step 3: unused images are deletable")
                .allMatch(Offer.Available.class::isInstance);

            // 4. DNS peers, one then four, the first a secondary zone replicates from: one read of the zones; the
            //    replicated peer's delete is dead naming that zone, the others' live.
            List<Row> peers = new ArrayList<>();
            peers.add(peer(cleanup, "peer0"));
            String replica = PREFIX + "replica.test";
            int replicaId = DnsFixtures.createZone(replica, DnsZoneModel.ROLE_SECONDARY,
                peers.get(0).get(DnsPeerModel.ID));
            cleanup.add(() -> HardDeletes.byId(Models.get(DnsZoneModel.class), replicaId));
            Measured onePeer = measure(DnsOperations.DELETE_PEER, Models.get(DnsPeerModel.class), DnsPeerModel.ID,
                peers, "dns_zones");
            assertThat(onePeer.statements()).as("step 4: one peer").isEqualTo(Map.of("dns_zones", 1));
            assertThat(onePeer.offers()).as("step 4: a replicated peer's delete is dead")
                .allMatch(Offer.Unavailable.class::isInstance);
            for (int i = 1; i < 4; i++) {
                peers.add(peer(cleanup, "peer" + i));
            }
            Measured fourPeers = measure(DnsOperations.DELETE_PEER, Models.get(DnsPeerModel.class), DnsPeerModel.ID,
                peers, "dns_zones");
            assertThat(fourPeers.statements()).as("step 4: four peers").isEqualTo(Map.of("dns_zones", 1));
            assertThat(fourPeers.offers()).as("step 4: only the replicated peer's delete is dead")
                .extracting(offer -> offer instanceof Offer.Available)
                .containsExactly(false, true, true, true);
            Microcopy inUse = ((Offer.Unavailable) fourPeers.offers().get(0)).reason();
            assertThat(inUse.key()).as("step 4: in the peer's own words")
                .isEqualTo(HohenheimMicrocopy.DNS_PEER.of("delete_in_use").key());
            assertThat(argsOf(inUse, "zones").get(0)).as("step 4: naming the zone").contains(replica);
        } finally {
            runAll(cleanup);
        }
    }

    @Test
    void theHostAndAuthProviderDeletesReadOncePerPage() {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            Map<String, Integer> serverReads = Map.of("stacks", 1, "managed_databases", 2, "database_engines", 1,
                "instances", 3, "port_allocations", 1);
            String[] serverTables = serverReads.keySet().toArray(String[]::new);

            // 1. One remote host carrying one stack: dead, one grouped count per referencing table, the migration
            //    read and the one read each of the apps and databases the trash keeps there (HostModel.keptAmong).
            List<Row> servers = new ArrayList<>();
            servers.add(server(cleanup, "host0", 1));
            Measured one = measure(HostParts.DELETE, Models.get(HostModel.class), HostModel.ID, servers,
                serverTables);
            assertThat(one.statements()).as("step 1: one host").isEqualTo(serverReads);
            assertThat(one.offers()).as("step 1: a host a stack names is dead")
                .allMatch(Offer.Unavailable.class::isInstance);

            // 2. Four hosts carrying zero to three stacks: the same reads.
            for (int i = 1; i < 4; i++) {
                servers.add(server(cleanup, "host" + i, i - 1));
            }
            Measured page = measure(HostParts.DELETE, Models.get(HostModel.class), HostModel.ID, servers,
                serverTables);
            assertThat(page.statements()).as("step 2: four hosts").isEqualTo(serverReads);
            assertThat(page.offers().get(1)).as("step 2: an empty host is deletable")
                .isInstanceOf(Offer.Available.class);

            // 3. Auth providers, one gating one site, then four gating zero to three: one read of the sites, one of
            //    the provider rules.
            Map<String, Integer> providerReads = Map.of("sites", 1, "access_rules", 1);
            List<Row> providers = new ArrayList<>();
            providers.add(provider(cleanup, "auth0", 1));
            Measured gating = measure(AuthProviderParts.DELETE, Models.get(SiteAuthProviderModel.class),
                SiteAuthProviderModel.ID, providers, "sites", "access_rules");
            assertThat(gating.statements()).as("step 3: one provider").isEqualTo(providerReads);
            assertThat(gating.offers()).as("step 3: a gating provider is dead")
                .allMatch(Offer.Unavailable.class::isInstance);
            for (int i = 1; i < 4; i++) {
                providers.add(provider(cleanup, "auth" + i, i - 1));
            }
            Measured providerPage = measure(AuthProviderParts.DELETE, Models.get(SiteAuthProviderModel.class),
                SiteAuthProviderModel.ID, providers, "sites", "access_rules");
            assertThat(providerPage.statements()).as("step 3: four providers").isEqualTo(providerReads);
            assertThat(providerPage.offers().get(1)).as("step 3: a provider nothing names is deletable")
                .isInstanceOf(Offer.Available.class);

            // 4. The providers list's "used by" cells read the delete refusal's own batch: one read of the sites and
            //    one of the rules for one provider as for four, each cell counting what uses it.
            Cells oneUse = cells(HohenheimSlugs.AUTH_PROVIDERS, "used_by", providers.subList(0, 1), "sites",
                "access_rules");
            assertThat(oneUse.statements()).as("step 4: one provider row").isEqualTo(providerReads);
            Cells fourUses = cells(HohenheimSlugs.AUTH_PROVIDERS, "used_by", providers, "sites", "access_rules");
            assertThat(fourUses.statements()).as("step 4: four provider rows, the same reads")
                .isEqualTo(providerReads);
            assertThat(fourUses.cells()).as("step 4: each counts the sites it gates")
                .extracting(cell -> ((Microcopy) cell).key() + "/" + ((Microcopy) cell).args().get("count"))
                .containsExactly(HohenheimMicrocopy.AUTH_PROVIDER.of("used_by_count").key() + "/1",
                    HohenheimMicrocopy.AUTH_PROVIDER.of("used_by_nothing").key() + "/null",
                    HohenheimMicrocopy.AUTH_PROVIDER.of("used_by_count").key() + "/1",
                    HohenheimMicrocopy.AUTH_PROVIDER.of("used_by_count").key() + "/2");
        } finally {
            runAll(cleanup);
        }
    }

    @Test
    void theApplicabilityReadsAskOncePerPage() {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            // 1. Dyndns: one zone's address records, one then five, two of them dynamic: one credential count.
            Row zone = row(cleanup, Models.get(DnsZoneModel.class), Map.of(DnsZoneModel.ORIGIN.getName(),
                PREFIX + "zone.test.", DnsZoneModel.ROLE.getName(), DnsZoneModel.ROLE_PRIMARY,
                DnsZoneModel.ENABLED.getName(), true));
            List<Row> records = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                Row record = row(cleanup, Models.get(DnsRecordModel.class), Map.of(
                    DnsRecordModel.ZONE_ID.getName(), zone.get(DnsZoneModel.ID),
                    DnsRecordModel.NAME.getName(), "host" + i, DnsRecordModel.TYPE.getName(), "A",
                    DnsRecordModel.VALUE.getName(), "203.0.113." + (10 + i), DnsRecordModel.TTL.getName(), 300,
                    DnsRecordModel.ENABLED.getName(), true));
                if (i % 2 == 0) {
                    DynamicDnsService.mintFor(record.get(DnsRecordModel.ID));
                }
                records.add(record);
            }
            cleanup.add(() -> records.forEach(record -> DynamicDnsService.revokeFor(record.get(DnsRecordModel.ID))));
            Map<String, Integer> credentialReads = Map.of("dns_dyndns_credentials", 1);
            assertThat(measure(DnsOperations.REVOKE_DYNAMIC_TOKEN, Models.get(DnsRecordModel.class),
                DnsRecordModel.ID, records.subList(0, 1), "dns_dyndns_credentials").statements())
                .as("step 1: one record").isEqualTo(credentialReads);
            Measured dyndns = measure(DnsOperations.REVOKE_DYNAMIC_TOKEN, Models.get(DnsRecordModel.class),
                DnsRecordModel.ID, records, "dns_dyndns_credentials");
            assertThat(dyndns.statements()).as("step 1: five records").isEqualTo(credentialReads);
            assertThat(dyndns.offers()).as("step 1: Revoke shows exactly on the dynamic records")
                .extracting(offer -> offer instanceof Offer.Available)
                .containsExactly(true, false, true, false, true);

            // 2. Stacks, one then four, two holding a rollback target: one grouped count of the deployments.
            List<Row> stacks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Row stack = row(cleanup, Models.get(StackModel.class), Map.of(StackModel.NAME.getName(),
                    PREFIX + "stack" + i, StackModel.HOST_ID.getName(), HostModel.localHostId(),
                    StackModel.STATUS.getName(), StackModel.STATUS_ACTIVE, StackModel.ENABLED.getName(), false));
                if (i % 2 == 0) {
                    row(cleanup, Models.get(StackDeploymentModel.class), Map.of(
                        StackDeploymentModel.STACK_ID.getName(), stack.get(StackModel.ID),
                        StackDeploymentModel.STATUS.getName(), "success",
                        StackDeploymentModel.SPEC.getName(), "{}"));
                }
                stacks.add(stack);
            }
            Map<String, Integer> deploymentReads = Map.of("stack_deployments", 1);
            assertThat(measure(StackOperations.ROLLBACK, Models.get(StackModel.class), StackModel.ID,
                stacks.subList(0, 1), "stack_deployments").statements()).as("step 2: one stack")
                .isEqualTo(deploymentReads);
            Measured rollback = measure(StackOperations.ROLLBACK, Models.get(StackModel.class), StackModel.ID, stacks,
                "stack_deployments");
            assertThat(rollback.statements()).as("step 2: four stacks").isEqualTo(deploymentReads);
            assertThat(rollback.offers()).as("step 2: Roll back shows exactly on the stacks with a target")
                .extracting(offer -> offer instanceof Offer.Available)
                .containsExactly(true, false, true, false);

            // 3. Sites forcing HTTPS on a name no certificate covers, one then four: one read of their names for
            //    Stop forcing HTTPS, one read of the sites for each domain's Get a certificate.
            List<Row> sites = new ArrayList<>();
            List<Row> domains = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Row site = site(cleanup, "site" + i, null);
                sites.add(site);
                domains.add(row(cleanup, Models.get(SiteDomainModel.class), Map.of(
                    SiteDomainModel.SITE_ID.getName(), site.get(SiteModel.ID),
                    SiteDomainModel.HOSTNAME.getName(), PREFIX + "site" + i + ".example.test",
                    SiteDomainModel.MATCH_TYPE.getName(), SiteDomainModel.MATCH_EXACT,
                    SiteDomainModel.FORCE_SSL.getName(), true)));
            }
            Map<String, Integer> nameReads = Map.of("site_domains", 1);
            assertThat(measure(SiteOperations.STOP_FORCING_HTTPS, Models.get(SiteModel.class), SiteModel.ID,
                sites.subList(0, 1), "site_domains").statements()).as("step 3: one site")
                .isEqualTo(nameReads);
            Measured forcing = measure(SiteOperations.STOP_FORCING_HTTPS, Models.get(SiteModel.class), SiteModel.ID,
                sites, "site_domains");
            assertThat(forcing.statements()).as("step 3: four sites").isEqualTo(nameReads);
            assertThat(forcing.offers()).as("step 3: every site forcing an uncovered name offers the way back")
                .allMatch(Offer.Available.class::isInstance);
            // Get a certificate: one exact name per site, plus one name excluded from Let's Encrypt (another server
            // holds its certificate), which is never offered and never read.
            List<Row> certifiable = new ArrayList<>(domains);
            certifiable.add(row(cleanup, Models.get(SiteDomainModel.class), Map.of(
                SiteDomainModel.SITE_ID.getName(), sites.get(0).get(SiteModel.ID),
                SiteDomainModel.HOSTNAME.getName(), PREFIX + "elsewhere.example.test",
                SiteDomainModel.MATCH_TYPE.getName(), SiteDomainModel.MATCH_EXACT,
                SiteDomainModel.FORCE_SSL.getName(), false,
                SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT.getName(), true)));
            // And one exact name of a TLS passthrough site, whose backend holds its own certificate: never offered.
            Row passthrough = row(cleanup, Models.get(SiteModel.class), new LinkedHashMap<>(Map.of(
                SiteModel.NAME.getName(), PREFIX + "passthrough", SiteModel.SLUG.getName(), PREFIX + "passthrough",
                SiteModel.UPSTREAM_KIND.getName(), SiteModel.UPSTREAM_TLS_PASSTHROUGH,
                SiteModel.SETTINGS.getName(), Map.of("forward_host", "127.0.0.1", "forward_port", 8443),
                SiteModel.ENABLED.getName(), true)));
            List<Row> requestable = new ArrayList<>(certifiable);
            requestable.add(address(cleanup, passthrough, "passthrough.example.test"));
            Map<String, Integer> siteReads = Map.of("sites", 1);
            Measured oneDomain = measure(CertificateOperations.REQUEST_FOR_DOMAIN, Models.get(SiteDomainModel.class),
                SiteDomainModel.ID, certifiable.subList(0, 1), "sites");
            assertThat(oneDomain.statements()).as("step 3: one domain").isEqualTo(siteReads);
            assertThat(oneDomain.offers()).as("step 3: an uncovered exact name is offered Get a certificate")
                .noneMatch(Offer.Hidden.class::isInstance);
            Measured sixDomains = measure(CertificateOperations.REQUEST_FOR_DOMAIN,
                Models.get(SiteDomainModel.class), SiteDomainModel.ID, requestable, "sites");
            assertThat(sixDomains.statements()).as("step 3: six domains").isEqualTo(siteReads);
            assertThat(sixDomains.offers()).as("step 3: offered on every name but the excluded and passthrough ones")
                .extracting(offer -> offer instanceof Offer.Hidden)
                .containsExactly(false, false, false, false, true, true);

            // 3b. The domains list hides Get a certificate on a name a working certificate covers: the working
            //     names are read once per render, for one domain as for five, and the action is drawn on every
            //     uncovered name and not on the covered one.
            Row covered = row(cleanup, Models.get(SiteDomainModel.class), Map.of(
                SiteDomainModel.SITE_ID.getName(), sites.get(1).get(SiteModel.ID),
                SiteDomainModel.HOSTNAME.getName(), PREFIX + "covered.example.test",
                SiteDomainModel.MATCH_TYPE.getName(), SiteDomainModel.MATCH_EXACT,
                SiteDomainModel.FORCE_SSL.getName(), false));
            row(cleanup, Models.get(CertificateModel.class), Map.of(CertificateModel.NICE_NAME.getName(),
                PREFIX + "covering", CertificateModel.PROVIDER.getName(), CertificateModel.PROVIDER_CUSTOM,
                CertificateModel.STATUS.getName(), CertificateModel.STATUS_ACTIVE,
                CertificateModel.DOMAIN_NAMES_TEXT.getName(), PREFIX + "covered.example.test"));
            List<Row> listed = new ArrayList<>(domains);
            listed.add(covered);
            Map<String, Integer> coverageReads = Map.of("certificates", 1);
            Rendered oneRow = render(HohenheimSlugs.DOMAINS, domains.subList(0, 1), "certificates");
            assertThat(oneRow.statements()).as("step 3b: one domain row").isEqualTo(coverageReads);
            assertThat(oneRow.drawn(CertificateOperations.REQUEST_FOR_DOMAIN))
                .as("step 3b: drawn on the uncovered name")
                .containsExactly(true);
            Rendered fiveRows = render(HohenheimSlugs.DOMAINS, listed, "certificates");
            assertThat(fiveRows.statements()).as("step 3b: five domain rows").isEqualTo(coverageReads);
            assertThat(fiveRows.drawn(CertificateOperations.REQUEST_FOR_DOMAIN))
                .as("step 3b: drawn on every uncovered name, never on the covered one")
                .containsExactly(true, true, true, true, false);

            // 3c. The domains list's HTTPS cells: the sites, the working names and the certificate rows are read once
            //     for the page, for one row as for six; a forced uncovered name is broken, an unforced one says
            //     another server holds its certificate, and the covered one works, naming no certificate: its name
            //     and link are the Apps list's (step 1 of theCertificateAndEngineCellsReadOncePerPage), never this
            //     list's (board FO147 screen 1).
            Map<String, Integer> cellReads = Map.of("sites", 1, "certificates", 2);
            assertThat(cells(HohenheimSlugs.DOMAINS, "certificate", certifiable.subList(0, 1), "sites",
                "certificates").statements()).as("step 3c: one domain row").isEqualTo(cellReads);
            List<Row> httpsPage = new ArrayList<>(certifiable);
            httpsPage.add(covered);
            Cells https = cells(HohenheimSlugs.DOMAINS, "certificate", httpsPage, "sites", "certificates");
            assertThat(https.statements()).as("step 3c: six domain rows, the same reads").isEqualTo(cellReads);
            assertThat(https.cells()).as("step 3c: what each row's HTTPS shows")
                .extracting(cell -> ((StateLineCell) cell).state())
                .containsExactly(CertCoverage.ERROR.token(), CertCoverage.ERROR.token(), CertCoverage.ERROR.token(),
                    CertCoverage.ERROR.token(), CertCoverage.NONE.token(), CertCoverage.ACTIVE.token());
            assertThat(((StateLineCell) https.cells().get(4)).detail()).as("step 3c: and why")
                .extracting(Microcopy::key)
                .isEqualTo(HohenheimMicrocopy.SITE_DOMAINS.of("https_uncovered_excluded").key());
            StateLineCell coveredCell = (StateLineCell) https.cells().get(5);
            assertThat(coveredCell.link()).as("step 3c: the covered name names no certificate here").isNull();
            assertThat(coveredCell.url()).as("step 3c: and links none").isNull();

            // 4. Instances, one then four, the first with an install medium in its drive: one read of their drives
            //    for Detach install media, which shows on that one only.
            List<Row> instances = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                instances.add(instance(cleanup, "vm" + i));
            }
            row(cleanup, Models.get(InstanceDeviceModel.class), Map.of(
                InstanceDeviceModel.INSTANCE_ID.getName(), instances.get(0).get(InstanceModel.ID),
                InstanceDeviceModel.TYPE.getName(), InstanceDeviceModel.TYPE_CDROM,
                InstanceDeviceModel.NAME.getName(), "install0",
                InstanceDeviceModel.SOURCE_MEDIA.getName(), PREFIX + "installer.iso"));
            Map<String, Integer> driveReads = Map.of("instance_devices", 1);
            Measured oneDrive = measure(InstanceOperations.DETACH_INSTALL_MEDIA, Models.get(InstanceModel.class),
                InstanceModel.ID, instances.subList(0, 1), "instance_devices");
            assertThat(oneDrive.statements()).as("step 4: one instance").isEqualTo(driveReads);
            assertThat(oneDrive.offers()).as("step 4: a drive holding a medium offers Detach")
                .allMatch(Offer.Available.class::isInstance);
            Measured drives = measure(InstanceOperations.DETACH_INSTALL_MEDIA, Models.get(InstanceModel.class),
                InstanceModel.ID, instances, "instance_devices");
            assertThat(drives.statements()).as("step 4: four instances").isEqualTo(driveReads);
            assertThat(drives.offers()).as("step 4: Detach shows exactly where a drive holds a medium")
                .extracting(offer -> offer instanceof Offer.Available)
                .containsExactly(true, false, false, false);
        } finally {
            runAll(cleanup);
        }
    }

    @Test
    void theOpenSiteLinkAndTheDatabaseVerdictsReadOncePerPage() {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            // 1. Websites visitors reach (switched on, one exact address each, no certificate), one then four, and a
            //    fifth forcing HTTPS on its only name, which no certificate covers: the Open site link reads their
            //    addresses, their protected paths, the working certificate names and the certificate rows once, the
            //    batched read alone decides that the fifth reaches nothing, and each drawn row's target is its own
            //    address, read from that same read.
            List<Row> sites = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Row site = site(cleanup, "open" + i, null);
                address(cleanup, site, "open" + i + ".example.test");
                sites.add(site);
            }
            Row forced = site(cleanup, "open-forced", null);
            row(cleanup, Models.get(SiteDomainModel.class), Map.of(
                SiteDomainModel.SITE_ID.getName(), forced.get(SiteModel.ID),
                SiteDomainModel.HOSTNAME.getName(), PREFIX + "open-forced.example.test",
                SiteDomainModel.MATCH_TYPE.getName(), SiteDomainModel.MATCH_EXACT,
                SiteDomainModel.FORCE_SSL.getName(), true));
            sites.add(forced);
            PanelAction<Row> openSite = SiteActions.operator().stream()
                .filter(action -> action.id().equals(SiteActions.OPEN_SITE)).findFirst().orElseThrow();
            Map<String, Integer> siteReads = Map.of("site_domains", 1, "protected_paths", 1, "certificates", 2);
            Drawn oneSite = draw(openSite, sites.subList(0, 1), "site_domains", "protected_paths", "certificates");
            assertThat(oneSite.statements()).as("step 1: one site").isEqualTo(siteReads);
            assertThat(oneSite.targets()).as("step 1: it opens its own address")
                .containsExactly("http://" + PREFIX + "open0.example.test");
            Drawn fiveSites = draw(openSite, sites, "site_domains", "protected_paths", "certificates");
            assertThat(fiveSites.statements()).as("step 1: five sites, the same reads").isEqualTo(siteReads);
            assertThat(fiveSites.shown()).as("step 1: every reached site offers Open site, the forced one does not")
                .containsExactly(true, true, true, true, false);
            assertThat(fiveSites.targets()).as("step 1: each drawn row opens its own address")
                .containsExactly("http://" + PREFIX + "open0.example.test", "http://" + PREFIX + "open1.example.test",
                    "http://" + PREFIX + "open2.example.test", "http://" + PREFIX + "open3.example.test", null);

            // 2. Instances, each served by a site with an address, one then four, only the first running on a host
            //    that takes it: the instances list's Open site reads the sites serving them, their addresses and their
            //    paths once, and offers itself on the running one only, since a stopped app serves no visitor.
            List<Row> instances = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Row instance = instance(cleanup, "served" + i);
                Map<String, Object> values = new LinkedHashMap<>(Map.of(SiteModel.NAME.getName(),
                    PREFIX + "served-site" + i, SiteModel.SLUG.getName(), PREFIX + "served-site" + i,
                    SiteModel.UPSTREAM_KIND.getName(), "hohenheim:instance", SiteModel.SETTINGS.getName(), Map.of(),
                    SiteModel.ENABLED.getName(), true, SiteModel.INSTANCE_ID.getName(), instance.get(InstanceModel.ID)));
                address(cleanup, row(cleanup, Models.get(SiteModel.class), values), "served" + i + ".example.test");
                instances.add(instance);
            }
            HostFixtures.LocalHostState local = HostFixtures.captureLocal();
            cleanup.add(local::restore);
            HostFixtures.makeLocalPlaceable(16L * 1024);
            Row runningApp = instances.get(0);
            runningApp.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
            Models.get(InstanceModel.class).save(runningApp);
            PanelAction<Row> openInstance = InstanceActions.placedOperator().stream()
                .filter(action -> action.id().equals(InstanceActions.OPEN_SITE)).findFirst().orElseThrow();
            Map<String, Integer> instanceReads = Map.of("sites", 1, "site_domains", 1, "protected_paths", 1);
            Drawn oneInstance = draw(openInstance, instances.subList(0, 1), "sites", "site_domains",
                "protected_paths");
            assertThat(oneInstance.statements()).as("step 2: one instance").isEqualTo(instanceReads);
            assertThat(oneInstance.shown()).as("step 2: a running, served app offers Open site")
                .containsExactly(true);
            assertThat(oneInstance.targets()).as("step 2: it opens the address of the site serving it")
                .containsExactly("http://" + PREFIX + "served0.example.test");
            Drawn fourInstances = draw(openInstance, instances, "sites", "site_domains", "protected_paths");
            assertThat(fourInstances.statements()).as("step 2: four instances, the same reads")
                .isEqualTo(instanceReads);
            assertThat(fourInstances.shown()).as("step 2: only the running app offers Open site")
                .containsExactly(true, false, false, false);
            assertThat(fourInstances.targets()).as("step 2: the running app's own address, nothing elsewhere")
                .containsExactly("http://" + PREFIX + "served0.example.test", null, null, null);
            // The running app and the host's capacity go back before the database steps plant engine instances.
            runningApp.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
            Models.get(InstanceModel.class).save(runningApp);
            local.restore();

            // 3. The databases list's health cells over one running dedicated database, then three running and one
            //    stopped: the serving instances, then the records' hosts and those instances' hosts together, are
            //    read once for the page, and each glyph says what its engine does.
            List<Row> page = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                page.add(dedicated(cleanup, "cell" + i));
            }
            page.add(dedicated(cleanup, "cell3", InstanceModel.STATUS_STOPPED));
            Map<String, Integer> cellReads = Map.of("instances", 1, "servers", 1);
            String running = DatabaseVerdict.State.RUNNING.tone().token();
            String notRunning = DatabaseVerdict.State.NOT_RUNNING.tone().token();
            Cells oneCell = healthTones(HohenheimSlugs.DATABASES, page.subList(0, 1), "instances", "servers");
            assertThat(oneCell.statements()).as("step 3: one database row").isEqualTo(cellReads);
            assertThat(oneCell.cells()).as("step 3: its engine runs").containsExactly(running);
            Cells fourCells = healthTones(HohenheimSlugs.DATABASES, page, "instances", "servers");
            assertThat(fourCells.statements()).as("step 3: four database rows, the same reads").isEqualTo(cellReads);
            assertThat(fourCells.cells()).as("step 3: the stopped engine's row says so")
                .containsExactly(running, running, running, notRunning);

            // 3b. A record whose host no longer resolves (its engine token unknown) has no owner, and neither has a
            //     shared record naming no engine; judged alone or in a page: no engine, though an instance the first
            //     once owned still exists.
            int oddId = dedicated(cleanup, "cell-odd").get(DatabaseModel.ID);
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(oddId))
                .assign(DatabaseModel.ENGINE, "grp2h-unknown").updateAll();
            Row odd = Objects.requireNonNull(Models.get(DatabaseModel.class).find().noCache()
                .where(DatabaseModel.ID.eq(oddId)).first());
            int orphanId = database(cleanup, "cell-orphan", engine(cleanup, "cell-engine")).get(DatabaseModel.ID);
            Models.get(DatabaseModel.class).find().where(DatabaseModel.ID.eq(orphanId))
                .assign(DatabaseModel.ENGINE_ID, (Integer) null).updateAll();
            Row orphan = Objects.requireNonNull(Models.get(DatabaseModel.class).find().noCache()
                .where(DatabaseModel.ID.eq(orphanId)).first());
            assertThat(DatabaseInstances.owned(oddId)).as("step 3b: nothing serves the odd record").isNull();
            assertThat(DatabaseInstances.owned(orphanId)).as("step 3b: nor the orphan").isNull();
            List<DatabaseVerdict> judged = List.of(DatabaseVerdict.ofDatabase(odd), DatabaseVerdict.ofDatabase(orphan),
                DatabaseVerdict.ofDatabases(List.of(page.get(0), odd, orphan)).apply(odd),
                DatabaseVerdict.ofDatabases(List.of(page.get(0), odd, orphan)).apply(orphan));
            for (DatabaseVerdict verdict : judged) {
                assertThat(verdict.state()).as("step 3b: it does not run").isEqualTo(DatabaseVerdict.State.NOT_RUNNING);
                assertThat(Objects.requireNonNull(verdict.reason()).key()).as("step 3b: for want of an engine")
                    .isEqualTo(HohenheimMicrocopy.ATTENTION_DETAIL.of("database_no_engine").key());
            }

            // 3c. A shared engine whose own instance is planted running, with a record on it, whose engine token
            //     becomes unknown: its placement does not resolve, so nothing serves the engine nor the record on it:
            //     no engine, alone and in a page beside a running one, for the record and for the engine itself.
            Row oddEngine = engine(cleanup, "cell-odd-engine");
            int oddEngineId = oddEngine.get(DatabaseEngineModel.ID);
            EngineHandles.plantEngine(oddEngineId, PREFIX + "cell-odd-engine", "mysql", InstanceModel.STATUS_RUNNING);
            Row oddPlanted = Objects.requireNonNull(
                OwnedInstances.soleOwnedBy(DatabaseEngineModel.MODEL_ID, oddEngineId));
            cleanup.add(() -> EngineHandles.unplantEngine(oddEngineId, oddPlanted));
            int onOddId = database(cleanup, "cell-on-odd", oddEngine).get(DatabaseModel.ID);
            Models.get(DatabaseEngineModel.class).find().where(DatabaseEngineModel.ID.eq(oddEngineId))
                .assign(DatabaseEngineModel.ENGINE, "grp2h-unknown").updateAll();
            Row onOdd = Objects.requireNonNull(Models.get(DatabaseModel.class).find().noCache()
                .where(DatabaseModel.ID.eq(onOddId)).first());
            Row oddEngineRow = Objects.requireNonNull(Models.get(DatabaseEngineModel.class).find().noCache()
                .where(DatabaseEngineModel.ID.eq(oddEngineId)).first());
            assertThat(DatabaseInstances.owned(onOddId)).as("step 3c: nothing serves the record on the odd engine")
                .isNull();
            Function<Row, DatabaseVerdict> oddPage = DatabaseVerdict.ofDatabases(List.of(page.get(0), onOdd));
            assertThat(oddPage.apply(page.get(0)).state()).as("step 3c: the running record beside it runs")
                .isEqualTo(DatabaseVerdict.State.RUNNING);
            List<DatabaseVerdict> oddJudged = List.of(DatabaseVerdict.ofDatabase(onOdd), oddPage.apply(onOdd),
                DatabaseVerdict.ofEngine(oddEngineRow),
                DatabaseVerdict.ofEngines(List.of(oddEngineRow)).apply(oddEngineRow));
            for (DatabaseVerdict verdict : oddJudged) {
                assertThat(verdict.state()).as("step 3c: it does not run").isEqualTo(DatabaseVerdict.State.NOT_RUNNING);
                assertThat(Objects.requireNonNull(verdict.reason()).key()).as("step 3c: for want of an engine")
                    .isEqualTo(HohenheimMicrocopy.ATTENTION_DETAIL.of("database_no_engine").key());
            }

            // 4. The dashboard's database items over one stopped dedicated and one engine-less shared database, each
            //    used by an app (beside a running one an app uses), then four of each: every database and every link
            //    is judged in the same reads, each down database is one root item in its verdict's words, and each
            //    app it holds back is an item caused by it.
            String[] tables = {"instance_databases", "instances", "managed_databases", "database_engines", "servers"};
            Row engine = engine(cleanup, "attention-engine");
            Row up = dedicated(cleanup, "up-d0");
            app(cleanup, "up-app-d0", up);
            List<Row> stopped = new ArrayList<>(List.of(dedicated(cleanup, "down-d0", InstanceModel.STATUS_STOPPED)));
            List<Row> engineless = new ArrayList<>(List.of(database(cleanup, "down-s0", engine)));
            app(cleanup, "down-app-d0", stopped.get(0));
            app(cleanup, "down-app-s0", engineless.get(0));
            Map<String, Integer> attentionReads = Map.of("instance_databases", 2, "instances", 7,
                "managed_databases", 4, "database_engines", 3, "servers", 2);
            Attention two = attention(tables);
            assertThat(two.statements()).as("step 4: two databases down").isEqualTo(attentionReads);
            assertDatabaseItems("step 4", two.items(), up, stopped, engineless);
            for (int i = 1; i < 4; i++) {
                stopped.add(dedicated(cleanup, "down-d" + i, InstanceModel.STATUS_STOPPED));
                engineless.add(database(cleanup, "down-s" + i, engine));
                app(cleanup, "down-app-d" + i, stopped.get(i));
                app(cleanup, "down-app-s" + i, engineless.get(i));
            }
            Attention eight = attention(tables);
            assertThat(eight.statements()).as("step 4: eight databases down, the same reads")
                .isEqualTo(attentionReads);
            assertDatabaseItems("step 4", eight.items(), up, stopped, engineless);
        } finally {
            runAll(cleanup);
        }
    }

    @Test
    void theCertificateAndEngineCellsReadOncePerPage() {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            // 1. The Apps list's HTTPS column over one app served by a site with an exact address no certificate
            //    covers, then four, then a fifth whose main name a working certificate covers: the certificate rows
            //    are read once for the whole list (its column and its verdicts share them), never once per main name.
            List<Row> served = new ArrayList<>(List.of(served(cleanup, "https0")));
            Apps oneApp = apps(served, "certificates");
            assertThat(oneApp.https()).as("step 1: its main name has no certificate")
                .extracting(StateLineCell::state).containsExactly(CertCoverage.NONE.token());
            for (int i = 1; i < 4; i++) {
                served.add(served(cleanup, "https" + i));
            }
            Row coveredApp = served(cleanup, "https-covered");
            Row covering = row(cleanup, Models.get(CertificateModel.class), Map.of(
                CertificateModel.NICE_NAME.getName(), PREFIX + "https-covering",
                CertificateModel.PROVIDER.getName(), CertificateModel.PROVIDER_CUSTOM,
                CertificateModel.STATUS.getName(), CertificateModel.STATUS_ACTIVE,
                CertificateModel.DOMAIN_NAMES_TEXT.getName(), PREFIX + "https-covered.example.test"));
            served.add(coveredApp);
            Apps fiveApps = apps(served, "certificates");
            assertThat(fiveApps.statements()).as("step 1: four uncovered main names and a covered one, the same reads")
                .isEqualTo(oneApp.statements());
            assertThat(fiveApps.https()).as("step 1: the uncovered names have no certificate, the covered one works")
                .extracting(StateLineCell::state)
                .containsExactly(CertCoverage.NONE.token(), CertCoverage.NONE.token(), CertCoverage.NONE.token(),
                    CertCoverage.NONE.token(), CertCoverage.ACTIVE.token());
            StateLineCell coveredCell = fiveApps.https().get(4);
            assertThat(coveredCell.link()).as("step 1: the covered name names its certificate")
                .isEqualTo(PREFIX + "https-covering");
            assertThat(coveredCell.url()).as("step 1: and links it").isEqualTo(CmsRoutes.detail(HohenheimSlugs.ADMIN,
                HohenheimSlugs.CERTIFICATES, covering.get(CertificateModel.ID)).toUrl());
            assertThat(fiveApps.candidateReads()).as("step 1: the certificate rows are read once for the list")
                .isEqualTo(1);

            // 1b. A running workload among them: its HTTPS cell, its own verdict and the others' verdicts each ask
            //     the certificate rows, and they share the request's one read (AppHealth.certificateRows).
            Row workload = served.get(0);
            HostFixtures.LocalHostState local = HostFixtures.captureLocal();
            cleanup.add(local::restore);
            HostFixtures.makeLocalPlaceable(16L * 1024);
            workload.set(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING);
            Models.get(InstanceModel.class).save(workload);
            Apps shared = apps(served, "certificates");
            assertThat(shared.candidateReads()).as("step 1b: the column and both kinds of verdict share one read")
                .isEqualTo(1);
            assertThat(shared.https()).as("step 1b: the apps' HTTPS cells are unchanged")
                .extracting(StateLineCell::state)
                .containsExactly(CertCoverage.NONE.token(), CertCoverage.NONE.token(), CertCoverage.NONE.token(),
                    CertCoverage.NONE.token(), CertCoverage.ACTIVE.token());
            // The running workload and the host's capacity go back before the engine step plants an instance.
            workload.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
            Models.get(InstanceModel.class).save(workload);
            local.restore();

            // 2. The Engines list's state cells over one running engine, then that one and three without an
            //    instance: the instances, then the engines' hosts and those instances' hosts together, are read once.
            List<Row> engines = new ArrayList<>(List.of(engine(cleanup, "cell-e0")));
            int runningId = engines.get(0).get(DatabaseEngineModel.ID);
            EngineHandles.plantEngine(runningId, PREFIX + "cell-e0", "mysql", InstanceModel.STATUS_RUNNING);
            Row planted = Objects.requireNonNull(OwnedInstances.soleOwnedBy(DatabaseEngineModel.MODEL_ID, runningId));
            cleanup.add(() -> EngineHandles.unplantEngine(runningId, planted));
            Map<String, Integer> engineReads = Map.of("instances", 1, "servers", 1);
            Cells oneEngine = cells(HohenheimSlugs.DATABASE_ENGINES, "state", engines, "instances", "servers");
            assertThat(oneEngine.statements()).as("step 2: one engine row").isEqualTo(engineReads);
            assertThat(oneEngine.cells()).as("step 2: it runs")
                .extracting(cell -> ((StateLineCell) cell).state())
                .containsExactly(DatabaseVerdict.State.RUNNING.token());
            for (int i = 1; i < 4; i++) {
                engines.add(engine(cleanup, "cell-e" + i));
            }
            Cells fourEngines = cells(HohenheimSlugs.DATABASE_ENGINES, "state", engines, "instances", "servers");
            assertThat(fourEngines.statements()).as("step 2: four engine rows, the same reads")
                .isEqualTo(engineReads);
            assertThat(fourEngines.cells()).as("step 2: an engine without an instance does not run")
                .extracting(cell -> ((StateLineCell) cell).state())
                .containsExactly(DatabaseVerdict.State.RUNNING.token(), DatabaseVerdict.State.NOT_RUNNING.token(),
                    DatabaseVerdict.State.NOT_RUNNING.token(), DatabaseVerdict.State.NOT_RUNNING.token());
        } finally {
            runAll(cleanup);
        }
    }

    @Test
    void theChangesNotLiveVerdictReadsTheDevicesOncePerPage() {
        List<Runnable> cleanup = new ArrayList<>();
        String[] tables = {"instance_devices", "instance_files", "instance_volumes", "instances"};
        try {
            HostFixtures.LocalHostState local = HostFixtures.captureLocal();
            cleanup.add(local::restore);
            HostFixtures.makeLocalPlaceable(16L * 1024);
            // 1. Two running applications holding no device, one's release made from another configuration: the Apps
            //    list says that one's changes are not live yet, which asked what each container is given of its
            //    server's devices, its serving release, its config files and its folders
            //    (ApplicationReleases.PendingReads).
            List<Row> released = new ArrayList<>(List.of(released(cleanup, "live0", 0, true),
                released(cleanup, "live-none", 0, false)));
            Listed two = listed(tables);
            assertThat(two.headlineOf(released.get(0))).as("step 1: its saved change waits for a deploy")
                .isEqualTo("changes_not_live");
            assertThat(two.statements().get("instance_devices"))
                .as("step 1: their devices in one read, the waiting ones in one more").isEqualTo(2);
            Traced listOfTwo = traced();

            // 2. Beside them one holding one card and one holding three, each made from its saved configuration: the
            //    list reads the devices, the serving releases, the config files and the folders as many times as for
            //    the two, never once per app (LE6's check was one more device read per listed app, LE7's one more
            //    serving release, config file and folder read), and only the stale one says a change waits.
            released.add(released(cleanup, "live1", 1, false));
            released.add(released(cleanup, "live3", 3, false));
            Listed four = listed(tables);
            // AIDEV-NOTE: the instances table, read per app elsewhere on the page until LE8 (12 reads for two apps, 20
            //    for four, measured 2026-12-17), is asserted flat with every other table in step 2c.
            assertThat(four.statements()).as("step 2: THE ASSERTION, each read once for the list")
                .containsAllEntriesOf(Map.of("instance_devices", two.statements().get("instance_devices"),
                    "instance_files", two.statements().get("instance_files"),
                    "instance_volumes", two.statements().get("instance_volumes")));
            Traced listOfFour = traced();
            assertThat(released.stream().map(app -> "changes_not_live".equals(four.headlineOf(app))).toList())
                .as("step 2: only the stale one waits").containsExactly(true, false, false, false);

            // 2b. (LE7) Each application's list row and read say the status of the release serving it, never its own
            //     record's, which never runs ("created" beside a live release): the apps and their serving releases
            //     read once for two rows as for four.
            Map<Integer, Integer> readsAt = new LinkedHashMap<>();
            for (int size : List.of(2, 4)) {
                List<String> keys = released.subList(0, size).stream()
                    .map(app -> String.valueOf((Object) app.get(InstanceModel.ID))).toList();
                DatasourceProbe rowProbe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
                Map<String, List<RecordReadLines.Line>> rows;
                try (DatasourceProbe.Armed ignored = rowProbe.recordStatements()) {
                    rowProbe.reset();
                    rows = RecordReadLines.listed(InstanceModel.MODEL_ID, keys, TenantConduits.operator());
                    readsAt.put(size, tableCounts(rowProbe.preparedStatements(), "instances").get("instances"));
                }
                for (String key : keys) {
                    assertThat(rows.get(key)).as("step 2b: THE ASSERTION (LE7), app " + key + " says it runs")
                        .contains(new RecordReadLines.Line(InstanceModel.STATUS.getName(),
                            InstanceModel.STATUS_RUNNING));
                }
            }
            assertThat((String) Models.get(InstanceModel.class).findById(released.get(0).get(InstanceModel.ID))
                .get(InstanceModel.STATUS)).as("step 2b: the application's own record never runs")
                .isNotEqualTo(InstanceModel.STATUS_RUNNING);
            assertThat(readsAt.get(4)).as("step 2b: the same reads for four rows as for two")
                .isEqualTo(readsAt.get(2));

            // 2b2. Stop, Restart and the console line of the Instances list ask what runs of each application's serving
            //      release: one read of the instances for the three verbs together, for two rows as for four, and none
            //      of them reads as not running.
            for (int size : List.of(2, 4)) {
                List<Row> page = released.subList(0, size);
                inRequest(request -> {
                    DatasourceProbe verbProbe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
                    List<String> dead = new ArrayList<>();
                    int reads;
                    try (DatasourceProbe.Armed ignored = verbProbe.recordStatements();
                         DatasourceProbe.Armed onlyThis = verbProbe.measuringOnlyThisThread()) {
                        verbProbe.reset();
                        for (Operation<Row, ?, ?> verb : List.of(InstanceOperations.STOP_NOW,
                                InstanceOperations.RESTART_NOW, InstanceOperations.CONSOLE_COMMAND)) {
                            PanelAction<Row> action = InstanceActions.placedOperator().stream()
                                .filter(placed -> placed.id().equals(verb.id())).findFirst().orElseThrow();
                            Predicate<Row> hidden = action.hiddenOn(page, request.access());
                            Function<Row, @Nullable Microcopy> reasons = action.disabledOn(page, request.access());
                            for (Row app : page) {
                                Microcopy reason = reasons.apply(app);
                                if (hidden.test(app) || reason != null && "power_not_running".equals(reason.key())) {
                                    dead.add(verb.id() + " of " + app.get(InstanceModel.NAME));
                                }
                            }
                        }
                        reads = tableCounts(verbProbe.preparedStatements(), "instances").get("instances");
                    }
                    assertThat(dead).as("step 2b2: each verb of " + size + " live applications has what runs").isEmpty();
                    assertThat(reads).as("step 2b2: THE ASSERTION, the releases read once for the page of " + size)
                        .isLessThanOrEqualTo(1);
                });
            }

            // 2c. (LE8) THE ASSERTION: the whole Apps list, traced per table to the Hohenheim frames that asked. Four
            //     more apps of the same shape read every table as often as four did, but the two the source check
            //     resolves per application as a deploy does (ApplicationReleases.PendingReads): its variables and its
            //     database links, two reads of each per app; and the catalog's generation, asked once by each of the
            //     two words a row says (its kind, what it is made from), read here without a request's conduit.
            //     Before LE8 the instances table was read 12 times for two apps, 20 for four, 36 for eight; deploys
            //     under way and the serving release's variables were read per app too.
            for (int i = 0; i < 4; i++) {
                released(cleanup, "live-more" + i, 0, false);
            }
            Traced listOfEight = traced();
            System.out.println("Apps list reads per table, two apps: " + listOfTwo.tables() + ", four: "
                + listOfFour.tables() + ", eight: " + listOfEight.tables());
            Map<String, Integer> perApp = Map.of("instance_variables", 2, "instance_databases", 2,
                "zenit_model_generations", 2);
            Map<String, Integer> expected = new TreeMap<>(listOfFour.tables());
            perApp.forEach((table, reads) -> expected.merge(table, 4 * reads, Integer::sum));
            assertThat(listOfEight.tables()).as("step 2c: eight apps read as four, two reads per app of variables,"
                + " database links and the catalog's generation alone; grown: " + listOfFour.grownTo(listOfEight))
                .isEqualTo(expected);
            assertThat(List.of(listOfTwo.tables().get("instances"), listOfFour.tables().get("instances")))
                .as("step 2c: the instances read as often for four apps as for two; grown: "
                    + listOfTwo.grownTo(listOfFour)).containsExactly(listOfEight.tables().get("instances"),
                    listOfEight.tables().get("instances"));

            // 3. One app at a time (its overview, a deploy's check), the same verdict reads them once for each app:
            //    what the list paid per row before it read them for the page.
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
            List<String> each;
            try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
                probe.reset();
                for (Row app : released) {
                    ApplicationReleases.configPending(Objects.requireNonNull(Models.get(InstanceModel.class)
                        .findById(app.get(InstanceModel.ID))));
                }
                each = probe.preparedStatements();
            }
            assertThat(tableCounts(each, "instance_devices", "instance_files", "instance_volumes"))
                .as("step 3: one read of each per app on its own")
                .isEqualTo(Map.of("instance_devices", 4, "instance_files", 4, "instance_volumes", 4));
            System.out.println("Changes not live reads, list of two: " + two.statements() + ", list of four: "
                + four.statements() + ", four one at a time: " + tableCounts(each, tables));
        } finally {
            runAll(cleanup);
        }
    }

    @Test
    void theStoragesListAndItsDeleteReadOncePerPage() {
        List<Runnable> cleanup = new ArrayList<>();
        try {
            // 1. Two storages, the first an app backs up to: the Used by cells read the sites, the dumps, the apps
            //    and the owners' grants once each; the used storage's delete is dead with the reason, the other live.
            List<Row> storages = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                storages.add(storage(cleanup, "store" + i));
            }
            Row app = instance(cleanup, "store-app");
            app.set(InstanceModel.BACKUP_TARGET_ID, storages.get(0).get(BackupTargetModel.ID));
            Models.get(InstanceModel.class).save(app);
            String[] tables = {"sites", "database_dumps", "instances", "auth_record_grants"};
            Cells two = cells(HohenheimSlugs.BACKUP_TARGETS, BackupTargetParts.USED_BY_COLUMN, storages, tables);
            assertThat(two.cells()).as("step 1: the used storage says by what, the other nothing")
                .containsExactly("1 app", CellMapper.Computed.EMPTY);
            assertThat(cells(HohenheimSlugs.BACKUP_TARGETS, BackupTargetParts.ADDED_BY_COLUMN, storages).cells())
                .as("step 1: no grant holds them: the operator's").containsOnly("An administrator");
            assertThat(cells(HohenheimSlugs.BACKUP_TARGETS, BackupTargetParts.WHERE_COLUMN, storages).cells())
                .as("step 1: where each is, the folder its kind lists")
                .allMatch(cell -> String.valueOf(cell).contains(PREFIX + "store"));
            Measured twoDeletes = measure(BackupTargetParts.DELETE, Models.get(BackupTargetModel.class),
                BackupTargetModel.ID, storages, tables);
            assertThat(twoDeletes.offers().get(0)).as("step 1: a used storage's delete is dead")
                .isInstanceOf(Offer.Unavailable.class);
            assertThat(twoDeletes.offers().get(1)).as("step 1: an unused one's is live")
                .isInstanceOf(Offer.Available.class);
            String[] listed = {"backup_targets", "sites", "database_dumps", "instances", "auth_record_grants",
                "instance_backups"};
            Cells twoListed = storagesList(listed);
            assertThat(twoListed.cells()).as("step 1: the Storages list holds both records")
                .contains(PREFIX + "store0", PREFIX + "store1");
            Cells twoPicked = dumpsPick(listed);
            assertThat(twoPicked.cells()).as("step 1: the dumps' pick says each storage's kind under its name")
                .contains(PREFIX + "store0: Folder on this server", PREFIX + "store1: Folder on this server");

            // 2. Forty storages: the same reads, for the cells and for the deletes.
            for (int i = 2; i < 40; i++) {
                storages.add(storage(cleanup, "store" + i));
            }
            Cells forty = cells(HohenheimSlugs.BACKUP_TARGETS, BackupTargetParts.USED_BY_COLUMN, storages, tables);
            assertThat(forty.statements()).as("step 2: forty storages, the same reads").isEqualTo(two.statements());
            assertThat(forty.cells()).as("step 2: forty answers").hasSize(40);
            assertThat(measure(BackupTargetParts.DELETE, Models.get(BackupTargetModel.class), BackupTargetModel.ID,
                storages, tables).statements()).as("step 2: and so do their deletes")
                .isEqualTo(twoDeletes.statements());
            Cells fortyListed = storagesList(listed);
            assertThat(fortyListed.statements()).as("step 2: the Storages list reads forty as it reads two")
                .isEqualTo(twoListed.statements());
            assertThat(fortyListed.cells()).as("step 2: forty records listed").contains(PREFIX + "store39");
            assertThat(dumpsPick(listed).statements()).as("step 2: the dumps' pick reads forty as it reads two")
                .isEqualTo(twoPicked.statements());

            // 3. Apps and their backups grow on the first storage, two then eight, each app with a backup kept there:
            //    the Used by cell, the Storages list (its Used by and Last backup) and a Borg repository's page's Used
            //    by (FO144 3a: each app, its backups here and its newest) read as often for eight.
            backup(cleanup, app, storages.get(0));
            Row second = instance(cleanup, "store-app1");
            second.set(InstanceModel.BACKUP_TARGET_ID, storages.get(0).get(BackupTargetModel.ID));
            Models.get(InstanceModel.class).save(second);
            backup(cleanup, second, storages.get(0));
            Cells twoApps = cells(HohenheimSlugs.BACKUP_TARGETS, BackupTargetParts.USED_BY_COLUMN, storages, tables);
            Cells twoAppsListed = storagesList(listed);
            String[] usedByTables = {"instances", "instance_backups", "database_dumps"};
            Cells twoUsers = usedBy(storages.get(0), usedByTables);
            for (int i = 2; i < 8; i++) {
                Row more = instance(cleanup, "store-app" + i);
                more.set(InstanceModel.BACKUP_TARGET_ID, storages.get(0).get(BackupTargetModel.ID));
                Models.get(InstanceModel.class).save(more);
                backup(cleanup, more, storages.get(0));
            }
            Cells eightApps = cells(HohenheimSlugs.BACKUP_TARGETS, BackupTargetParts.USED_BY_COLUMN, storages, tables);
            assertThat(eightApps.cells().get(0)).as("step 3: the storage says its eight apps").isEqualTo("8 apps");
            assertThat(eightApps.statements()).as("step 3: THE ASSERTION -- eight apps, the same reads")
                .isEqualTo(twoApps.statements());
            assertThat(storagesList(listed).statements()).as("step 3: the Storages list reads eight apps' backups as"
                + " it reads two").isEqualTo(twoAppsListed.statements());
            Cells eightUsers = usedBy(storages.get(0), usedByTables);
            assertThat(eightUsers.cells()).as("step 3: the page's Used by names the eight apps").hasSize(8);
            assertThat(eightUsers.statements()).as("step 3: and reads them as it reads two")
                .isEqualTo(twoUsers.statements());

            // 4. Last backup is the newest MADE: a backup made yesterday wins over an archive a read found today that
            //    was made the day before, written later than the backup and so the newer row.
            Instant made = Now.instant().minus(Duration.ofDays(1)).truncatedTo(ChronoUnit.SECONDS);
            backup(cleanup, app, storages.get(1), made, made.plus(Duration.ofMinutes(5)));
            backup(cleanup, app, storages.get(1), made.minus(Duration.ofDays(1)), Now.instant());
            assertThat(cells(HohenheimSlugs.BACKUP_TARGETS, BackupTargetParts.LAST_BACKUP_COLUMN,
                    storages.subList(0, 2)).cells()
                .get(1)).as("step 4: the backup made last, not the row written last").isEqualTo(made);

            // 5. The people who made backups grow, two then eight, each making one of the app's backups: the Backups
            //    tab's Made by (FO144 4a) names each in one read of the accounts, however many there are.
            List<Row> makes = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                makes.add(madeBy(cleanup, app, storages.get(1), person(cleanup, "maker" + i)));
            }
            Cells twoMakers = cells(HohenheimSlugs.INSTANCE_BACKUPS, BorgBackupsTab.MADE_BY_COLUMN, makes,
                "auth_users");
            assertThat(twoMakers.cells()).as("step 5: each backup names who made it")
                .containsExactly(PREFIX + "maker0", PREFIX + "maker1");
            for (int i = 2; i < 8; i++) {
                makes.add(madeBy(cleanup, app, storages.get(1), person(cleanup, "maker" + i)));
            }
            Cells eightMakers = cells(HohenheimSlugs.INSTANCE_BACKUPS, BorgBackupsTab.MADE_BY_COLUMN, makes,
                "auth_users");
            assertThat(eightMakers.cells()).as("step 5: eight makers named").hasSize(8).contains(PREFIX + "maker7");
            assertThat(eightMakers.statements()).as("step 5: THE ASSERTION -- eight people, the same reads")
                .isEqualTo(twoMakers.statements());
        } finally {
            runAll(cleanup);
        }
    }

    @Test
    void theNetworkReadPageAndPickerReadOncePerPage() {
        List<Runnable> cleanup = new ArrayList<>();
        OwnNetworks.overrideForTest(new QuietMachine());
        cleanup.add(() -> OwnNetworks.overrideForTest(null));
        try {
            AccessContext operator = TenantConduits.operator();
            int incus = HostFixtures.admittedIncusHost(PREFIX + "net-incus");
            cleanup.add(() -> HardDeletes.byId(Models.get(HostModel.class), incus));
            // 1. Two networks of one's own: one with an app and a database on it, one with three apps and two
            //    databases. Its read, its page and the Add an app picks read the apps, the records their engines serve
            //    and those databases once: the same statements for both.
            Row few = ownNetwork(cleanup, incus, "few", 1, 1);
            Row many = ownNetwork(cleanup, incus, "many", 3, 2);
            Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
            PanelRequest request = new PanelRequest(admin,
                new EndpointConduit().withAttribute(ConduitAttributes.PRINCIPAL, operator.principal()), operator, null);
            DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
            // Each read runs in a request of its own, as a page reads it: its access and permissions are the request's.
            try (DatasourceProbe.Armed onlyThis = probe.measuringOnlyThisThread()) {
                probe.requireFlat(() -> inRequest(page -> OwnNetworks.readLines(List.of(keyOf(few)), page.access())),
                    () -> inRequest(page -> OwnNetworks.readLines(List.of(keyOf(many)), page.access())),
                    "step 1: the network's read");
                probe.requireFlat(() -> inRequest(page -> new NetworkPage().render(page, few)),
                    () -> inRequest(page -> new NetworkPage().render(page, many)), "step 1: the network's page");
                probe.requireFlat(() -> inRequest(page -> AddNetworkApp.apps(EditContext.of(page.access())
                        .withRecord(few))),
                    () -> inRequest(page -> AddNetworkApp.apps(EditContext.of(page.access()).withRecord(many))),
                    "step 1: Add an app's picks");
            }

            // 2. What they say: the read names each database by its own code, not reached over the VPN; the page
            //    names it as its database with the databases its engine serves; the picks name a database by its own
            //    name, never its engine's, and offer no app already on the network.
            Row database = Objects.requireNonNull(Models.get(DatabaseModel.class).find()
                .where(DatabaseModel.NAME.eq(PREFIX + "many-db0")).first(), "step 2: the database");
            Row engine = Objects.requireNonNull(DatabaseInstances.owned(database.get(DatabaseModel.ID)),
                "step 2: its engine");
            String code = Objects.requireNonNull(OwnedInstances.knownAs(engine).code());
            assertThat(OwnNetworks.readLines(List.of(keyOf(many)), operator).get(keyOf(many)))
                .as("step 2: the read names the database by its code, not reached over the VPN")
                .anySatisfy(line -> assertThat(List.of(line.name(), line.value().contains(
                    "(keeps its own way out) (not reached over the VPN)"))).containsExactly(code, true));
            @SuppressWarnings("unchecked")
            NetworkPageView view = (NetworkPageView) ((Map<String, Object>) new NetworkPage().render(request, many)
                .get()).get("view");
            NetworkPageView.App shown = view.apps().stream().filter(app -> app.app().equals(PREFIX + "many-db0"))
                .findFirst().orElseThrow();
            Microcopy note = Objects.requireNonNull(shown.note(), "step 2: its note");
            assertThat(List.of(note.key(), argsOf(note, "count").get(0)))
                .as("step 2: the page names the database it serves, the VPN not reaching it")
                .containsExactly("net_engine_serves", "1");
            Row spare = instance(cleanup, "net-spare");
            List<String> picks = AddNetworkApp.apps(EditContext.of(operator).withRecord(many)).stream()
                .map(option -> option.label().key()).toList();
            assertThat(picks).as("step 2: the picks name a database by its name, offer what is not on it")
                .contains(PREFIX + "few-db0", (String) spare.get(InstanceModel.NAME))
                .doesNotContain(PREFIX + "many-db0", PREFIX + "many-app0", (String) engine.get(InstanceModel.NAME));
        } finally {
            runAll(cleanup);
        }
    }

    /** @return a network of one's own on the server with that many apps and dedicated databases on it */
    private static Row ownNetwork(List<Runnable> cleanup, int server, String name, int apps, int databases) {
        Row network = Models.get(NetworkModel.class).createEmptyRow();
        network.set(NetworkModel.SERVER_ID, server);
        network.set(NetworkModel.NAME, PREFIX + name);
        Models.get(NetworkModel.class).save(network);
        // Deleted through its model, so its names leave the inside zone with it.
        cleanup.add(() -> Models.get(NetworkModel.class).delete(Objects.requireNonNull(
            Models.get(NetworkModel.class).findById(network.get(NetworkModel.ID)))));
        List<Integer> members = new ArrayList<>();
        for (int i = 0; i < apps; i++) {
            members.add(instance(cleanup, name + "-app" + i).get(InstanceModel.ID));
        }
        for (int i = 0; i < databases; i++) {
            Row database = dedicated(cleanup, name + "-db" + i);
            members.add(Objects.requireNonNull(DatabaseInstances.owned(database.get(DatabaseModel.ID)))
                .get(InstanceModel.ID));
        }
        for (int member : members) {
            Row row = Models.get(NetworkMemberModel.class).createEmptyRow();
            row.set(NetworkMemberModel.NETWORK_ID, network.get(NetworkModel.ID));
            row.set(NetworkMemberModel.INSTANCE_ID, member);
            Models.get(NetworkMemberModel.class).save(row);
        }
        // The members go before their apps and their network do.
        cleanup.add(() -> HardDeletes.where(Models.get(NetworkMemberModel.class),
            NetworkMemberModel.NETWORK_ID.eq(network.get(NetworkModel.ID))));
        return network;
    }

    private static String keyOf(Row network) {
        return String.valueOf((Object) network.get(NetworkModel.ID));
    }

    /**
     * Runs a read in a request of the operator's on the admin panel, as a record tab's dispatch runs it: one conduit
     * for its access, its route and its lineage scope.
     */
    private static void inRequest(Consumer<PanelRequest> read) {
        Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
        Conduit conduit = TenantConduits.stubIn(TenantConduits.operatorPrincipal(), HohenheimSlugs.ADMIN);
        AccessContext access = AccessContext.of(conduit);
        RouteScope.run(conduit, () -> {
            try (LineageScope ignored = LineageScope.open(access)) {
                read.accept(new PanelRequest(admin, conduit, access, null));
            }
        });
    }

    /** A machine that holds nothing and takes every write: the reads measured here never reach one. */
    private static final class QuietMachine implements OwnNetworks.Applier {

        @Override
        public void apply(OwnNetworkState state, OwnNetworkMachine machine) {
        }

        @Override
        public void remove(int networkId, OwnNetworkMachine machine) {
        }

        @Override
        public List<NetworkSubnets.Used> used(OwnNetworkMachine machine) {
            return List.of();
        }

        @Override
        public GuestCardOutcome changeCard(int instanceId, NetworkCard was, NetworkCard now, List<NetworkCard> after) {
            return GuestCardOutcome.NONE;
        }
    }

    // -- measuring ----------------------------------------------------------------------------------------------------

    /** The offers of one operation over a page, and the statements naming each measured table. */
    private record Measured(List<Offer> offers, Map<String, Integer> statements) {
    }

    /** Each rendered row's row actions, and the statements naming each measured table. */
    private record Rendered(List<List<RowOffer>> offers, Map<String, Integer> statements) {

        /** @return per row, whether the operation is drawn among its actions */
        List<Boolean> drawn(Operation<?, ?, ?> operation) {
            return this.offers.stream().map(row -> row.stream().anyMatch(offer -> offer.invoke() != null
                && offer.invoke().id().equals(operation.id()))).toList();
        }
    }

    /** Renders one admin list's row actions over {@code rows}, as the list page does, counting each table's reads. */
    private static Rendered render(String slug, List<Row> rows, String... tables) {
        AccessContext operator = TenantConduits.operator();
        Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
        PanelRequest request = new PanelRequest(admin,
            new EndpointConduit().withAttribute(ConduitAttributes.PRINCIPAL, operator.principal()), operator, null);
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<List<RowOffer>> rendered = new ArrayList<>();
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            Function<Row, List<RowOffer>> offers = PanelResourceCalls.inspect(
                PanelEntryViews.of(HohenheimSlugs.ADMIN, slug), request).rowsForRender(rows, operator);
            rows.forEach(row -> rendered.add(offers.apply(row)));
        }
        return new Rendered(rendered, tableCounts(probe.preparedStatements(), tables));
    }

    /** Offers {@code operation} over {@code rows} through one admitted batch, as a list render asks it. */
    private static Measured measure(Operation<Row, ?, ?> operation, Model model, IntegerField id, List<Row> rows,
                                    String... tables) {
        AccessContext operator = TenantConduits.operator();
        RecordSource<?> source = RecordSource.of(model).project(id).permission(HohenheimPanel.ACCESS).build();
        List<String> keys = rows.stream().map(row -> String.valueOf((Object) row.get(id))).toList();
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<Offer> offers = new ArrayList<>();
        try (DatasourceProbe.Armed ignored = probe.recordStatements();
             DatasourceProbe.Armed onlyThis = probe.measuringOnlyThisThread()) {
            probe.reset();
            SubjectReadPath.Batch<Row> batch = SubjectReadPath.records(source).batch(operator, keys);
            for (Row row : rows) {
                offers.add(batch.offer(operation, row));
            }
        }
        return new Measured(offers, tableCounts(probe.preparedStatements(), tables));
    }

    /**
     * Draws a ROW link over {@code rows} as a list render does: its condition once, then each drawn row's target.
     *
     * @return per row whether it is drawn, and the URL a drawn row opens (null for a row not drawn)
     */
    private static Drawn draw(PanelAction<Row> link, List<Row> rows, String... tables) {
        AccessContext operator = TenantConduits.operator();
        Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
        PanelRequest request = new PanelRequest(admin, Objects.requireNonNull(operator.conduit()), operator, null);
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<Boolean> shown = new ArrayList<>();
        List<String> targets = new ArrayList<>();
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            Predicate<Row> drawn = link.shownOn(rows, operator);
            for (Row row : rows) {
                boolean show = drawn.test(row);
                shown.add(show);
                targets.add(show ? ((UrlTarget) Objects.requireNonNull(link.routeFor(row, request),
                    "a drawn link has its target")).url() : null);
            }
        }
        return new Drawn(shown, targets, tableCounts(probe.preparedStatements(), tables));
    }

    /** Which rows a link is drawn on, where each drawn one goes, and the statements naming each measured table. */
    private record Drawn(List<Boolean> shown, List<String> targets, Map<String, Integer> statements) {
    }

    /** One list page's cells of one column, and the statements naming each measured table. */
    private record Cells(List<Object> cells, Map<String, Integer> statements) {
    }

    /** Reads the administrator's Storages list rows as its page does, their names and each table's reads. */
    private static Cells storagesList(String... tables) {
        AccessContext operator = TenantConduits.operator();
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<Object> names = new ArrayList<>();
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            for (StorageListParts.Listed row : StorageListParts.rows(operator)) {
                names.add(row.values().get("name"));
            }
        }
        return new Cells(names, tableCounts(probe.preparedStatements(), tables));
    }

    /**
     * Reads the options of the setting naming the dumps' storage as its settings pick offers them, each its name and
     * the line under it, and each table's reads.
     */
    private static Cells dumpsPick(String... tables) {
        AccessContext operator = TenantConduits.operator();
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<Object> options = new ArrayList<>();
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            SettingReference reference = Objects.requireNonNull(
                HohenheimSettings.Database.BACKUP_TARGET.getReference(), "the dumps' setting names a storage");
            for (FieldOption<String> option : reference.options(operator,
                    HohenheimSettings.Database.BACKUP_TARGET.optionJudge(EditContext.of(operator)))) {
                options.add(option.value() + ": " + (option.description() == null ? ""
                    : operator.text(option.description())));
            }
        }
        return new Cells(options, tableCounts(probe.preparedStatements(), tables));
    }

    /** Reads a Borg repository page's Used by of the storage as its page does, its users and each table's reads. */
    private static Cells usedBy(Row storage, String... tables) {
        AccessContext operator = TenantConduits.operator();
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<Object> users = new ArrayList<>();
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            users.addAll(BorgStoragePage.view(storage, operator).users());
        }
        return new Cells(users, tableCounts(probe.preparedStatements(), tables));
    }

    /** A person who signs in, removed with the world. */
    private static PrincipalRef person(List<Runnable> cleanup, String name) {
        Row user = row(cleanup, Models.get(UserModel.class), Map.of(UserModel.EMAIL.getName(),
            PREFIX + name + "@example.test", UserModel.DISPLAY_NAME.getName(), PREFIX + name,
            UserModel.ENABLED.getName(), true, UserModel.CREATED_AT.getName(), Now.instant(),
            UserModel.UPDATED_AT.getName(), Now.instant()));
        return new UserPrincipal(user.get(UserModel.ID), PREFIX + name).reference();
    }

    /** A complete backup of the app kept on the storage that {@code by} asked for, removed with the world. */
    private static Row madeBy(List<Runnable> cleanup, Row app, Row storage, PrincipalRef by) {
        return row(cleanup, Models.get(InstanceBackupModel.class), Map.of(
            InstanceBackupModel.INSTANCE_ID.getName(), app.get(InstanceModel.ID),
            InstanceBackupModel.TARGET_ID.getName(), storage.get(BackupTargetModel.ID),
            InstanceBackupModel.STATUS.getName(), InstanceBackupModel.STATUS_COMPLETE,
            InstanceBackupModel.SUMMARY.getName(), Map.of(InstanceBackupModel.SUMMARY_MADE_BY, by.key())));
    }

    /** A complete backup of the app kept on the storage, removed with the world. */
    private static void backup(List<Runnable> cleanup, Row app, Row storage) {
        backup(cleanup, app, storage, null, null);
    }

    /** A complete backup of the app kept on the storage, made at {@code started} and written at {@code written}. */
    private static void backup(List<Runnable> cleanup, Row app, Row storage, @Nullable Instant started,
                               @Nullable Instant written) {
        Row backup = Models.get(InstanceBackupModel.class).createEmptyRow();
        backup.set(InstanceBackupModel.INSTANCE_ID, app.get(InstanceModel.ID));
        backup.set(InstanceBackupModel.TARGET_ID, storage.get(BackupTargetModel.ID));
        backup.set(InstanceBackupModel.STATUS, InstanceBackupModel.STATUS_COMPLETE);
        if (started != null) {
            backup.set(InstanceBackupModel.STARTED_AT, started);
        }
        if (written != null) {
            backup.set(InstanceBackupModel.CREATED_AT, written);
        }
        Models.get(InstanceBackupModel.class).save(backup);
        int id = backup.get(InstanceBackupModel.ID);
        cleanup.add(() -> HardDeletes.byId(Models.get(InstanceBackupModel.class), id));
    }

    /** Reads one list's page of cells as the list page does, counting each table's reads. */
    private static Cells cells(String slug, String column, List<Row> rows, String... tables) {
        AccessContext operator = TenantConduits.operator();
        var entry = PanelEntryViews.of(HohenheimSlugs.ADMIN, slug);
        ColumnSpec spec = Objects.requireNonNull(Objects.requireNonNull(entry.list()).table().column(column));
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<Object> answered = new ArrayList<>();
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            CellMapper<Row> cells = Objects.requireNonNull(entry.reads().readPage(rows, operator), "a page batch");
            for (Row row : rows) {
                answered.add(Objects.requireNonNull(cells.cell(row, spec), "the page answers every row's " + column));
            }
        }
        return new Cells(answered, tableCounts(probe.preparedStatements(), tables));
    }

    /** Reads one list's page of health verdicts as the list page does (one read), counting each table's reads. */
    private static Cells healthTones(String slug, List<Row> rows, String... tables) {
        AccessContext operator = TenantConduits.operator();
        ResourceHealth<Row> health = Objects.requireNonNull(PanelEntryViews.of(HohenheimSlugs.ADMIN, slug).health(),
            "the list declares its health");
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<Object> answered = new ArrayList<>();
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            Function<Row, RecordHealth> verdicts = health.read(rows, operator);
            for (Row row : rows) {
                answered.add(verdicts.apply(row).tone().token());
            }
        }
        return new Cells(answered, tableCounts(probe.preparedStatements(), tables));
    }

    /** The dashboard's database items, and the statements naming each measured table. */
    private record Attention(List<AttentionItem> items, Map<String, Integer> statements) {
    }

    /** Collects the dashboard's database items, counting each table's reads. */
    private static Attention attention(String... tables) {
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<AttentionItem> items = new ArrayList<>();
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            DatabaseAttention.failedDatabases(items);
            DatabaseAttention.unavailableAttachedDatabases(items);
        }
        return new Attention(items, tableCounts(probe.preparedStatements(), tables));
    }

    /**
     * Each down database is one root item titled "is not running" with its verdict's reason, each app it holds back an
     * item caused by it; the running database raises none.
     */
    private static void assertDatabaseItems(String step, List<AttentionItem> items, Row up, List<Row> stopped,
                                            List<Row> engineless) {
        String notRunning = HohenheimMicrocopy.ATTENTION_TITLE.of("database_not_running").key();
        String appDown = HohenheimMicrocopy.ATTENTION_TITLE.of("app_database_down").key();
        // A dedicated database's engine is its own: its stop is said of it, never of "its database server" (R17 P4).
        String engineStopped = HohenheimMicrocopy.ATTENTION_DETAIL.of("database_self_stopped").key();
        String noEngine = HohenheimMicrocopy.ATTENTION_DETAIL.of("database_no_engine").key();
        List<Map.Entry<Row, String>> reasons = new ArrayList<>();
        stopped.forEach(row -> reasons.add(Map.entry(row, engineStopped)));
        engineless.forEach(row -> reasons.add(Map.entry(row, noEngine)));
        for (Map.Entry<Row, String> expected : reasons) {
            Row database = expected.getKey();
            String reason = expected.getValue();
            AttentionSubject subject = AttentionSubject.database(database.get(DatabaseModel.ID));
            List<AttentionItem> roots = items.stream().filter(item -> subject.equals(item.about())).toList();
            assertThat(roots).as(step + ": one root item for " + database.get(DatabaseModel.NAME)).hasSize(1);
            AttentionItem root = roots.get(0);
            assertThat(root.title().key()).as(step + ": titled not running").isEqualTo(notRunning);
            assertThat(argsOf(root.title(), "name")).as(step + ": naming it")
                .containsExactly(String.valueOf((Object) database.get(DatabaseModel.NAME)));
            assertThat(Objects.requireNonNull(root.detail()).key()).as(step + ": with its verdict's reason")
                .isEqualTo(reason);
            assertThat(items).as(step + ": the app it holds back is caused by it")
                .filteredOn(item -> subject.equals(item.causedBy()))
                .extracting(item -> item.title().key()).containsExactly(appDown);
        }
        AttentionSubject running = AttentionSubject.database(up.get(DatabaseModel.ID));
        assertThat(items).as(step + ": the running database raises nothing")
            .noneMatch(item -> running.equals(item.about()) || running.equals(item.causedBy()));
    }

    /**
     * The Apps list's HTTPS cells of some apps, in their order, the statements naming each table, and how many
     * statements read the certificate rows a covering certificate is looked up in (CertificateCoverage.candidates,
     * the only certificates read filtering on the provider being null).
     */
    private record Apps(List<StateLineCell> https, Map<String, Integer> statements, int candidateReads) {
    }

    /** The operator's Apps list as read, and the statements of its read naming each table and in all. */
    private record Listed(List<AppDirectory.App> apps, Map<String, Integer> statements, List<String> all) {

        /** @return the workload's row of the list */
        AppDirectory.App of(Row workload) {
            return this.apps.stream().filter(listed -> listed.cells().source() == AppDirectory.Source.WORKLOAD
                && listed.cells().id() == (int) workload.get(InstanceModel.ID)).findFirst().orElseThrow();
        }

        /** @return the key of the headline the workload's row says its health in */
        String headlineOf(Row workload) {
            return this.of(workload).cells().health().headline().key();
        }
    }

    /** Reads the operator's Apps list as its page does, counting each table's reads. */
    private static Listed listed(String... tables) {
        AccessContext operator = TenantConduits.operator();
        Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        List<AppDirectory.App> apps;
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            apps = AppDirectory.read(admin, operator);
        }
        return new Listed(apps, tableCounts(probe.preparedStatements(), tables), probe.preparedStatements());
    }

    /** Reads the operator's Apps list as its page does, counting each table's reads and the certificate rows'. */
    private static Apps apps(List<Row> workloads, String... tables) {
        Listed listed = listed(tables);
        List<StateLineCell> https = new ArrayList<>();
        for (Row workload : workloads) {
            https.add(Objects.requireNonNull(listed.of(workload).cells().https(), "a served app has an HTTPS cell"));
        }
        // The covering certificates' read (CertificateCoverage.candidates) is the one asking both who issues a
        // certificate and who holds its key.
        Pattern candidates = Pattern.compile(
            "\\bcertificates\\b[\\s\\S]*\\bWHERE\\b[\\s\\S]*\\bprovider\\b[\\s\\S]*\\bkey_holder\\b",
            Pattern.CASE_INSENSITIVE);
        int candidateReads = (int) listed.all().stream().filter(sql -> candidates.matcher(sql).find()).count();
        return new Apps(https, listed.statements(), candidateReads);
    }

    /** @return these arguments of a worded copy, as text */
    private static List<String> argsOf(Microcopy copy, String... names) {
        List<String> args = new ArrayList<>();
        for (String name : names) {
            args.add(String.valueOf(copy.args().get(name)));
        }
        return args;
    }

    /** @return per table, how many of these statements name it */
    private static Map<String, Integer> tableCounts(List<String> statements, String... tables) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String table : tables) {
            Pattern named = Pattern.compile("\\b" + table + "\\b");
            counts.put(table, (int) statements.stream().filter(sql -> named.matcher(sql).find()).count());
        }
        return counts;
    }

    /** A table a statement reads: each name after FROM or JOIN. */
    private static final Pattern TABLE_NAMED = Pattern.compile("\\b(?:FROM|JOIN)\\s+\"?([A-Za-z0-9_]+)\"?",
        Pattern.CASE_INSENSITIVE);

    /**
     * One read of the operator's Apps list traced: per table, how many statements named it, and per table and asking
     * Hohenheim code (its first three frames outside this class), how many.
     */
    private record Traced(Map<String, Integer> tables, Map<String, Map<String, Integer>> callers) {

        /** @return each table read more often in {@code more}, with the callers whose reads grew, from this to that */
        String grownTo(Traced more) {
            StringBuilder grown = new StringBuilder();
            more.tables().forEach((table, count) -> {
                if (!count.equals(this.tables.get(table))) {
                    grown.append("\n  ").append(table).append(": ").append(this.tables.get(table)).append(" -> ")
                        .append(count);
                    Map<String, Integer> before = this.callers.getOrDefault(table, Map.of());
                    more.callers().getOrDefault(table, Map.of()).forEach((caller, asked) -> {
                        if (!asked.equals(before.get(caller))) {
                            grown.append("\n    ").append(before.getOrDefault(caller, 0)).append(" -> ")
                                .append(asked).append(" ").append(caller);
                        }
                    });
                }
            });
            return grown.toString();
        }
    }

    /** Reads the operator's Apps list once to warm it, then once more, tracing every statement it prepares. */
    private static Traced traced() {
        Panel admin = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN), "the admin panel");
        // Each read for a fresh operator: one request reads the list once (AppDirectory.read's memo).
        AppDirectory.read(admin, TenantConduits.operator());
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        Map<String, Integer> tables = new TreeMap<>();
        Map<String, Map<String, Integer>> callers = new TreeMap<>();
        String[] asked = new String[1];
        DatasourceProbe.Armed[] armed = new DatasourceProbe.Armed[1];
        Predicate<String> any = sql -> {
            asked[0] = sql;
            return true;
        };
        Runnable[] trace = new Runnable[1];
        trace[0] = () -> {
            String caller = StackWalker.getInstance().walk(frames -> frames
                .filter(frame -> frame.getClassName().startsWith("be.elevenways.hohenheim.")
                    && !frame.getClassName().startsWith(GroupedReadsQueryCountJourneyTest.class.getName()))
                .limit(3).map(frame -> frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1)
                    + "." + frame.getMethodName() + ":" + frame.getLineNumber())
                .reduce((outer, inner) -> outer + " < " + inner).orElse("?"));
            Set<String> named = new TreeSet<>();
            Matcher matcher = TABLE_NAMED.matcher(asked[0]);
            while (matcher.find()) named.add(matcher.group(1).toLowerCase(Locale.ROOT));
            for (String table : named) {
                tables.merge(table, 1, Integer::sum);
                callers.computeIfAbsent(table, key -> new TreeMap<>()).merge(caller, 1, Integer::sum);
            }
            armed[0] = probe.beforeNextPrepare(any, trace[0]);
        };
        try (DatasourceProbe.Armed onlyThis = probe.measuringOnlyThisThread()) {
            armed[0] = probe.beforeNextPrepare(any, trace[0]);
            AppDirectory.read(admin, TenantConduits.operator());
        } finally {
            armed[0].close();
        }
        return new Traced(tables, callers);
    }

    /** Back up now, Move to shared and the delete over these dedicated databases: each rule's reads, flat. */
    private static void assertDatabaseReads(String step, List<Row> databases, List<Boolean> used) {
        Model model = Models.get(DatabaseModel.class);
        Measured delete = measure(DatabaseParts.DELETE, model, DatabaseModel.ID, databases, "instance_databases",
            "instances");
        assertThat(delete.statements()).as(step + ": the delete reads the links and their apps once")
            .isEqualTo(Map.of("instance_databases", 1, "instances", 1));
        assertThat(delete.offers()).as(step + ": a database an app uses cannot be deleted, an unused one can")
            .extracting(offer -> offer instanceof Offer.Unavailable)
            .containsExactlyElementsOf(used);
        // The verdicts behind Back up now read the serving instances, then the hosts the records name and those
        // instances' hosts in one read (DatabaseInstances.servingAmong); a dump needs a target to go to.
        Measured backUp;
        try (DumpTargetFixture target = DumpTargetFixture.install("grouped-reads-" + System.nanoTime())) {
            backUp = measure(DatabaseParts.BACK_UP_NOW, model, DatabaseModel.ID, databases, "instances",
                "servers", "database_engines");
        } catch (IOException noDirectory) {
            throw new UncheckedIOException(noDirectory);
        }
        assertThat(backUp.statements()).as(step + ": Back up now reads the engines and their hosts once")
            .isEqualTo(Map.of("instances", 1, "servers", 1, "database_engines", 0));
        assertThat(backUp.offers()).as(step + ": every running database can be backed up")
            .allMatch(Offer.Available.class::isInstance);
        // Its applicability (DatabaseService.moveRefusals) resolves the hosts, their shared engines and the records on
        // those engines once for the page, which of those engines still have their data once (a lost disk), and the
        // engines the records own with their places on networks of one's own once; the managed_databases count includes
        // the subject read itself.
        Measured move = measure(DatabaseParts.MOVE_TO_SHARED, model, DatabaseModel.ID, databases, "instances",
            "servers", "database_engines", "managed_databases", "network_members");
        assertThat(move.statements())
            .as(step + ": Move to shared reads the hosts, engines, their records, owned engines and their networks once")
            .isEqualTo(Map.of("instances", 3, "servers", 2, "database_engines", 1, "managed_databases", 2,
                "network_members", 1));
        assertThat(move.offers()).as(step + ": every free running database can move")
            .allMatch(Offer.Available.class::isInstance);
    }

    // -- fixtures -----------------------------------------------------------------------------------------------------

    private static Row engine(List<Runnable> cleanup, String name) {
        return row(cleanup, Models.get(DatabaseEngineModel.class), Map.of(
            DatabaseEngineModel.NAME.getName(), PREFIX + name, DatabaseEngineModel.ENGINE.getName(), "mysql",
            DatabaseEngineModel.ROOT_USER.getName(), "root", DatabaseEngineModel.ROOT_PASSWORD.getName(), "rootpw",
            DatabaseEngineModel.HOST_ID.getName(), HostModel.localHostId(),
            DatabaseEngineModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
    }

    private static Row database(List<Runnable> cleanup, String name, Row engine) {
        return row(cleanup, Models.get(DatabaseModel.class), Map.of(DatabaseModel.NAME.getName(), PREFIX + name,
            DatabaseModel.ENGINE.getName(), "mysql", DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_SHARED,
            DatabaseModel.ENGINE_ID.getName(), engine.get(DatabaseEngineModel.ID),
            DatabaseModel.DB_NAME.getName(), name.replace("-", "") + "db",
            DatabaseModel.DB_USER.getName(), name.replace("-", "") + "user",
            DatabaseModel.DB_PASSWORD.getName(), name + "-secret-password",
            DatabaseModel.HOST_ID.getName(), HostModel.localHostId(),
            DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
    }

    /** A dedicated, persistent database whose own engine instance is planted RUNNING. */
    private static Row dedicated(List<Runnable> cleanup, String name) {
        return dedicated(cleanup, name, InstanceModel.STATUS_RUNNING);
    }

    /** A dedicated, persistent database whose own engine instance is planted in this status. */
    private static Row dedicated(List<Runnable> cleanup, String name, String status) {
        Row database = row(cleanup, Models.get(DatabaseModel.class), Map.of(DatabaseModel.NAME.getName(),
            PREFIX + name, DatabaseModel.ENGINE.getName(), "mysql", DatabaseModel.PLACEMENT.getName(),
            DatabaseModel.PLACEMENT_DEDICATED, DatabaseModel.DB_NAME.getName(), name + "db",
            DatabaseModel.DB_USER.getName(), name + "user", DatabaseModel.DB_PASSWORD.getName(),
            name + "-secret-password", DatabaseModel.EPHEMERAL.getName(), false,
            DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE));
        Integer id = database.get(DatabaseModel.ID);
        EngineHandles.plant(id, PREFIX + name, "mysql", status);
        Row planted = DatabaseInstances.owned(id);
        cleanup.add(() -> OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID, id,
            () -> HardDeletes.row(Models.get(InstanceModel.class), planted)));
        return database;
    }

    /** An app instance the database is attached to. */
    private static void app(List<Runnable> cleanup, String name, Row database) {
        Row app = instance(cleanup, name);
        row(cleanup, Models.get(InstanceDatabaseModel.class), Map.of(
            InstanceDatabaseModel.INSTANCE_ID.getName(), app.get(InstanceModel.ID),
            InstanceDatabaseModel.DATABASE_ID.getName(), database.get(DatabaseModel.ID),
            InstanceDatabaseModel.ENV_PREFIX.getName(), "DB"));
    }

    /** A domain answering {@code hostname} exactly for this site, plain HTTP allowed. */
    private static Row address(List<Runnable> cleanup, Row site, String hostname) {
        return row(cleanup, Models.get(SiteDomainModel.class), Map.of(
            SiteDomainModel.SITE_ID.getName(), site.get(SiteModel.ID),
            SiteDomainModel.HOSTNAME.getName(), PREFIX + hostname,
            SiteDomainModel.MATCH_TYPE.getName(), SiteDomainModel.MATCH_EXACT,
            SiteDomainModel.FORCE_SSL.getName(), false));
    }

    /** @return a stopped workload app, served by a site of its own whose one exact address is named after it */
    private static Row served(List<Runnable> cleanup, String name) {
        Row workload = instance(cleanup, name);
        Map<String, Object> site = new LinkedHashMap<>(Map.of(SiteModel.NAME.getName(), PREFIX + name + "-site",
            SiteModel.SLUG.getName(), PREFIX + name + "-site", SiteModel.UPSTREAM_KIND.getName(), "hohenheim:instance",
            SiteModel.SETTINGS.getName(), Map.of(), SiteModel.ENABLED.getName(), true,
            SiteModel.INSTANCE_ID.getName(), workload.get(InstanceModel.ID)));
        address(cleanup, row(cleanup, Models.get(SiteModel.class), site), name + ".example.test");
        return workload;
    }

    /**
     * @return a running application on this server, served by a release made from its saved configuration (from
     *         another when {@code stale}), holding {@code cards} graphics cards its server's read names nothing of
     */
    private static Row released(List<Runnable> cleanup, String name, int cards, boolean stale) {
        Model instances = Models.get(InstanceModel.class);
        Row app = row(cleanup, instances, Map.of(InstanceModel.NAME.getName(), PREFIX + name,
            InstanceModel.KIND.getName(), "hohenheim:application",
            InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("repository_url",
                "https://git.example.test/acme/" + name + ".git")),
            InstanceModel.HOST_ID.getName(), HostModel.localHostId()));
        int id = app.get(InstanceModel.ID);
        Row release = instances.createEmptyRow();
        Map.<String, Object>of(InstanceModel.NAME.getName(), PREFIX + name + "-release",
            InstanceModel.KIND.getName(), "hohenheim:release",
            InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "alpine")),
            InstanceModel.HOST_ID.getName(), HostModel.localHostId(),
            InstanceModel.RUNTIME_ROLE.getName(), InstanceModel.ROLE_SERVING).forEach(release::set);
        ApplicationReleases.inScopeUnchecked(id, () -> instances.save(release));
        // A release is its application's generated row: removed in its scope, as written.
        cleanup.add(() -> ApplicationReleases.inScopeUnchecked(id, () -> HardDeletes.row(instances, release)));
        instances.find().where(InstanceModel.ID.eq(release.get(InstanceModel.ID)))
            .assign(InstanceModel.STATUS, InstanceModel.STATUS_RUNNING).updateAll();
        Row serving = Objects.requireNonNull(instances.findById(release.get(InstanceModel.ID)));
        Map<String, Object> built = new LinkedHashMap<>(InstanceModel.settingsOf(serving));
        built.put("source_fingerprint", stale ? "made-from-another"
            : ApplicationReleases.configuredFingerprint(Objects.requireNonNull(instances.findById(id)), serving));
        serving.set(InstanceModel.SETTINGS, built);
        ApplicationReleases.inScopeUnchecked(id, () -> instances.save(serving));
        for (int card = 0; card < cards; card++) {
            row(cleanup, Models.get(InstanceDeviceModel.class), Map.of(InstanceDeviceModel.INSTANCE_ID.getName(), id,
                InstanceDeviceModel.TYPE.getName(), InstanceDeviceModel.TYPE_GPU,
                InstanceDeviceModel.NAME.getName(), "gpu" + card,
                InstanceDeviceModel.HOST_DEVICE.getName(), "pci:0000:0" + card + ":00.0"));
        }
        return app;
    }

    private static Row instance(List<Runnable> cleanup, String name) {
        return row(cleanup, Models.get(InstanceModel.class), Map.of(InstanceModel.NAME.getName(), PREFIX + name,
            InstanceModel.KIND.getName(), "hohenheim:docker_container",
            InstanceModel.SETTINGS.getName(), new LinkedHashMap<>(Map.of("image", "alpine")),
            InstanceModel.STATUS.getName(), InstanceModel.STATUS_STOPPED,
            InstanceModel.HOST_ID.getName(), HostModel.localHostId()));
    }

    private static Row environment(List<Runnable> cleanup, Row project, String name, int variables) {
        Row environment = row(cleanup, Models.get(EnvironmentModel.class), Map.of(
            EnvironmentModel.PROJECT_ID.getName(), project.get(ProjectModel.ID),
            EnvironmentModel.NAME.getName(), PREFIX + name));
        for (int i = 0; i < variables; i++) {
            row(cleanup, Models.get(InstanceVariableModel.class), Map.of(
                InstanceVariableModel.ENVIRONMENT_ID.getName(), environment.get(EnvironmentModel.ID),
                InstanceVariableModel.KEY.getName(), "GRP2H_" + i,
                InstanceVariableModel.KIND.getName(), InstanceVariableModel.KIND_PLAIN,
                InstanceVariableModel.PLAIN_VALUE.getName(), "held"));
        }
        return environment;
    }

    private static Row image(List<Runnable> cleanup, String name) {
        return row(cleanup, Models.get(RuntimeImageModel.class), Map.of(RuntimeImageModel.NAME.getName(),
            PREFIX + name, RuntimeImageModel.DOCKER_IMAGE.getName(), "alpine:latest",
            RuntimeImageModel.ENABLED.getName(), true));
    }

    private static Row peer(List<Runnable> cleanup, String name) {
        return row(cleanup, Models.get(DnsPeerModel.class), Map.of(DnsPeerModel.NAME.getName(), PREFIX + name,
            DnsPeerModel.TRANSFER_HOST.getName(), "192.0.2.10"));
    }

    /** A remote host carrying {@code stacks} stacks. */
    private static Row server(List<Runnable> cleanup, String name, int stacks) {
        int id = HostFixtures.admittedDockerHost(PREFIX + name, 4096);
        Row server = Models.get(HostModel.class).findById(id);
        cleanup.add(() -> HardDeletes.byId(Models.get(HostModel.class), id));
        for (int i = 0; i < stacks; i++) {
            row(cleanup, Models.get(StackModel.class), Map.of(StackModel.NAME.getName(), PREFIX + name + "-stack" + i,
                StackModel.HOST_ID.getName(), id, StackModel.STATUS.getName(), StackModel.STATUS_STOPPED,
                StackModel.ENABLED.getName(), false));
        }
        return server;
    }

    /** A basic-auth provider gating {@code sites} sites. */
    private static Row provider(List<Runnable> cleanup, String name, int sites) {
        Row provider = row(cleanup, Models.get(SiteAuthProviderModel.class), Map.of(
            SiteAuthProviderModel.NAME.getName(), PREFIX + name,
            SiteAuthProviderModel.PROVIDER_TYPE.getName(), "hohenheim:basic",
            SiteAuthProviderModel.CONFIG.getName(), new BasicAuthProviderType()
                .normalizeConfigForSave(Map.of("credentials", Map.of("alice", "s3cret")), null)));
        for (int i = 0; i < sites; i++) {
            site(cleanup, name + "-site" + i, provider.get(SiteAuthProviderModel.ID));
        }
        return provider;
    }

    private static Row site(List<Runnable> cleanup, String name, Integer providerId) {
        Map<String, Object> values = new LinkedHashMap<>(Map.of(SiteModel.NAME.getName(), PREFIX + name,
            SiteModel.SLUG.getName(), PREFIX + name, SiteModel.UPSTREAM_KIND.getName(), "hohenheim:static",
            SiteModel.SETTINGS.getName(), Map.of("root_path", "/tmp"), SiteModel.ENABLED.getName(), true));
        if (providerId != null) {
            values.put(SiteModel.AUTH_PROVIDER_ID.getName(), providerId);
        }
        return row(cleanup, Models.get(SiteModel.class), values);
    }

    private static Row row(List<Runnable> cleanup, Model model, Map<String, Object> values) {
        Row row = model.createEmptyRow();
        values.forEach(row::set);
        model.save(row);
        cleanup.add(() -> HardDeletes.row(model, row));
        return row;
    }

    /** A storage on a folder of this server, as an operator adds one. */
    private static Row storage(List<Runnable> cleanup, String name) {
        return row(cleanup, Models.get(BackupTargetModel.class), Map.of(BackupTargetModel.NAME.getName(),
            PREFIX + name, BackupTargetModel.KIND.getName(), LocalFolderStorageKind.ID.toString(),
            BackupTargetModel.SETTINGS.getName(), Map.of(LocalFolderStorageKind.FOLDER.getName(),
                Path.of(System.getProperty("java.io.tmpdir"), PREFIX + name).toString())));
    }

    /** Undoes the fixtures, newest first. */
    private static void runAll(List<Runnable> cleanup) {
        for (int i = cleanup.size() - 1; i >= 0; i--) {
            cleanup.get(i).run();
        }
    }
}
