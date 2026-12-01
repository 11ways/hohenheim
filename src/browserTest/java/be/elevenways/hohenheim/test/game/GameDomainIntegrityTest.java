package be.elevenways.hohenheim.test.game;

import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.game.GameTemplateSeeder;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.instance.TestWorkloads;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static be.elevenways.hohenheim.test.TestAccessContexts.contextFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The game-domain write funnel's integrity: generated DNS lands only in a zone this
 * controller is PRIMARY for, and a refusal after the save leaves nothing behind.
 *
 * AIDEV-NOTE: the two defects this pins. ONE: the zone lookup read every enabled zone,
 * secondaries included, so a mapping under a more specific REPLICA zone wrote its SRV/A
 * rows into the replica and bumped its serial. TWO: the mapping was saved before the
 * steps that can refuse (link, push, re-render), so a refusal left it stored and the
 * operator's retry was refused as a duplicate.
 *
 * AIDEV-NOTE: the two tests are independent: each makes the mappings it needs on its own
 * domain row. The refusal test used to move the mapping the zone test had created, handed
 * over in a static field, so it could not run alone.
 */
class GameDomainIntegrityTest extends HohenheimHttpTestBase {

    private static final String PRIMARY_ORIGIN = "gamezone.test";
    private static final String REPLICA_ORIGIN = "replica.gamezone.test";
    private static final String REPLICA_HOST = "srv.replica.gamezone.test";
    private static final String MOVE_HOST = "move.gamezone.test";

    /** Where the proxies' velocity.toml is: in their data volume at /data, as their package names it. */
    private static final String CONFIG_PATH = "/data/velocity.toml";

    private static int primaryZoneId;
    private static int replicaZoneId;
    private static int replicaDomainId;
    private static int moveDomainId;
    private static int backendId;
    private static int proxyId;
    private static int secondProxyId;
    private static int legacyProxyId;
    private static UUID tenantId;

    @BeforeAll
    static void fixtures() {
        var sites = Models.get(SiteModel.class);
        Row site = sites.createEmptyRow();
        site.set(SiteModel.NAME, "Game integrity site");
        site.set(SiteModel.SLUG, "game-integrity-site");
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        sites.save(site);
        int siteId = site.get(SiteModel.ID);

        replicaDomainId = domain(siteId, REPLICA_HOST);
        moveDomainId = domain(siteId, MOVE_HOST);

        backendId = instance("game-integrity-backend");
        proxyId = proxy("game-integrity-proxy", true);
        secondProxyId = proxy("game-integrity-proxy-2", false);
        legacyProxyId = proxy("game-integrity-proxy-legacy", true);

        tenantId = ApiSupport.user("tenant@game-integrity.test");
        RecordGrants.grant(GrantSubjectType.USER, tenantId, SiteModel.MODEL_ID, siteId,
            HohenheimCapabilities.MANAGE, true);
        for (int instance : List.of(backendId, proxyId, secondProxyId, legacyProxyId)) {
            RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, instance,
                HohenheimCapabilities.MANAGE, true);
        }

        primaryZoneId = zone(PRIMARY_ORIGIN, DnsZoneModel.ROLE_PRIMARY);
        replicaZoneId = zone(REPLICA_ORIGIN, DnsZoneModel.ROLE_SECONDARY);
        DnsZoneStore.INSTANCE.reload();

