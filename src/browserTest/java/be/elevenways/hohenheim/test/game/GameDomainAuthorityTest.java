package be.elevenways.hohenheim.test.game;

import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.hohenheim.server.HohenheimDatabase;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.game.GameTemplateSeeder;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.hohenheim.server.instance.OwnedFileParts;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.instance.TestWorkloads;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static be.elevenways.hohenheim.test.TestAccessContexts.contextFor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The game-domains security core and its materialization, driven straight at the write
 * funnel: authority over BOTH records, generated DNS rows that are attributed, self-scoped
 * and immutable to everyone else, the proxy's config file that stays the operator's with
 * Hohenheim's tables written into it, and cleanup that removes only its own output.
 *
 * AIDEV-NOTE: the mapping's life (authorize, materialize, reconcile the address records,
 * clean up) is ONE journey: its phases used to be four @Order'ed tests handing the mapping
 * id to each other through a static field, so running any later one alone failed and one
 * failure cascaded. The two remaining tests only READ the class fixture.
 */
class GameDomainAuthorityTest extends HohenheimHttpTestBase {

    private static final String HOST = "play.gamedomain.test";
    private static final String ZONE = "gamedomain.test";
    private static final String PROXY_SECRET = "fixture-forwarding-secret-value";

    /** Where the proxy keeps its velocity.toml: its data volume at /data, as the Velocity package names it. */
    private static final String CONFIG_PATH = "/data/velocity.toml";

    /** The variable the backend's own package takes the proxy's secret in. */
    private static final String BACKEND_SECRET = "VELOCITY_FORWARDING_SECRET";

    /** The backend's own package: a Paper server taking the proxy's secret in its variable. */
    private static final String PAPER_PACKAGE = """
        {"v": 1, "name": "Paper behind Velocity", "proxy_secret": [
          {"variable": "VELOCITY_FORWARDING_SECRET", "label": "Paper reads it from config/paper-global.yml."}]}
        """;

    private static int siteId;
    private static int domainId;
    private static int backendId;
    private static int secondBackendId;
    private static int proxyId;
    private static UUID tenantInstancesId;
    private static UUID tenantDomainId;
    private static int zoneId;

    @BeforeAll
    static void fixtures() {
        var sites = Models.get(SiteModel.class);
        Row site = sites.createEmptyRow();
        site.set(SiteModel.NAME, "Game site");
        site.set(SiteModel.SLUG, "game-site");
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        sites.save(site);
        siteId = site.get(SiteModel.ID);

        var domains = Models.get(SiteDomainModel.class);
        Row domain = domains.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, siteId);
        domain.set(SiteDomainModel.HOSTNAME, HOST);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domains.save(domain);
        domainId = domain.get(SiteDomainModel.ID);

        backendId = instance("game-backend", Map.of("image", "alpine", "tag", "latest", "game_package", PAPER_PACKAGE));
        secondBackendId = instance("game-backend-2");
        // A proxy made from the Velocity starter: its package, its data volume, the velocity.toml and the
        // forwarding.secret the template ships, the secret rendered from its own variable.
        proxyId = instance("game-proxy", Map.of("image", "alpine", "tag", "latest",
            "game_package", GameTemplateSeeder.VELOCITY_PACKAGE));
        TestWorkloads.declareVolumes(proxyId, Map.of("data", "/data"));
        for (Map.Entry<String, String> shipped : Map.of(CONFIG_PATH, GameTemplateSeeder.VELOCITY_CONFIG,
                "/data/forwarding.secret", "{{FORWARDING_SECRET}}").entrySet()) {
            Row file = Models.get(InstanceFileModel.class).createEmptyRow();
            file.set(InstanceFileModel.INSTANCE_ID, proxyId);
            file.set(InstanceFileModel.CONTAINER_PATH, shipped.getKey());
            file.set(InstanceFileModel.MODE, "0644");
            file.set(InstanceFileModel.CONTENT, shipped.getValue());
            Models.get(InstanceFileModel.class).save(file);
        }

        tenantInstancesId = ApiSupport.user("tenant-instances@gamedomain.test");
        tenantDomainId = ApiSupport.user("tenant-domain@gamedomain.test");