        int serverId = HostModel.canonicalHostId(null);
        PortLedger.claimPreallocated(serverId, "", 25611, "tcp",
            InstanceModel.MODEL_ID, proxyId, "game-integrity-test");
        PortLedger.claimPreallocated(serverId, "", 25612, "tcp",
            InstanceModel.MODEL_ID, secondProxyId, "game-integrity-test");
    }

    /**
     * Take every mapping and proxy backend this class made down again, then the proxy files: the database is shared
     * with the other shared-server classes, and GameDomainAuthorityTest counts mappings and generated rows globally.
     */
    @AfterAll
    static void removeMappings() {
        List<Integer> proxies = List.of(proxyId, secondProxyId, legacyProxyId);
        for (int instance : proxies) {
            for (Row mapping : Models.get(GameDomainModel.class).findByProxyId(instance)) {
                GameDomains.deleteAuthorized(tenant(), mapping.get(GameDomainModel.ID));
            }
            for (Row backend : Models.get(GameProxyBackendModel.class).findByProxyId(instance)) {
                Models.get(GameProxyBackendModel.class).delete(backend);
            }
        }
        var files = Models.get(InstanceFileModel.class);
        for (Row stray : files.find()
                .where(InstanceFileModel.CONTAINER_PATH.eq(CONFIG_PATH))
                .and(InstanceFileModel.GENERATED_BY.isNull()).all()) {
            Integer owner = stray.get(InstanceFileModel.INSTANCE_ID);
            if (owner != null && proxies.contains(owner)) {
                files.delete(stray);
            }
        }
    }

    /** Generated DNS for a host under a replica zone lands in the covering PRIMARY zone. */
    @Test
    void generatedDnsNeverLandsInASecondaryZone() {
        long replicaSerial = serialOf(replicaZoneId);

        // 1. Map a hostname whose MOST specific enabled zone is a secondary.
        Row mapping = GameDomains.applyAuthorized(tenant(),
            mappingRow(replicaDomainId, backendId, proxyId));
        int replicaMappingId = mapping.get(GameDomainModel.ID);

        // 2. The SRV row exists, in the primary zone, named relative to it.
        Row srv = generatedRow(replicaMappingId, DnsRecordModel.TYPE_SRV);
        assertThat(srv).as("step 2: the generated SRV row exists").isNotNull();
        assertThat((Integer) srv.get(DnsRecordModel.ZONE_ID))
            .as("step 2: it was written into the zone this controller is PRIMARY for")
            .isEqualTo(primaryZoneId);
        assertThat((String) srv.get(DnsRecordModel.NAME))
            .as("step 2: its owner name is relative to the primary origin")
            .isEqualTo("_minecraft._tcp.srv.replica");

        // 3. The replica received no row and no serial bump.
        assertThat(Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.ZONE_ID.eq(replicaZoneId)).count())
            .as("step 3: nothing was written into the secondary zone").isZero();
        assertThat(serialOf(replicaZoneId))
            .as("step 3: the secondary zone's serial was not bumped").isEqualTo(replicaSerial);

        // 4. With no primary covering the name at all, the lookup answers null rather
        //    than falling back to the replica.
        assertThat(GameDomains.zoneFor("elsewhere.replica-only.test"))
            .as("step 4: no covering zone answers null").isNull();
        assertThat((Integer) GameDomains.zoneFor(REPLICA_HOST).get(DnsZoneModel.ID))
            .as("step 4: the replica-covered name resolves to the primary")
            .isEqualTo(primaryZoneId);
    }

    /**
     * A refusal AFTER the save rolls the whole write back: the mapping keeps its old
     * proxy, the new proxy's file is as its operator left it, and the retry succeeds.
     */
    @Test
    void aRefusalAfterTheSaveLeavesTheMappingAsItWas() {
        var files = Models.get(InstanceFileModel.class);

        // 1. The mapping that will move.
        int movingMappingId = GameDomains.applyAuthorized(tenant(),
            mappingRow(moveDomainId, backendId, proxyId)).get(GameDomainModel.ID);

        // 2. The operator writes a file Hohenheim cannot read onto the SECOND proxy, which no mapping uses yet, so
        //    it is stored as written. Writing that proxy's servers into it now refuses (game_file_unreadable).
        String unreadable = "# mine\nmotd = \"never closed\n";
        Row handAuthored = files.createEmptyRow();
        handAuthored.set(InstanceFileModel.INSTANCE_ID, secondProxyId);
        handAuthored.set(InstanceFileModel.CONTAINER_PATH, CONFIG_PATH);
        handAuthored.set(InstanceFileModel.CONTENT, unreadable);
        files.save(handAuthored);

        // 3. Moving the mapping to the second proxy SAVES first and writes that proxy's file after: that refuses.
        Row move = Models.get(GameDomainModel.class).findById(movingMappingId);
        move.set(GameDomainModel.PROXY_INSTANCE_ID, secondProxyId);
        Throwable refused = catchThrowable(() -> GameDomains.applyAuthorized(tenant(), move));
        assertThat(refused)
            .as("step 3: the second proxy's unreadable file refuses the move")
            .isInstanceOf(Violations.class);

        // 4. THE DEFECT: nothing of the refused write survives.
        assertThat((Integer) Models.get(GameDomainModel.class).findById(movingMappingId)
                .get(GameDomainModel.PROXY_INSTANCE_ID))
            .as("step 4: the stored mapping still names the first proxy")
            .isEqualTo(proxyId);
        assertThat((String) configRow(secondProxyId).get(InstanceFileModel.CONTENT))
            .as("step 4: the second proxy's file is as its operator wrote it")
            .isEqualTo(unreadable);

        // 5. POSITIVE ANCHOR: with the file readable the SAME move succeeds, so step 3's
        //    refusal was the file and a retry is never refused as a duplicate.
        Row fixed = configRow(secondProxyId);
        fixed.set(InstanceFileModel.CONTENT, "# mine\nmotd = \"closed\"\n");
        files.save(fixed);
        Row retry = Models.get(GameDomainModel.class).findById(movingMappingId);
        retry.set(GameDomainModel.PROXY_INSTANCE_ID, secondProxyId);
        assertThat(catchThrowable(() -> GameDomains.applyAuthorized(tenant(), retry)))
            .as("step 5: the retried move succeeds").isNull();
        assertThat((Integer) Models.get(GameDomainModel.class).findById(movingMappingId)
                .get(GameDomainModel.PROXY_INSTANCE_ID))
            .as("step 5: and is stored").isEqualTo(secondProxyId);
        assertThat((String) configRow(secondProxyId).get(InstanceFileModel.CONTENT))
            .as("step 5: the second proxy's file keeps the operator's lines and now names the backend")
            .startsWith("# mine\nmotd = \"closed\"\n\n[servers]\ngame-integrity-backend = ");
    }

    /**
     * A proxy file an earlier version generated wholly (attributed, read-only to everyone) is handed to its
     * operator at boot without anyone acting: its own lines with the same servers and forced hosts.
     */
    @Test
    void aProxyFileAnEarlierVersionGeneratedIsHandedToItsOperator() throws Exception {
        var files = Models.get(InstanceFileModel.class);
        int mappingId = GameDomains.applyAuthorized(tenant(),
            mappingRow(moveDomainId, backendId, legacyProxyId)).get(GameDomainModel.ID);
        try {
            // 1. The proxy file as an earlier version left it: wholly rendered, attributed game_domain.
            Row current = configRow(legacyProxyId);
            files.delete(current);
            Row legacy = files.createEmptyRow();
            legacy.set(InstanceFileModel.INSTANCE_ID, legacyProxyId);
            legacy.set(InstanceFileModel.CONTAINER_PATH, CONFIG_PATH);
            legacy.set(InstanceFileModel.MODE, "0644");
            legacy.set(InstanceFileModel.CONTENT, "# Generated by hohenheim (game-domains). Manual edits are"
                + " overwritten\n# on every mapping change; edit the mappings instead.\nconfig-version = \"2.6\"\n"
                + "[servers]\nbackend-" + backendId + " = \"old:25565\"\n");
            GeneratedRows.as(new GeneratedRows.Attribution(GameDomains.SOURCE, InstanceModel.MODEL_ID.toString(),
                legacyProxyId), () -> files.save(legacy));
            Row guarded = configRow(legacyProxyId);
            guarded.set(InstanceFileModel.CONTENT, "motd = \"mine\"\n");
            assertThat(catchThrowable(() -> files.save(guarded)))
                .as("step 1: such a row is read-only to the operator").isInstanceOf(Violations.class);

            // 2. The boot step hands it over: no attribution, its own lines with the mapping's tables written again.
            GameDomains.adoptGeneratedProxyFiles();
            Row adopted = configRow(legacyProxyId);
            assertThat((String) adopted.get(InstanceFileModel.GENERATED_BY))
                .as("step 2: the file is the operator's").isNull();
            assertThat((String) adopted.get(InstanceFileModel.CONTENT))
                .as("step 2: its own lines with the same server and forced host, the stale server gone")
                .startsWith("# Generated by hohenheim (game-domains).")
                .contains("config-version = \"2.6\"\n")
                .contains("[forced-hosts]\n\"" + MOVE_HOST + "\" = [\"game-integrity-backend\"]\n")
                .doesNotContain("old:25565");

            // 3. The operator's edit now saves, Hohenheim's tables written into it.
            adopted.set(InstanceFileModel.CONTENT, "motd = \"mine\"\n");
            files.save(adopted);
            assertThat((String) configRow(legacyProxyId).get(InstanceFileModel.CONTENT))
                .as("step 3: the edit kept, the servers written")
                .startsWith("motd = \"mine\"\n\n[servers]\ngame-integrity-backend = ");
        } finally {
            GameDomains.deleteAuthorized(tenant(), mappingId);
        }
    }

    // -- fixtures -------------------------------------------------------------

    private static int domain(int siteId, String hostname) {
        var domains = Models.get(SiteDomainModel.class);
        Row domain = domains.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, siteId);
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domains.save(domain);
        return domain.get(SiteDomainModel.ID);
    }

    /** @return a proxy drawing from the Velocity package, its velocity.toml in its data volume when it has one */
    private static int proxy(String name, boolean withFile) {
        var model = Models.get(InstanceModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        row.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "tag", "latest",
            "game_package", GameTemplateSeeder.VELOCITY_PACKAGE));
        model.save(row);
        int id = row.get(InstanceModel.ID);
        TestWorkloads.declareVolumes(id, Map.of("data", "/data"));
        if (withFile) {
            Row file = Models.get(InstanceFileModel.class).createEmptyRow();
            file.set(InstanceFileModel.INSTANCE_ID, id);
            file.set(InstanceFileModel.CONTAINER_PATH, CONFIG_PATH);
            file.set(InstanceFileModel.MODE, "0644");
            file.set(InstanceFileModel.CONTENT, "[servers]\n\n[forced-hosts]\n");
            Models.get(InstanceFileModel.class).save(file);
        }
        return id;
    }

    private static int instance(String name) {
        var model = Models.get(InstanceModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        row.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "tag", "latest"));
        model.save(row);
        return row.get(InstanceModel.ID);
    }

    private static int zone(String origin, String role) {
        var zones = Models.get(DnsZoneModel.class);
        Row zone = zones.createEmptyRow();
        zone.set(DnsZoneModel.ORIGIN, origin);
        zone.set(DnsZoneModel.ROLE, role);
        zone.set(DnsZoneModel.ENABLED, true);
        zone.set(DnsZoneModel.DEFAULT_TTL, 3600);
        zone.set(DnsZoneModel.NEGATIVE_TTL, 300);
        zone.set(DnsZoneModel.SOA_REFRESH, 7200);
        zone.set(DnsZoneModel.SOA_RETRY, 3600);
        zone.set(DnsZoneModel.SOA_EXPIRE, 1209600);
        zones.save(zone);
        return zone.get(DnsZoneModel.ID);
    }

    private static long serialOf(int zoneId) {
        Object serial = Models.get(DnsZoneModel.class).findById(zoneId).get(DnsZoneModel.SERIAL);
        return serial instanceof Number number ? number.longValue() : 0L;
    }

    private static Row mappingRow(int domain, int backend, int proxy) {
        Row row = Models.get(GameDomainModel.class).createEmptyRow();
        row.set(GameDomainModel.SITE_DOMAIN_ID, domain);
        row.set(GameDomainModel.BACKEND_INSTANCE_ID, backend);
        row.set(GameDomainModel.PROXY_INSTANCE_ID, proxy);
        row.set(GameDomainModel.ENABLED, true);
        return row;
    }

    private static Row generatedRow(int mappingId, String type) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GameDomains.SOURCE))
            .and(DnsRecordModel.GENERATED_FOR_MODEL.eq(GameDomainModel.MODEL_ID.toString()))
            .and(DnsRecordModel.GENERATED_FOR_ID.eq(mappingId))
            .and(DnsRecordModel.TYPE.eq(type))
            .first();
    }

    private static Row configRow(int instanceId) {
        return Models.get(InstanceFileModel.class).find()
            .where(InstanceFileModel.INSTANCE_ID.eq(instanceId))
            .and(InstanceFileModel.CONTAINER_PATH.eq(CONFIG_PATH))
            .first();
    }

    private static AccessContext tenant() {
        return contextFor(new UserPrincipal(tenantId, "Game integrity tenant"));
    }
}