        RecordGrants.grant(GrantSubjectType.USER, tenantInstancesId, InstanceModel.MODEL_ID, backendId,
            HohenheimCapabilities.MANAGE, true);
        RecordGrants.grant(GrantSubjectType.USER, tenantInstancesId, InstanceModel.MODEL_ID, secondBackendId,
            HohenheimCapabilities.MANAGE, true);
        RecordGrants.grant(GrantSubjectType.USER, tenantInstancesId, InstanceModel.MODEL_ID, proxyId,
            HohenheimCapabilities.MANAGE, true);
        RecordGrants.grant(GrantSubjectType.USER, tenantDomainId, SiteModel.MODEL_ID, siteId,
            HohenheimCapabilities.MANAGE, true);

        var zones = Models.get(DnsZoneModel.class);
        Row zone = zones.createEmptyRow();
        zone.set(DnsZoneModel.ORIGIN, ZONE);
        zone.set(DnsZoneModel.ENABLED, true);
        zone.set(DnsZoneModel.DEFAULT_TTL, 3600);
        zone.set(DnsZoneModel.NEGATIVE_TTL, 300);
        zone.set(DnsZoneModel.SOA_REFRESH, 7200);
        zone.set(DnsZoneModel.SOA_RETRY, 3600);
        zone.set(DnsZoneModel.SOA_EXPIRE, 1209600);
        zones.save(zone);
        zoneId = zone.get(DnsZoneModel.ID);
        DnsZoneStore.INSTANCE.reload();

        // The proxy's forwarding secret (what a Velocity template's secret variable
        // mints in production).
        var variables = Models.get(InstanceVariableModel.class);
        Row secret = variables.createEmptyRow();
        secret.set(InstanceVariableModel.INSTANCE_ID, proxyId);
        secret.set(InstanceVariableModel.KEY, "FORWARDING_SECRET");
        secret.set(InstanceVariableModel.KIND, InstanceVariableModel.KIND_SECRET);
        secret.set(InstanceVariableModel.SECRET_VALUE, PROXY_SECRET);
        variables.save(secret);

        // The proxy's PUBLIC pre-allocated port (what a public-exposure deploy claims
        // BEFORE create). DNS generation deliberately rides ONLY a public claim: a
        // loopback port would make every generated row a dangling pointer.
        PortLedger.claimPreallocated(HostModel.canonicalHostId(null), "", 25599,
            "tcp", InstanceModel.MODEL_ID, proxyId, "game-domain-test");
    }

    private static int instance(String name) {
        return instance(name, Map.of("image", "alpine", "tag", "latest"));
    }

    private static int instance(String name, Map<String, Object> settings) {
        var model = Models.get(InstanceModel.class);
        Row row = model.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        row.set(InstanceModel.SETTINGS, settings);
        model.save(row);
        return row.get(InstanceModel.ID);
    }

    private static Row mappingRow(int domain, int backend, int proxy) {
        Row row = Models.get(GameDomainModel.class).createEmptyRow();
        row.set(GameDomainModel.SITE_DOMAIN_ID, domain);
        row.set(GameDomainModel.BACKEND_INSTANCE_ID, backend);
        row.set(GameDomainModel.PROXY_INSTANCE_ID, proxy);
        row.set(GameDomainModel.ENABLED, true);
        return row;
    }

    /** @return the proxy file's line for one backend on its default port */
    private static String serverLine(String name, int backendId) {
        return name + " = \"" + ControllerScope.handle(ControllerScope.KIND_INSTANCE, backendId) + ":25565\"";
    }

    private static long mappingCount() {
        return Models.get(GameDomainModel.class).find().count();
    }

    private static Row proxyFileRow() {
        return Models.get(InstanceFileModel.class).find()
            .where(InstanceFileModel.INSTANCE_ID.eq(proxyId))
            .and(InstanceFileModel.CONTAINER_PATH.eq(CONFIG_PATH))
            .first();
    }

    private static Row generatedSrvRow() {
        return generatedRow(DnsRecordModel.TYPE_SRV);
    }

    private static Row generatedRow(String type) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GameDomains.SOURCE))
            .and(DnsRecordModel.GENERATED_FOR_MODEL.eq(GameDomainModel.MODEL_ID.toString()))
            .and(DnsRecordModel.TYPE.eq(type))
            .first();
    }

    @Test
    void aGameMappingIsAuthorizedMaterializedReconciledAndCleanedUp() {
        // 1. Authority over BOTH records is required, and a refusal creates nothing.
        int mappingId = authorityOverBothRecordsIsRequiredAndARefusalCreatesNothing();
        // 2. The accepted mapping materializes the proxy file's tables, attributed immutable DNS and the secret.
        materializationWritesTheProxyFileDnsAndSecret(mappingId);
        // 3. Its A/AAAA rows ride the server's declared address and nothing else.
        aRecordsRideTheHostAddressAuthorityAndOnlyIt(mappingId);
        // 4. Deleting it (and its domain row) removes exactly its own output.
        cleanupRemovesOnlyItsOwnOutput(mappingId);
    }

    /** @return the created mapping's id */
    private int authorityOverBothRecordsIsRequiredAndARefusalCreatesNothing() {
        // 1. A principal with manage on BOTH instances but NOT the domain's site is
        //    refused, and the mapping does NOT exist afterwards.
        AccessContext instancesOnly = contextFor(
            new UserPrincipal(tenantInstancesId, "Tenant Instances"));
        Row deniedDomain = mappingRow(domainId, backendId, proxyId);
        Throwable refusedDomain = catchThrowable(() -> GameDomains.applyAuthorized(instancesOnly, deniedDomain));
        assertThat(refusedDomain)
            .as("step 1: instance authority alone must not create a mapping")
            .isInstanceOf(Violations.class);
        assertThat(deniedDomain.get(GameDomainModel.ID))
            .as("step 1: domain authority is refused before an insert assigns a key").isNull();
        assertThat(mappingCount())
            .as("step 1: the refused mapping was NOT created")
            .isZero();

        // 2. A principal with manage on the domain's site but NOT the instances is
        //    refused the same way.
        AccessContext domainOnly = contextFor(
            new UserPrincipal(tenantDomainId, "Tenant Domain"));
        Row deniedInstance = mappingRow(domainId, backendId, proxyId);
        Throwable refusedInstance = catchThrowable(() -> GameDomains.applyAuthorized(domainOnly, deniedInstance));
        assertThat(refusedInstance)
            .as("step 2: domain authority alone must not create a mapping")
            .isInstanceOf(Violations.class);
        assertThat(deniedInstance.get(GameDomainModel.ID))
            .as("step 2: instance authority is refused before an insert assigns a key").isNull();
        assertThat(mappingCount())
            .as("step 2: the refused mapping was NOT created")
            .isZero();

        // 3. Granting the SAME principal the missing site authority makes the identical
        //    call succeed -- the refusal above was the authority check and nothing else.
        RecordGrants.grant(GrantSubjectType.USER, tenantInstancesId, SiteModel.MODEL_ID, siteId,
            HohenheimCapabilities.MANAGE, true);
        Row mapping = GameDomains.applyAuthorized(instancesOnly,
            mappingRow(domainId, backendId, proxyId));
        assertThat(mappingCount())
            .as("step 3: with authority over BOTH records the mapping is created")
            .isEqualTo(1);
        return mapping.get(GameDomainModel.ID);
    }

    private void materializationWritesTheProxyFileDnsAndSecret(int mappingId) {
        // 1. The proxy's velocity.toml row is the OPERATOR's: no attribution, the file its template shipped with
        //    Hohenheim's servers and forced hosts written in, and never the forwarding secret.
        Row file = proxyFileRow();
        assertThat(file).as("step 1: the proxy file exists").isNotNull();
        assertThat((String) file.get(InstanceFileModel.GENERATED_BY))
            .as("step 1: the proxy file carries no generated attribution").isNull();
        String content = file.get(InstanceFileModel.CONTENT);
        String server = serverLine("game-backend", backendId);
        assertThat(content)
            .as("step 1: the backend joined under its app's name, the hostname forced onto it")
            .contains("[servers]\n" + server + "\ntry = [\"game-backend\"]\n")
            .contains("[forced-hosts]\n\"" + HOST + "\" = [\"game-backend\"]\n")
            .contains("motd = \"A hohenheim-managed Velocity proxy\"")
            .contains("forwarding-secret-file = \"forwarding.secret\"")
            .doesNotContain(PROXY_SECRET);

        // 2. The generated SRV row exists, attributed to the MAPPING, with the proxy's
        //    PUBLIC pre-allocated port and the hostname as target.
        Row srv = generatedSrvRow();
        assertThat(srv).as("step 2: the generated SRV row exists").isNotNull();
        assertThat((String) srv.get(DnsRecordModel.NAME))
            .as("step 2: the owner name is the minecraft SRV of the mapped host")
            .isEqualTo("_minecraft._tcp.play");
        assertThat(DnsRecordModel.portOf(srv))
            .as("step 2: the SRV port is the proxy's PUBLIC pre-allocated port")
            .isEqualTo(25599);
        assertThat((String) srv.get(DnsRecordModel.VALUE))
            .as("step 2: the SRV target is the mapped hostname").isEqualTo(HOST);
        assertThat((Integer) srv.get(DnsRecordModel.GENERATED_FOR_ID))
            .as("step 2: the SRV row is attributed to the mapping").isEqualTo(mappingId);
        assertThat((Integer) srv.get(DnsRecordModel.ZONE_ID))
            .as("step 2: the SRV row lives in the hostname's zone").isEqualTo(zoneId);

        // 3. The forwarding secret the proxy's file names was handed to the backend as an ENCRYPTED variable, the one
        //    its package declares: the model read decrypts it to the proxy's value, the raw column is a zenc$
        //    envelope that never contains the plaintext.
        assertThat(new InstanceVariables().valuesFor(backendId)
            .get(BACKEND_SECRET))
            .as("step 3: the backend received the proxy's forwarding secret")
            .isEqualTo(PROXY_SECRET);
        var raw = HohenheimDatabase.datasource().rawQuery(
            "SELECT secret_value AS c FROM instance_variables WHERE instance_id = "
                + backendId + " AND key = '" + BACKEND_SECRET + "'");
        String envelope = String.valueOf(raw.get(0).get("c"));
        assertThat(envelope)
            .as("step 3: the handed-off secret is CIPHERTEXT at rest")
            .startsWith("zenc$")
            .doesNotContain(PROXY_SECRET);

        // 4. The operator edits the proxy file: their settings are kept as written, and Hohenheim's tables are
        //    written again on that same save, so an edit never drops the servers. A generated SRV row stays
        //    read-only.
        Row fileEdit = proxyFileRow();
        fileEdit.set(InstanceFileModel.CONTENT, "# mine\nmotd = \"Operator motd\"\n\n[servers]\nstale = \"x:1\"\n");
        Models.get(InstanceFileModel.class).save(fileEdit);
        assertThat((String) proxyFileRow().get(InstanceFileModel.CONTENT))
            .as("step 4: the operator's lines kept, his own server among them, Hohenheim's servers written again")
            .isEqualTo("# mine\nmotd = \"Operator motd\"\n\n[servers]\nstale = \"x:1\"\n" + server
                + "\ntry = [\"game-backend\"]\n\n[forced-hosts]\n\"" + HOST + "\" = [\"game-backend\"]\n");
        Row srvEdit = generatedSrvRow();
        srvEdit.set(DnsRecordModel.DATA,
            DnsRecordModel.dataFor(DnsRecordModel.TYPE_SRV, 0, 5, 1));
        Throwable srvRefused = catchThrowable(
            () -> Models.get(DnsRecordModel.class).save(srvEdit));
        assertThat(srvRefused)
            .as("step 4: editing the generated SRV row is refused")
            .isInstanceOf(Violations.class);

        // 5. Materialization on CHANGE: pointing the mapping at the second backend re-renders the config (the host
        //    forced onto the new backend, the old one still on the proxy, a backend in its own right) and keeps ONE
        //    SRV row.
        AccessContext actor = contextFor(
            new UserPrincipal(tenantInstancesId, "Tenant Instances"));
        Row change = Models.get(GameDomainModel.class).findById(mappingId);
        change.set(GameDomainModel.BACKEND_INSTANCE_ID, secondBackendId);
        GameDomains.applyAuthorized(actor, change);
        String changed = proxyFileRow().get(InstanceFileModel.CONTENT);
        assertThat(changed)
            .as("step 5: the re-rendered config aims the host at the NEW backend, the operator's lines kept")
            .isEqualTo("# mine\nmotd = \"Operator motd\"\n\n[servers]\nstale = \"x:1\"\n" + server + "\n"
                + serverLine("game-backend-2", secondBackendId) + "\ntry = [\"game-backend\", \"game-backend-2\"]\n\n"
                + "[forced-hosts]\n\"" + HOST + "\" = [\"game-backend-2\"]\n");
        assertThat(String.valueOf(RecordedChanges.of(Models.get(InstanceFileModel.class),
                proxyFileRow().get(InstanceFileModel.ID))))
            .as("step 5: the file's recorded changes never carry the forwarding secret")
            .doesNotContain(PROXY_SECRET);
        assertThat(Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GameDomains.SOURCE)).count())
            .as("step 5: reconciliation keeps exactly one generated SRV row")
            .isEqualTo(1);
    }

    private void aRecordsRideTheHostAddressAuthorityAndOnlyIt(int mappingId) {
        var records = Models.get(DnsRecordModel.class);
        var servers = Models.get(HostModel.class);
        int serverId = HostModel.canonicalHostId(null);

        // 1. No address declared: the SRV exists (public port), NO A/AAAA is generated
        //    -- an A record pointing at an address nothing declared would be the
        //    reports-success shape by name.
        assertThat(generatedRow(DnsRecordModel.TYPE_A))
            .as("step 1: no A row without a declared host address")
            .isNull();

        // 2. A hand-authored A row at the SAME owner name, BEFORE any generation: the
        //    reconciler must never adopt or delete it.
        Row handAuthored = records.createEmptyRow();
        handAuthored.set(DnsRecordModel.ZONE_ID, zoneId);
        handAuthored.set(DnsRecordModel.NAME, "play");
        handAuthored.set(DnsRecordModel.TYPE, DnsRecordModel.TYPE_A);
        handAuthored.set(DnsRecordModel.VALUE, "192.0.2.200");
        handAuthored.set(DnsRecordModel.ENABLED, true);
        records.save(handAuthored);
        int handAuthoredId = handAuthored.get(DnsRecordModel.ID);

        // 3. An invalid declared address is REFUSED on the model funnel itself.
        Row server = servers.findById(serverId);
        server.set(HostModel.PUBLIC_IPV4, "not-an-address");
        Throwable invalid = catchThrowable(() -> servers.save(server));
        assertThat(invalid)
            .as("step 3: a non-literal host address is refused")
            .isInstanceOf(Violations.class);

        // 4. Declaring real addresses generates the A and AAAA rows: attributed to the
        //    mapping, owner name = the mapped host, values = the DECLARED addresses.
        Row declare = servers.findById(serverId);
        declare.set(HostModel.PUBLIC_IPV4, "192.0.2.10");
        declare.set(HostModel.PUBLIC_IPV6, "2001:db8::10");
        servers.save(declare);
        Row a = generatedRow(DnsRecordModel.TYPE_A);
        assertThat(a).as("step 4: the generated A row exists").isNotNull();
        assertThat((String) a.get(DnsRecordModel.NAME))
            .as("step 4: the A row's owner name is the mapped host").isEqualTo("play");
        assertThat((String) a.get(DnsRecordModel.VALUE))
            .as("step 4: the A value is the DECLARED public IPv4")
            .isEqualTo("192.0.2.10");
        assertThat((Integer) a.get(DnsRecordModel.GENERATED_FOR_ID))
            .as("step 4: the A row is attributed to the mapping").isEqualTo(mappingId);
        Row aaaa = generatedRow(DnsRecordModel.TYPE_AAAA);
        assertThat(aaaa).as("step 4: the generated AAAA row exists").isNotNull();
        assertThat((String) aaaa.get(DnsRecordModel.VALUE))
            .as("step 4: the AAAA value is the DECLARED public IPv6").isEqualTo("2001:db8::10");

        // 5. The host's address CHANGES: the generated value moves with the declaration
        //    (a stale A record is a dangling pointer); the hand-authored row is
        //    untouched either way.
        Row move = servers.findById(serverId);
        move.set(HostModel.PUBLIC_IPV4, "192.0.2.20");
        servers.save(move);
        assertThat((String) generatedRow(DnsRecordModel.TYPE_A).get(DnsRecordModel.VALUE))
            .as("step 5: the generated A row moved with the host address")
            .isEqualTo("192.0.2.20");
        assertThat((String) records.findById(handAuthoredId).get(DnsRecordModel.VALUE))
            .as("step 5: the hand-authored A row at the same name was never adopted")
            .isEqualTo("192.0.2.200");

        // 6. The DNS gate is the PUBLIC claim: swap the proxy's public claim for a
        //    loopback one and every generated DNS row comes down -- SRV included --
        //    because nothing outside this host could reach what they point at.
        PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, proxyId);
        PortLedger.recordObserved(serverId, "127.0.0.1", 25599, "tcp",
            InstanceModel.MODEL_ID, proxyId, "game-domain-test");
        GameDomains.afterHostAddressChange(serverId);
        assertThat(generatedSrvRow())
            .as("step 6: a loopback-published proxy generates NO SRV row")
            .isNull();
        assertThat(generatedRow(DnsRecordModel.TYPE_A))
            .as("step 6: a loopback-published proxy generates NO A row")
            .isNull();
        assertThat(records.findById(handAuthoredId))
            .as("step 6: the hand-authored row survives the takedown")
            .isNotNull();

        // 7. Restore the public claim, clear the declared addresses: the SRV returns,
        //    the A/AAAA stay down (no address authority), the hand row still stands.
        PortLedger.releaseOwnerFully(InstanceModel.MODEL_ID, proxyId);
        PortLedger.claimPreallocated(serverId, "", 25599, "tcp",
            InstanceModel.MODEL_ID, proxyId, "game-domain-test");
        Row clear = servers.findById(serverId);
        clear.set(HostModel.PUBLIC_IPV4, null);
        clear.set(HostModel.PUBLIC_IPV6, null);
        servers.save(clear);
        assertThat(generatedSrvRow())
            .as("step 7: the SRV row returns with the public claim")
            .isNotNull();
        assertThat(generatedRow(DnsRecordModel.TYPE_A))
            .as("step 7: clearing the declared address takes the A row down")
            .isNull();
        assertThat(generatedRow(DnsRecordModel.TYPE_AAAA))
            .as("step 7: clearing the declared address takes the AAAA row down")
            .isNull();
        records.delete(handAuthoredId);
    }

    /** The admin surface renders: list page and create form answer 200 for the admin. */
    @Test
    void adminResourceRenders() throws Exception {
        for (String path : new String[] {"/admin/game-domains", "/admin/game-domains/new"}) {
            assertThat(adminGet(path).statusCode())
                .as("admin page " + path + " renders")
                .isEqualTo(200);
        }
    }

    /**
     * A game mapping MINTS no hostname: it binds to an existing exact site_domain row, so
     * the released-claim quarantine judges it once, on that row's own write. Driven because
     * "structurally guarded by the same write hook" is a claim, not a verification.
     */
    @Test
    void aGameMappingCannotIntroduceAHostnameAndInheritsTheDomainRowsQuarantine() {
        Integer savedWindow = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Security.RELEASE_QUARANTINE_DAYS);
        try {
            aGameMappingInheritsTheDomainRowsQuarantine();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(
                HohenheimSettings.Security.RELEASE_QUARANTINE_DAYS, savedWindow);
        }
    }

    private void aGameMappingInheritsTheDomainRowsQuarantine() {
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.RELEASE_QUARANTINE_DAYS, 30);
        String released = "arena.gamedomain.test";
        var domains = Models.get(SiteDomainModel.class);
        var sites = Models.get(SiteModel.class);

        // 1. A TENANT-owned site serves the hostname and then abandons the row.
        Row victimSite = sites.createEmptyRow();
        victimSite.set(SiteModel.NAME, "Arena site");
        victimSite.set(SiteModel.SLUG, "arena-site");
        victimSite.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        victimSite.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        victimSite.set(SiteModel.STATUS, "active");
        victimSite.set(SiteModel.ENABLED, true);
        sites.save(victimSite);
        int victimSiteId = victimSite.get(SiteModel.ID);
        UUID arenaTenant = ApiSupport.user("tenant-arena@gamedomain.test");
        RecordGrants.grant(GrantSubjectType.USER, arenaTenant, SiteModel.MODEL_ID, victimSiteId,
            HohenheimCapabilities.MANAGE, true);
        Row victimDomain = domains.createEmptyRow();
        victimDomain.set(SiteDomainModel.SITE_ID, victimSiteId);
        victimDomain.set(SiteDomainModel.HOSTNAME, released);
        victimDomain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domains.save(victimDomain);
        domains.delete(victimDomain.get(SiteDomainModel.ID));
        Row ledgered = Models.get(ReleasedRouteClaimModel.class).find()
            .where(ReleasedRouteClaimModel.HOSTNAME.eq(released)).first();
        assertThat(ledgered).as("step 1: abandoning the domain row is ledgered").isNotNull();
        assertThat((String) ledgered.get(ReleasedRouteClaimModel.FORMER_SUBJECTS))
            .as("step 1: under the TENANT, not an empty operator set")
            .isEqualTo(new SubjectTag(GrantSubjectType.USER, arenaTenant).token());

        // 2. The game tier owns no hostname of its own: a mapping can only point at a
        //    site_domain row, and pointing at one that does not exist is refused by name.
        Row danglingMapping = mappingRow(999_999, backendId, proxyId);
        AccessContext actor = contextFor(
            new UserPrincipal(tenantInstancesId, "Tenant Instances"));
        assertThat(catchThrowable(() -> GameDomains.applyAuthorized(actor, danglingMapping)))
            .as("step 2: a mapping cannot conjure the hostname it serves")
            .isInstanceOf(Violations.class);

        // 3. So the ONLY way to serve the released hostname through the game tier is to
        //    create the site_domain row first -- and the quarantine refuses that.
        Row seize = domains.createEmptyRow();
        seize.set(SiteDomainModel.SITE_ID, siteId);
        seize.set(SiteDomainModel.HOSTNAME, released);
        seize.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        assertThat(catchThrowable(() -> domains.save(seize)))
            .as("step 3: another owner's site cannot re-claim the released game hostname")
            .isInstanceOf(Violations.class);
        assertThat(domains.find().where(SiteDomainModel.HOSTNAME.eq(released)).all())
            .as("step 3: and no domain row for it exists to hang a mapping on").isEmpty();
    }

    private void cleanupRemovesOnlyItsOwnOutput(int mappingId) {
        // 1. A hand-authored SRV row beside the generated one (same zone, own name).
        var records = Models.get(DnsRecordModel.class);
        Row foreign = records.createEmptyRow();
        foreign.set(DnsRecordModel.ZONE_ID, zoneId);
        foreign.set(DnsRecordModel.NAME, "_minecraft._tcp.manual");
        foreign.set(DnsRecordModel.TYPE, DnsRecordModel.TYPE_SRV);
        foreign.set(DnsRecordModel.DATA,
            DnsRecordModel.dataFor(DnsRecordModel.TYPE_SRV, 0, 0, 25565));
        foreign.set(DnsRecordModel.VALUE, "manual." + ZONE);
        foreign.set(DnsRecordModel.ENABLED, true);
        records.save(foreign);
        int foreignId = foreign.get(DnsRecordModel.ID);

        // 2. Deleting the mapping removes the generated SRV row -- and ONLY it: the hand-authored row survives, and
        //    the proxy file stays the operator's, Hohenheim's tables emptied.
        AccessContext actor = contextFor(
            new UserPrincipal(tenantInstancesId, "Tenant Instances"));
        GameDomains.deleteAuthorized(actor, mappingId);
        assertThat(mappingCount()).as("step 2: the mapping is gone").isZero();
        assertThat((String) proxyFileRow().get(InstanceFileModel.CONTENT))
            .as("step 2: the operator's file stays, its backends still in it and no forced host left")
            .isEqualTo("# mine\nmotd = \"Operator motd\"\n\n[servers]\nstale = \"x:1\"\n"
                + serverLine("game-backend", backendId) + "\n"
                + serverLine("game-backend-2", secondBackendId) + "\ntry = [\"game-backend\", \"game-backend-2\"]\n\n"
                + "[forced-hosts]\n");
        for (Row backend : Models.get(GameProxyBackendModel.class).findByProxyId(proxyId)) {
            Models.get(GameProxyBackendModel.class).delete(backend);
        }
        assertThat((String) proxyFileRow().get(InstanceFileModel.CONTENT))
            .as("step 2: its backends removed, only the operator's own server is left in it")
            .isEqualTo("# mine\nmotd = \"Operator motd\"\n\n[servers]\nstale = \"x:1\"\ntry = []\n\n[forced-hosts]\n");
        assertThat(generatedSrvRow())
            .as("step 2: the generated SRV row died with the mapping")
            .isNull();
        assertThat(records.findById(foreignId))
            .as("step 2: the hand-authored SRV row was never adopted or deleted")
            .isNotNull();

        // 3. An owner's set Hohenheim cannot read is refused by its words, nothing stored. A file stored unreadable
        //    before that judgement (an older version's row) refuses the next mapping, naming nothing it would guess
        //    at, and nothing lands; a readable one set over it is taken as it is, Hohenheim's tables added to it.
        var files = Models.get(InstanceFileModel.class);
        String before = proxyFileRow().get(InstanceFileModel.CONTENT);
        Row broken = proxyFileRow();
        broken.set(InstanceFileModel.CONTENT, "motd = \"\"\"never closed\n");
        assertThat(catchThrowable(() -> files.save(broken)))
            .as("step 3: the owner's unreadable set is refused by its words")
            .isInstanceOfSatisfying(Violations.class, violations -> assertThat(violations.all())
                .anySatisfy(violation -> assertThat(violation.message().key())
                    .isEqualTo("config_file_part_unreadable")));
        assertThat((String) proxyFileRow().get(InstanceFileModel.CONTENT))
            .as("step 3: and nothing of it is stored").isEqualTo(before);
        Row unreadable = proxyFileRow();
        unreadable.set(InstanceFileModel.CONTENT, "motd = \"\"\"never closed\n");
        OwnedFileParts.byHohenheim(() -> files.save(unreadable));
        Throwable refused = catchThrowable(() -> GameDomains.applyAuthorized(actor,
            mappingRow(domainId, backendId, proxyId)));
        assertThat(refused)
            .as("step 3: an unreadable proxy file refuses the mapping")
            .isInstanceOf(Violations.class);
        assertThat(mappingCount())
            .as("step 3: the refused mapping was NOT created")
            .isZero();
        assertThat((String) proxyFileRow().get(InstanceFileModel.CONTENT))
            .as("step 3: the unreadable file is untouched")
            .isEqualTo("motd = \"\"\"never closed\n");
        Row readable = proxyFileRow();
        readable.set(InstanceFileModel.CONTENT, "# operator-authored velocity.toml\nmotd = \"Ours\"\n");
        files.save(readable);
        Row recreated = GameDomains.applyAuthorized(actor,
            mappingRow(domainId, backendId, proxyId));
        assertThat((String) proxyFileRow().get(InstanceFileModel.CONTENT))
            .as("step 3: the operator's file is taken as it is, the tables added")
            .isEqualTo("# operator-authored velocity.toml\nmotd = \"Ours\"\n\n[servers]\n"
                + serverLine("game-backend", backendId) + "\ntry = [\"game-backend\"]\n\n[forced-hosts]\n\"" + HOST
                + "\" = [\"game-backend\"]\n");

        // 4. The domain-row cascade: delete the DOMAIN row; the mapping and its generated DNS die with it, and the
        //    operator's file loses Hohenheim's lines only.
        Models.get(SiteDomainModel.class).find()
            .where(SiteDomainModel.ID.eq(domainId)).delete();
        assertThat(Models.get(GameDomainModel.class)
            .findById(recreated.get(GameDomainModel.ID)))
            .as("step 4: the mapping died with its domain row")
            .isNull();
        assertThat((String) proxyFileRow().get(InstanceFileModel.CONTENT))
            .as("step 4: the operator's lines stay, the forced host gone, the backend still on the proxy")
            .isEqualTo("# operator-authored velocity.toml\nmotd = \"Ours\"\n\n[servers]\n"
                + serverLine("game-backend", backendId) + "\ntry = [\"game-backend\"]\n\n[forced-hosts]\n");
        assertThat(generatedSrvRow())
            .as("step 4: the generated SRV row died with the mapping")
            .isNull();
        assertThat(records.findById(foreignId))
            .as("step 4: the hand-authored SRV row STILL survives every cascade")
            .isNotNull();
    }
}
