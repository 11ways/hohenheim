package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.dns.DnsRecordDto;
import be.elevenways.hohenheim.dns.DnsRecordListResponse;
import be.elevenways.hohenheim.model.DnsPeerModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.DnsZonePeerModel;
import be.elevenways.hohenheim.server.dns.DnsFederationKeys;
import be.elevenways.hohenheim.server.cms.DnsPeerParts;
import be.elevenways.hohenheim.server.cms.DnsZoneRecordsPage;
import be.elevenways.hohenheim.server.dns.DnsPeerApi;
import be.elevenways.hohenheim.server.dns.DnsPeerMirrors;
import be.elevenways.hohenheim.server.task.MirrorDnsPeers;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.test.support.EndpointConduit;
import be.elevenways.zenit.common.conduit.ConduitAttributes;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import java.util.LinkedHashMap;
import java.util.UUID;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.task.DefaultTaskContext;
import be.elevenways.zenit.common.task.TaskStatus;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.xbill.DNS.TSIG;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static be.elevenways.hohenheim.test.DnsFixtures.apiPeer;
import static be.elevenways.hohenheim.test.DnsFixtures.createZone;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Central DNS editing: the record API an owning instance exposes, and the
 * viewing instance's read-through + edit-forwarding on a secondary zone's
 * Records tab (against a scripted peer over real HTTP).
 */
class DnsCentralEditTest extends HohenheimTestBase {

    /** The admin's API key: a class-wide, read-only credential every API call here rides. */
    private static String apiKey;

    /** One recorded call on the scripted peer. */
    record StubCall(String method, String path, String authorization, String body) {}

    /**
     * A scripted peer serving https under a public-looking name ({@link OutboundFixture#routeTls}), recording every
     * call and answering from a settable script.
     */
    private static final class PeerStub implements AutoCloseable {
        private static final AtomicInteger NEXT = new AtomicInteger();
        final HttpsServer server;
        final OutboundTlsStub route;
        final List<StubCall> calls = new CopyOnWriteArrayList<>();
        volatile int status = 200;
        volatile String body = "{}";
        /** Answers for one path, over {@link #body}: a caller that asks two endpoints in one go. */
        final Map<String, String> bodies = new ConcurrentHashMap<>();
        private boolean answering = true;
        private boolean closed;

        PeerStub() throws Exception {
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            route = OutboundFixture.routeTls("peer-" + NEXT.incrementAndGet() + ".central.example.test",
                server.getAddress().getPort());
            server.setHttpsConfigurator(new HttpsConfigurator(route.serverContext()));
            server.createContext("/", exchange -> {
                String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                calls.add(new StubCall(exchange.getRequestMethod(),
                    exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders().getFirst("Authorization"),
                    requestBody));
                byte[] payload = bodies.getOrDefault(exchange.getRequestURI().getPath(), body)
                    .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, payload.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
            });
            server.start();
        }

        String baseUrl() {
            return "https://" + route.fixture().host() + ":" + server.getAddress().getPort();
        }

        /** The peer goes away while its name still routes here: a connection to it is refused at once. */
        synchronized void stopAnswering() {
            if (answering) {
                answering = false;
                server.stop(0);
            }
        }

        /** Idempotent: a journey may stop the peer on purpose before its own cleanup runs. */
        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                route.close();
                stopAnswering();
            }
        }
    }

    @BeforeAll
    static void mintApiKey() {
        Row user = Models.get(UserModel.class).find()
            .where(UserModel.EMAIL.eq("test@hohenheim.local")).first();
        apiKey = ApiKeyService.create(user.get(UserModel.ID), "dns-central-test",
            List.of("hohenheim.*"), null).plaintext();
    }

    // ------------------------------------------------------------------
    // The owner-side record API
    // ------------------------------------------------------------------

    /** Full record CRUD over the owner API, plus its refusals on secondary and unknown zones. */
    @Test
    void ownerSideRecordApiJourney() throws Exception {
        int ownedZoneId = createZone("owned.example", DnsZoneModel.ROLE_PRIMARY, null);

        // A session cookie must NOT be able to act on the csrf-exempt API route.
        var sessionAttempt = adminPostForm("/api/dns/zones/owned.example/records",
            "name=www&type=A&value=192.0.2.1");
        assertThat(sessionAttempt.statusCode()).isEqualTo(403);

        long serialBefore = zoneSerial(ownedZoneId);

        // Create.
        var created = apiPost("/api/dns/zones/owned.example/records",
            "name=www&type=A&value=192.0.2.1&ttl=300");
        assertThat(created.statusCode()).isEqualTo(200);
        int recordId = recordIdOf("owned.example", "www");
        assertThat(created.body()).isEqualTo("{\"id\":" + recordId + "}");
        assertThat(zoneSerial(ownedZoneId)).isGreaterThan(serialBefore);

        // List includes it, with its id.
        var list = apiGet("/api/dns/zones/owned.example/records");
        assertThat(list.statusCode()).isEqualTo(200);
        DnsRecordListResponse listed = Zenit.DRY.fromJson(list.body(), DnsRecordListResponse.class);
        assertThat(listed.zone()).isEqualTo("owned.example");
        assertThat(listed.records()).singleElement().satisfies(record -> {
            assertThat(record).isInstanceOf(DnsRecordDto.class);
            assertThat(record.id()).isEqualTo(recordId);
            assertThat(record.name()).isEqualTo("www");
            assertThat(record.value()).isEqualTo("192.0.2.1");
            assertThat(record.ttl()).isEqualTo(300);
        });
        assertThat(list.body()).contains("\"managed_by\":null");

        // Update only the value; the rest keeps its stored state.
        var updated = apiPost("/api/dns/zones/owned.example/records/" + recordId, "value=192.0.2.7");
        assertThat(updated.statusCode()).isEqualTo(200);
        assertThat(updated.body()).isEqualTo("{\"id\":" + recordId + "}");
        Row record = Models.get(DnsRecordModel.class).findById(recordId);
        assertThat((String) record.get(DnsRecordModel.VALUE)).isEqualTo("192.0.2.7");
        assertThat((String) record.get(DnsRecordModel.NAME)).isEqualTo("www");
        assertThat((Integer) record.get(DnsRecordModel.TTL)).isEqualTo(300);

        // Validation refusals answer 422 with the violation key.
        var invalid = apiPost("/api/dns/zones/owned.example/records", "name=bad&type=A&value=not-an-ip");
        assertThat(invalid.statusCode()).isEqualTo(422);
        assertThat(invalid.body()).contains("\"error\":\"validation\"");

        // Delete.
        var deleted = apiPost("/api/dns/zones/owned.example/records/" + recordId + "/delete", "");
        assertThat(deleted.statusCode()).isEqualTo(200);
        assertThat(deleted.body()).isEqualTo("{\"status\":\"deleted\"}");
        assertThat(Models.get(DnsRecordModel.class).findById(recordId)).isNull();

        // A forwarded ACME challenge claims machine ownership, and the claim is a CLOSED
        // vocabulary: the stamp is what keeps a zone-file import here from replacing the
        // very TXT the peer's CA is about to read, and a stranger token is refused outright.
        var stamped = apiPost("/api/dns/zones/owned.example/records",
            "name=_acme-challenge&type=TXT&value=forwarded-token&ttl=60&managed_by=acme");
        assertThat(stamped.statusCode()).as("the stamped create is accepted: " + stamped.body())
            .isEqualTo(200);
        int stampedId = recordIdOf("owned.example", "_acme-challenge");
        assertThat((String) Models.get(DnsRecordModel.class).findById(stampedId)
                .get(DnsRecordModel.MANAGED_BY))
            .as("the forwarded challenge is stamped machine-owned")
            .isEqualTo(DnsRecordModel.MANAGED_BY_ACME);

        var forged = apiPost("/api/dns/zones/owned.example/records",
            "name=forged&type=TXT&value=x&managed_by=totally-not-acme");
        assertThat(forged.statusCode()).as("an undeclared owner is refused").isEqualTo(422);
        assertThat(forged.body()).contains("\"field\":\"managed_by\"");
        assertThat(Models.get(DnsRecordModel.class).find()
                .where(DnsRecordModel.NAME.eq("forged")).first())
            .as("and nothing was written").isNull();

        apiPost("/api/dns/zones/owned.example/records/" + stampedId + "/delete", "");

        // Secondary zones are not writable through the API, unknown zones 404.
        int peerId = apiPeer("api-refusal-peer", null);
        createZone("replica.example", DnsZoneModel.ROLE_SECONDARY, peerId);

        var refused = apiPost("/api/dns/zones/replica.example/records", "name=www&type=A&value=192.0.2.1");
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(refused.body()).contains("not_primary");

        var unknown = apiGet("/api/dns/zones/nobody.example/records");
        assertThat(unknown.statusCode()).isEqualTo(404);
    }

    // ------------------------------------------------------------------
    // The viewing-side read-through + forwarding
    // ------------------------------------------------------------------

    /** The viewing instance reads through the owning peer, forwards edits, and degrades gracefully. */
    @Test
    void centralEditThroughTheOwningPeerJourney() throws Exception {
        try (PeerStub stub = new PeerStub()) {
            centralEditThroughTheOwningPeer(stub);
        }
    }

    private void centralEditThroughTheOwningPeer(PeerStub stub) throws Exception {
        int centralPeerId = apiPeer("central-peer", stub.baseUrl());
        int zoneId = createZone("central.example", DnsZoneModel.ROLE_SECONDARY, centralPeerId);

        stub.body = "{\"zone\":\"central.example\",\"serial\":9,\"records\":["
            + "{\"id\":5,\"name\":\"www\",\"type\":\"A\",\"ttl\":300,\"value\":\"198.51.100.9\",\"enabled\":true}]}";

        DnsPeerApi api = DnsPeerApi.forPeer(Models.get(DnsPeerModel.class).findById(centralPeerId));
        assertThat(api).isNotNull();
        assertThat(api.listRecords("central.example")).singleElement().satisfies(record -> {
            assertThat(record).isInstanceOf(DnsRecordDto.class);
            assertThat(record.id()).isEqualTo(5);
            assertThat(record.ttl()).isEqualTo(300);
        });

        var recordsTab = adminGet("/admin/dns-zones/" + zoneId + "/page/records");
        assertThat(recordsTab.statusCode()).isEqualTo(200);
        assertThat(recordsTab.body()).contains("198.51.100.9");
        assertThat(recordsTab.body()).contains("central-peer"); // the forwarded-edits banner names the owner

        StubCall listCall = stub.calls.get(stub.calls.size() - 1);
        assertThat(listCall.method()).isEqualTo("GET");
        assertThat(listCall.path()).isEqualTo("/api/dns/zones/central.example/records");
        assertThat(listCall.authorization()).isEqualTo("Bearer test-peer-key");

        var editPage = adminGet("/admin/dns-zones/" + zoneId + "/page/records?record=5");
        assertThat(editPage.statusCode()).isEqualTo(200);
        assertThat(editPage.body()).contains("name=\"record_id\" value=\"5\"")
            .contains("198.51.100.9");

        // Remote record edits are forwarded to the owner.
        stub.calls.clear();
        stub.status = 200;
        stub.body = "{\"id\":6}";
        var created = adminPostForm(remoteSubmit(zoneId), invocation()
            + "name=api&type=CNAME&value=owned.example.&ttl=&priority=&weight=&port=&enabled=true");
        assertThat(created.statusCode()).isEqualTo(302);
        assertThat(landingOf(created))
            .describedAs("the confirmation rides the session flash, so the URL stays clean")
            .doesNotContain("saved");
        var savedFlash = popFlash(created);
        assertThat(savedFlash).describedAs("the save stashes a confirmation flash").isNotNull();
        assertThat(savedFlash.message().key()).isEqualTo("edit_saved");

        StubCall createCall = stub.calls.get(stub.calls.size() - 1);
        assertThat(createCall.method()).isEqualTo("POST");
        assertThat(createCall.path()).isEqualTo("/api/dns/zones/central.example/records");
        assertThat(createCall.authorization()).isEqualTo("Bearer test-peer-key");
        assertThat(createCall.body()).contains("name=api").contains("type=CNAME")
            .contains("value=" + URLEncoder.encode("owned.example.", StandardCharsets.UTF_8));

        // Update and delete address the owner's record id.
        stub.calls.clear();
        var updated = adminPostForm(remoteSubmit(zoneId), invocation()
            + "record_id=6&name=api&type=CNAME&value=other.example.&enabled=true");
        assertThat(landingOf(updated)).doesNotContain("saved");
        assertThat(popFlash(updated)).isNotNull()
            .extracting(flash -> flash.message().key()).isEqualTo("edit_saved");
        assertThat(stub.calls.get(0).path()).isEqualTo("/api/dns/zones/central.example/records/6");

        stub.calls.clear();
        stub.body = "{\"status\":\"deleted\"}";
        var deleted = adminPostForm(remoteSubmit(zoneId), invocation() + "action=delete&record_id=6");
        assertThat(landingOf(deleted)).doesNotContain("saved");
        assertThat(popFlash(deleted)).isNotNull()
            .extracting(flash -> flash.message().key()).isEqualTo("edit_saved");
        assertThat(stub.calls.get(0).path()).isEqualTo("/api/dns/zones/central.example/records/6/delete");

        stub.body = "{\"records\":[{\"name\":\"missing-id\",\"type\":\"A\",\"value\":\"192.0.2.1\",\"enabled\":true}]}";
        DnsPeerApi staleApi = DnsPeerApi.forPeer(Models.get(DnsPeerModel.class)
            .findById(zonePeerId("central.example")));
        assertThatThrownBy(() -> staleApi.listRecords("central.example"))
            .isInstanceOf(DnsPeerApi.PeerApiException.class)
            .hasMessage("Unexpected response from peer");

        // The peer client maps create/update/delete validation refusals.
        DnsPeerApi refusalApi = DnsPeerApi.forPeer(Models.get(DnsPeerModel.class)
            .findById(zonePeerId("central.example")));
        assertThat(refusalApi).isNotNull();
        stub.status = 422;

        stub.body = validationRefusal("name", "create_refused", "Create refused");
        assertThatThrownBy(() -> refusalApi.createRecord("central.example", Map.of("name", "www")))
            .isInstanceOfSatisfying(DnsPeerApi.PeerApiException.class, refusal -> {
                assertThat(refusal.getViolationField()).isEqualTo("name");
                assertThat(refusal.getViolationKey()).isEqualTo("create_refused");
                assertThat(refusal.getMessage()).isEqualTo("Create refused");
            });

        stub.body = validationRefusal("value", "update_refused", "Update refused");
        assertThatThrownBy(() -> refusalApi.updateRecord("central.example", 5, Map.of("value", "bad")))
            .isInstanceOfSatisfying(DnsPeerApi.PeerApiException.class, refusal -> {
                assertThat(refusal.getViolationField()).isEqualTo("value");
                assertThat(refusal.getViolationKey()).isEqualTo("update_refused");
                assertThat(refusal.getMessage()).isEqualTo("Update refused");
            });

        stub.body = validationRefusal("id", "delete_refused", "Delete refused");
        assertThatThrownBy(() -> refusalApi.deleteRecord("central.example", 5))
            .isInstanceOfSatisfying(DnsPeerApi.PeerApiException.class, refusal -> {
                assertThat(refusal.getViolationField()).isEqualTo("id");
                assertThat(refusal.getViolationKey()).isEqualTo("delete_refused");
                assertThat(refusal.getMessage()).isEqualTo("Delete refused");
            });

        // An unknown local action is refused before any request reaches the owner; the refused form is drawn again on
        // the zone's records tab, which reads the owner's records to show them (a GET), and nothing else is sent.
        stub.calls.clear();
        String attempt = invocation();
        var unknownAction = adminPostForm(remoteSubmit(zoneId), attempt + "action=unsupported&record_id=6");
        assertThat(unknownAction.statusCode()).as("an unknown DNS action is a field refusal").isEqualTo(422);
        assertThat(unknownAction.body()).as("the DNS-owned refusal resolves locally")
                .contains("Unknown DNS record action");
        var missingId = adminPostForm(remoteSubmit(zoneId), attempt + "action=delete");
        assertThat(missingId.statusCode()).as("delete without an id cannot create a record").isEqualTo(422);
        assertThat(stub.calls).as("a refused action never reaches the peer, only the tab's read of its records")
            .allSatisfy(call -> assertThat(call.method()).isEqualTo("GET"));

        // The owner's validation refusal (by microcopy key) resolves locally.
        stub.calls.clear();
        stub.status = 422;
        stub.body = "{\"error\":\"validation\",\"field\":\"value\",\"key\":\"dns_record_duplicate\"}";
        var refused = adminPostForm(remoteSubmit(zoneId), attempt
            + "name=www&type=A&value=198.51.100.9&enabled=true");
        assertThat(stub.calls).as("the corrected invocation reaches the owner once")
            .filteredOn(call -> call.method().equals("POST")).hasSize(1);
        String location = landingOf(refused);
        assertThat(location)
            .describedAs("the refusal rides the session flash, never the URL")
            .doesNotContain("error=");
        // The violation KEY round-trips: both instances ship the same catalogs, so the
        // toast resolves in the reader's own locale rather than the peer's.
        assertThat(popFlash(refused)).isNotNull()
            .extracting(flash -> flash.message().key()).isEqualTo("dns_record_duplicate");

        // Neither a 2xx alone nor an answer about a different record confirms the edit.
        String delete = "action=delete&record_id=6";
        String create = "name=api&type=CNAME&value=owned.example.&enabled=true";
        unconfirmedEdit(stub, zoneId, delete, 500, "");
        unconfirmedEdit(stub, zoneId, delete, 200, "{\"status\":\"pending\"}");
        unconfirmedEdit(stub, zoneId, delete, 202, "{\"status\":\"deleted\"}");
        unconfirmedEdit(stub, zoneId, create, 200, "{");
        unconfirmedEdit(stub, zoneId, create, 200, "{\"id\":0}");
        unconfirmedEdit(stub, zoneId, "record_id=6&" + create, 200, "{\"id\":7}");

        // A read-only zone (trashed, or under a trashed record) still reads its owner's records, but offers no add,
        // no edit and no delete: the framework refuses its submit, and the tab says the same.
        stub.status = 200;
        stub.body = "{\"zone\":\"central.example\",\"serial\":10,\"records\":["
            + "{\"id\":5,\"name\":\"www\",\"type\":\"A\",\"ttl\":300,\"value\":\"198.51.100.9\",\"enabled\":true}]}";
        Map<String, Object> writable = renderRecordsTab(zoneId, false);
        assertThat(writable.get("editable")).as("a writable zone offers the owner's records for editing")
            .isEqualTo(true);
        Map<String, Object> readOnly = renderRecordsTab(zoneId, true);
        assertThat(readOnly.get("editable")).as("a read-only zone offers no remote edit").isEqualTo(false);
        assertThat((List<?>) readOnly.get("records")).as("but still lists the owner's records").hasSize(1);
        assertThat(readOnly.get("editRecord")).as("and opens no edit form").isNull();

        // An unreachable owner degrades the tab to the read-only replica view.
        stub.stopAnswering();
        var fallback = adminGet("/admin/dns-zones/" + zoneId + "/page/records");
        assertThat(fallback.statusCode()).isEqualTo(200);
        assertThat(fallback.body()).doesNotContain("add-remote-record-link");
    }

    /** The Records tab's render for the test administrator, with the host zone stamped read-only or not. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> renderRecordsTab(int zoneId, boolean hostReadOnly) {
        Row admin = Models.get(UserModel.class).find().where(UserModel.EMAIL.eq("test@hohenheim.local")).first();
        Conduit conduit = EndpointConduit.at("/admin/dns-zones/" + zoneId + "/page/records")
            .withAttribute(ConduitAttributes.PRINCIPAL, new UserPrincipal(admin.get(UserModel.ID), "Test Admin"))
            .withAttribute(ConduitAttributes.ANSWERING_ENDPOINT, CmsEndpoints.RECORD_SUBPAGE)
            .setParameter(CmsEndpoints.RESOURCE_PARAM, "dns-zones")
            .setParameter(CmsEndpoints.RESOURCE_ID_PARAM, String.valueOf(zoneId));
        conduit.setAttribute(RecordTab.RECORD_READ_ONLY, hostReadOnly);
        Row zone = Models.get(DnsZoneModel.class).findById(zoneId);
        return (Map<String, Object>) new DnsZoneRecordsPage().render(conduit, AccessContext.of(conduit), zone).get();
    }

    /**
     * The remote-record delete form confirms through the shell dialog (its
     * {@code use:CmsConfirm.destructive} directive) before forwarding to the owner.
     *
     * AIDEV-NOTE: counterfactual (pre-conversion): the form carried a DEAD data-confirm
     * attribute, so the first click forwarded the delete immediately -- the dialog
     * assertion fails and the cancel branch already finds the delete call on the stub.
     */
    @Test
    void remoteRecordDeleteConfirmsThroughTheShellDialog() throws Exception {
        try (PeerStub stub = new PeerStub()) {
            remoteRecordDeleteConfirms(stub);
        }
    }

    private void unconfirmedEdit(PeerStub stub, int zoneId, String fields, int status, String body) throws Exception {
        stub.calls.clear();
        stub.status = status;
        stub.body = body;
        String uncertain = invocation() + fields;
        for (int delivery = 1; delivery <= 2; delivery++) {
            assertThat(popFlash(adminPostForm(remoteSubmit(zoneId), uncertain)))
                .as("unconfirmed edit (%s %s), delivery %s", status, body, delivery).isNotNull()
                .extracting(flash -> flash.message().key()).isEqualTo(CmsMicrocopy.UNCONFIRMED.key());
        }
        assertThat(stub.calls).as("an unconfirmed edit is never sent again")
            .filteredOn(call -> call.method().equals("POST")).hasSize(1);
    }

    private void remoteRecordDeleteConfirms(PeerStub stub) throws Exception {
        int peerId = apiPeer("confirm-peer", stub.baseUrl());
        int zoneId = createZone("confirm.example", DnsZoneModel.ROLE_SECONDARY, peerId);

        stub.body = "{\"zone\":\"confirm.example\",\"serial\":3,\"records\":["
            + "{\"id\":7,\"name\":\"www\",\"type\":\"A\",\"ttl\":300,\"value\":\"198.51.100.7\",\"enabled\":true}]}";

        navigateToApp("/admin/dns-zones/" + zoneId + "/page/records");
        waitForHydration();

        String deleteButton = "form:has(input[name='action'][value='delete']) pl-button";
        waitForSelector(deleteButton);
        stub.calls.clear();
        // Every write the PAGE issues towards the forwarding route, in issue order.
        List<String> pagePosts = new CopyOnWriteArrayList<>();
        page.onRequest(request -> {
            if ("POST".equals(request.method()) && request.url().contains("/invoke/hohenheim.edit_remote_dns_record")) {
                pagePosts.add(request.url());
            }
        });

        // 1. Cancel closes the dialog.
        click(deleteButton);
        assertIsVisible(".pl-alertdialog-modal[data-open]", "step 1: delete opens the confirmation");
        click("[data-cms-confirm-cancel]");
        assertIsNotVisible(".pl-alertdialog-modal", "step 1: cancel closes it");

        // 2. Confirm forwards the delete to the owning peer.
        click(deleteButton);
        assertIsVisible(".pl-alertdialog-modal[data-open]", "step 2: delete opens the confirmation again");
        String deletePath = "/api/dns/zones/confirm.example/records/7/delete";
        stub.bodies.put(deletePath, "{\"status\":\"deleted\"}");
        click("[data-cms-confirm-ok]");
        page.waitForCondition(() -> stub.calls.stream()
            .anyMatch(call -> deletePath.equals(call.path())));

        // 3. Cancel forwarded nothing. AIDEV-NOTE: this used to sleep 400ms and assert an
        //    empty stub, which proves nothing. The proof is ORDER: one page issues its
        //    requests in the order its clicks queued them, so by the time the confirmed
        //    delete has reached the peer, any request the earlier cancel click had queued
        //    was issued BEFORE it. Exactly one page POST and exactly one forwarded delete
        //    therefore means the cancel sent nothing.
        assertThat(pagePosts)
            .as("step 3: the only write the page issued is the confirmed one").hasSize(1);
        assertThat(stub.calls.stream().filter(call -> deletePath.equals(call.path())).count())
            .as("step 3: and the owner received exactly one delete").isEqualTo(1);
    }

    /**
     * Transfer-key negotiation, both halves: this instance mints a shared TSIG key onto a
     * Hohenheim peer, and the endpoint it exposes installs a peer's key here.
     *
     * AIDEV-NOTE: the two halves are the SAME endpoint -- the client half calls
     * /api/dns/peer-key on the stub, the server half is this instance answering it. A
     * change that breaks the symmetry fails one of the two here.
     */
    @Test
    void transferKeyNegotiationJourney() throws Exception {
        try (PeerStub stub = new PeerStub()) {
            transferKeyNegotiation(stub);
        }
    }

    private void transferKeyNegotiation(PeerStub stub) throws Exception {
        int peerId = apiPeer("negotiate-peer", stub.baseUrl());
        DnsPeerModel peers = Models.get(DnsPeerModel.class);

        // 1. The key name is derived from both instance names, so the peer can be told
        //    exactly what to echo back.
        String localName = DnsFederationKeys.localName();
        String keyName = DnsFederationKeys.keyNameFor(localName, "negotiate-peer");
        assertThat(keyName).startsWith("xfer-");
        stub.status = 200;
        stub.body = "{\"status\":\"ok\",\"key_name\":\"" + keyName + "\",\"peer\":\"us\","
            + "\"transfer_host\":\"198.51.100.7\",\"transfer_port\":53,\"transfer_kept\":false}";

        var negotiated = adminPostForm("/admin/dns-peers/invoke/hohenheim.negotiate_transfer_key?ids="
                + peerId, confirmed(""));
        assertThat(negotiated.statusCode()).describedAs("the action runs").isIn(200, 302, 303);

        // 2. The peer was called on the symmetric endpoint, with the API key.
        StubCall call = stub.calls.get(stub.calls.size() - 1);
        assertThat(call.method()).isEqualTo("POST");
        assertThat(call.path()).isEqualTo("/api/dns/peer-key");
        assertThat(call.authorization()).isEqualTo("Bearer test-peer-key");
        assertThat(call.body()).contains("key_name=" + keyName)
            .contains("algorithm=hmac-sha256")
            .contains("peer=" + URLEncoder.encode(localName, StandardCharsets.UTF_8));
        // ...and it announces where the peer must transfer FROM, so the peer never has to
        // be told this instance's address by hand.
        assertThat(formValue(call.body(), "transfer_port"))
            .describedAs("the announcement carries our own DNS listen port")
            .isEqualTo(String.valueOf(DnsFederationKeys.localTransferPort()));

        // 3. Both sides hold the SAME material: what went over the wire is what was stored.
        String sentSecret = formValue(call.body(), "secret");
        Row stored = peers.findById(peerId);
        assertThat((String) stored.get(DnsPeerModel.TSIG_KEY_NAME)).isEqualTo(keyName);
        assertThat((String) stored.get(DnsPeerModel.TSIG_ALGORITHM)).isEqualTo("hmac-sha256");
        assertThat((String) stored.get(DnsPeerModel.TSIG_SECRET)).isEqualTo(sentSecret);
        // ...and it is usable TSIG material, not just a random string.
        assertThat(new TSIG(TSIG.HMAC_SHA256, keyName + ".", sentSecret)).isNotNull();

        // 4. Falsification -- a peer confirming a DIFFERENT key name stores nothing: the
        //    two sides would look each other up under names that never match.
        stub.body = "{\"status\":\"ok\",\"key_name\":\"xfer-somebody-else\",\"peer\":\"us\"}";
        adminPostForm("/admin/dns-peers/invoke/hohenheim.negotiate_transfer_key?ids=" + peerId, confirmed(""));
        assertThat((String) peers.findById(peerId).get(DnsPeerModel.TSIG_SECRET))
            .describedAs("a mismatched confirmation must not rotate the working key")
            .isEqualTo(sentSecret);

        // 5. Falsification -- a peer that refuses leaves the working key alone too.
        stub.status = 500;
        stub.body = "nope";
        adminPostForm("/admin/dns-peers/invoke/hohenheim.negotiate_transfer_key?ids=" + peerId, confirmed(""));
        assertThat((String) peers.findById(peerId).get(DnsPeerModel.TSIG_SECRET))
            .isEqualTo(sentSecret);

        // 6. The receiving half: a peer installs its key HERE over the same endpoint, and
        //    the row it creates carries the ANNOUNCED transfer endpoint -- without it this
        //    side could neither NOTIFY nor probe the secondary it just keyed.
        String incomingSecret = DnsFederationKeys.mintSecret();
        var installed = apiPost("/api/dns/peer-key",
            "peer=office&key_name=xfer-office-us&algorithm=hmac-sha256"
            + "&transfer_host=203.0.113.9&transfer_port=5353"
            + "&secret=" + URLEncoder.encode(incomingSecret, StandardCharsets.UTF_8));
        assertThat(installed.statusCode()).isEqualTo(200);
        assertThat(installed.body()).contains("xfer-office-us");
        assertThat(installed.body())
            .describedAs("the response names the endpoint it filed the caller under")
            .contains("203.0.113.9").contains("5353");
        Row incoming = peers.findByTsigKeyName("xfer-office-us");
        assertThat(incoming).isNotNull();
        assertThat((String) incoming.get(DnsPeerModel.TSIG_SECRET)).isEqualTo(incomingSecret);
        assertThat((String) incoming.get(DnsPeerModel.TRANSFER_HOST)).isEqualTo("203.0.113.9");
        assertThat((Integer) incoming.get(DnsPeerModel.TRANSFER_PORT)).isEqualTo(5353);
        assertThat(DnsPeerModel.typeOf(incoming))
            .describedAs("we hold no admin credentials for the caller")
            .isEqualTo(DnsPeerModel.TYPE_NAMESERVER);

        // 6b. An announcer that names no address (one behind NAT, whose own listen address
        //     is private) is filed under the address its connection arrived from.
        var natted = apiPost("/api/dns/peer-key",
            "peer=natted&key_name=xfer-natted-us&algorithm=hmac-sha256"
            + "&secret=" + URLEncoder.encode(DnsFederationKeys.mintSecret(), StandardCharsets.UTF_8));
        assertThat(natted.statusCode()).isEqualTo(200);
        assertThat((String) peers.findByTsigKeyName("xfer-natted-us").get(DnsPeerModel.TRANSFER_HOST))
            .describedAs("the connection peer is the honest fallback")
            .isIn("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");

        // 7. Re-negotiating rotates the SAME row rather than growing a second peer, and an
        //    announcement that disagrees with a filled endpoint is REPORTED, never applied:
        //    overwriting it would silently re-point a running transfer relationship.
        String rotated = DnsFederationKeys.mintSecret();
        var again = apiPost("/api/dns/peer-key",
            "peer=office&key_name=xfer-office-us&algorithm=hmac-sha256"
            + "&transfer_host=198.51.100.44&transfer_port=53"
            + "&secret=" + URLEncoder.encode(rotated, StandardCharsets.UTF_8));
        assertThat(again.statusCode()).isEqualTo(200);
        Row rotatedRow = peers.findByTsigKeyName("xfer-office-us");
        assertThat(rotatedRow.get(DnsPeerModel.ID)).isEqualTo(incoming.get(DnsPeerModel.ID));
        assertThat((String) rotatedRow.get(DnsPeerModel.TSIG_SECRET)).isEqualTo(rotated);
        assertThat((String) rotatedRow.get(DnsPeerModel.TRANSFER_HOST))
            .describedAs("an operator's transfer address is never overwritten")
            .isEqualTo("203.0.113.9");
        assertThat(again.body()).contains("203.0.113.9");
        assertThat(again.body())
            .describedAs("the disagreement is reported instead")
            .contains("\"transfer_kept\":true");

        // ...and an announcement that AGREES reports no disagreement at all.
        var agreeing = apiPost("/api/dns/peer-key",
            "peer=office&key_name=xfer-office-us&algorithm=hmac-sha256"
            + "&transfer_host=203.0.113.9&transfer_port=5353"
            + "&secret=" + URLEncoder.encode(DnsFederationKeys.mintSecret(), StandardCharsets.UTF_8));
        assertThat(agreeing.body()).contains("\"transfer_kept\":false");

        // 8. Falsification of the guards: unusable material and an unknown algorithm are
        //    refused before storage, and a session cookie can never plant a key at all.
        assertThat(apiPost("/api/dns/peer-key",
            "peer=bad&key_name=xfer-bad&algorithm=hmac-sha256&secret=not-base-64!!")
            .statusCode()).isEqualTo(422);
        assertThat(apiPost("/api/dns/peer-key",
            "peer=bad&key_name=xfer-bad&algorithm=rot13&secret="
            + URLEncoder.encode(DnsFederationKeys.mintSecret(), StandardCharsets.UTF_8))
            .statusCode()).isEqualTo(422);
        assertThat(adminPostForm("/api/dns/peer-key",
            "peer=bad&key_name=xfer-bad&algorithm=hmac-sha256&secret="
            + URLEncoder.encode(DnsFederationKeys.mintSecret(), StandardCharsets.UTF_8))
            .statusCode()).isEqualTo(403);
        assertThat(peers.findByTsigKeyName("xfer-bad"))
            .describedAs("no refused negotiation may leave a row behind").isNull();
    }

    /**
     * A peer that mirrors every zone, both halves: the endpoint this instance exposes keeps exactly the named zones as
     * secondaries of the peer holding the transfer key, and the sending half negotiates a key when it has none, links
     * every primary zone and tells the peer the full list, again whenever a mirroring peer or a zone changes.
     */
    @Test
    void mirrorAllZonesJourney() throws Exception {
        DnsPeerModel peers = Models.get(DnsPeerModel.class);
        DnsZoneModel zones = Models.get(DnsZoneModel.class);

        // 1. The receiving half: a primary that negotiated a key with this instance names four zones, signed with
        //    that key. Two are made secondaries pulling from it; one this instance holds as primary and one it
        //    replicates from another server are left alone and reported.
        String secret = DnsFederationKeys.mintSecret();
        Row primary = DnsFederationKeys.install("mirror-primary", "xfer-mirror-primary", DnsFederationKeys.ALGORITHM,
            secret, "203.0.113.20", 53).peer();
        int primaryId = primary.get(DnsPeerModel.ID);
        createZone("held.example", DnsZoneModel.ROLE_PRIMARY, null);
        int otherPeer = apiPeer("mirror-other", null);
        Row other = peers.findById(otherPeer);
        other.set(DnsPeerModel.TRANSFER_HOST, "198.51.100.30");
        peers.save(other);
        createZone("elsewhere.example", DnsZoneModel.ROLE_SECONDARY, otherPeer);
        long now = Now.instant().getEpochSecond();
        var adopted = apiPost("/api/dns/peer-mirror", mirrorBody("xfer-mirror-primary", secret, now,
            List.of("one.example", "two.example", "held.example", "elsewhere.example", "not a zone!")));
        assertThat(adopted.statusCode()).as("step 1: the mirror is accepted (%s)", adopted.body()).isEqualTo(200);
        assertThat(adopted.body()).as("step 1: two zones made; two zones and an invalid name left alone")
            .contains("\"created\":[\"one.example\",\"two.example\"]")
            .contains("\"conflicts\":[\"not a zone!\",\"held.example\",\"elsewhere.example\"]");
        Row one = zones.findByOrigin("one.example");
        assertThat(DnsZoneModel.roleOf(one)).as("step 1: a secondary zone").isEqualTo(DnsZoneModel.ROLE_SECONDARY);
        assertThat((Integer) one.get(DnsZoneModel.PRIMARY_PEER_ID)).as("step 1: pulling from the primary")
            .isEqualTo(primaryId);
        assertThat(DnsZoneModel.roleOf(zones.findByOrigin("held.example"))).as("step 1: our own zone stays ours")
            .isEqualTo(DnsZoneModel.ROLE_PRIMARY);
        assertThat((Integer) zones.findByOrigin("elsewhere.example").get(DnsZoneModel.PRIMARY_PEER_ID))
            .as("step 1: a zone replicated from elsewhere keeps its primary").isEqualTo(otherPeer);

        // 2. A zone the primary no longer names is removed; only that primary's mirrored zones ever are.
        var narrowed = apiPost("/api/dns/peer-mirror", mirrorBody("xfer-mirror-primary", secret, now,
            List.of("one.example")));
        assertThat(narrowed.body()).as("step 2: the dropped zone goes").contains("\"removed\":[\"two.example\"]");
        assertThat(zones.findByOrigin("two.example")).as("step 2: gone").isNull();
        assertThat(zones.findByOrigin("elsewhere.example")).as("step 2: another primary's zone stays").isNotNull();

        // 3. Falsification: an admin API key alone proves nothing. A key no peer here holds, the right key signed
        //    with another secret, a signature from long ago and a request without its list are all refused, and a
        //    session cookie cannot call it at all; none of them changes a zone.
        String elsewhere = DnsFederationKeys.mintSecret();
        for (String refused : List.of(
                mirrorBody("xfer-nobody", secret, now, List.of("three.example")),
                mirrorBody("xfer-mirror-primary", elsewhere, now, List.of("three.example")),
                mirrorBody("xfer-mirror-primary", secret, now - 3600, List.of("three.example")),
                mirrorBody("xfer-mirror-primary", secret, now, List.of()).replace("&origins=", "&other="))) {
            assertThat(apiPost("/api/dns/peer-mirror", refused).statusCode())
                .as("step 3: refused (%s)", refused).isEqualTo(422);
        }
        assertThat(adminPostForm("/api/dns/peer-mirror", mirrorBody("xfer-mirror-primary", secret, now,
            List.of("three.example"))).statusCode()).as("step 3: no session cookie").isEqualTo(403);
        assertThat(zones.findByOrigin("three.example")).as("step 3: nothing was made").isNull();
        assertThat(zones.findByOrigin("one.example")).as("step 3: nothing was removed").isNotNull();

        // 4. A nameserver peer cannot mirror: it has no channel to be told which zones to keep.
        Map<String, Object> nameserver = new LinkedHashMap<>();
        nameserver.put(DnsPeerModel.NAME.getName(), "mirror-nameserver");
        nameserver.put(DnsPeerModel.PEER_TYPE.getName(), DnsPeerModel.TYPE_NAMESERVER);
        nameserver.put(DnsPeerModel.TRANSFER_HOST.getName(), "198.51.100.31");
        nameserver.put(DnsPeerModel.MIRRORS_ALL_ZONES.getName(), true);
        assertThatThrownBy(() -> new DnsPeerParts().persistRow(nameserver, TenantConduits.operator()))
            .as("step 4: refused by name").isInstanceOf(Violations.class)
            .satisfies(thrown -> assertThat(((Violations) thrown).all()).anySatisfy(violation ->
                assertThat(violation.message().key()).isEqualTo("dns_peer_mirror_needs_hohenheim")));

        try (PeerStub down = new PeerStub(); PeerStub stub = new PeerStub()) {
            down.status = 503;
            int broken = apiPeer("offline-mirror", down.baseUrl());
            // 5. The sending half: a Hohenheim peer with no transfer key yet gets one negotiated, every enabled
            //    primary zone linked to it, and the full list of them; secondary zones are never named.
            int peerId = apiPeer("mirror-peer", stub.baseUrl());
            String keyName = DnsFederationKeys.keyNameFor(DnsFederationKeys.localName(), "mirror-peer");
            stub.bodies.put("/api/dns/peer-key", "{\"status\":\"ok\",\"key_name\":\"" + keyName + "\"}");
            stub.bodies.put("/api/dns/peer-mirror",
                "{\"status\":\"ok\",\"created\":[],\"removed\":[],\"conflicts\":[]}");
            DnsPeerMirrors.mirror(peers.findById(peerId));
            assertThat(stub.calls).extracting(StubCall::path).as("step 5: a key first, then the list")
                .containsExactly("/api/dns/peer-key", "/api/dns/peer-mirror");
            String named = formValue(stub.calls.get(1).body(), "origins");
            assertThat(named.lines().toList()).as("step 5: every primary zone is named")
                .contains("held.example").doesNotContain("one.example", "elsewhere.example");
            assertThat(formValue(stub.calls.get(1).body(), "key_name")).as("step 5: under the negotiated key")
                .isEqualTo(keyName);
            assertThat((String) peers.findById(peerId).get(DnsPeerModel.TSIG_KEY_NAME))
                .as("step 5: the key is stored here too").isEqualTo(keyName);
            assertThat(Models.get(DnsZonePeerModel.class).find()
                    .where(DnsZonePeerModel.ZONE_ID.eq(zoneIdOf("held.example")))
                    .where(DnsZonePeerModel.PEER_ID.eq(peerId)).first())
                .as("step 5: the zone is linked to the peer, so it may pull it and is notified").isNotNull();

            // 6. Switched on, the peer is brought up to date without being asked, and again when a zone appears.
            long mirroredBefore = mirrorCalls(stub);
            Row peer = peers.findById(peerId);
            peer.set(DnsPeerModel.MIRRORS_ALL_ZONES, true);
            peers.save(peer);
            assertThat(DnsPeerMirrors.awaitIdle(Duration.ofSeconds(20))).as("step 6: the round ended").isTrue();
            assertThat(mirrorCalls(stub)).as("step 6: the switch told the peer").isGreaterThan(mirroredBefore);
            assertThat(formValue(stub.calls.get(stub.calls.size() - 1).body(), "signature"))
                .as("step 6: signed with the stored key").isNotBlank();
            createZone("late.example", DnsZoneModel.ROLE_PRIMARY, null);
            assertThat(DnsPeerMirrors.awaitIdle(Duration.ofSeconds(20))).as("step 6: the round ended").isTrue();
            assertThat(formValue(stub.calls.get(stub.calls.size() - 1).body(), "origins").lines().toList())
                .as("step 6: a new zone is mirrored at once").contains("late.example");

            // 7. A failed key negotiation leaves a partial run without starving the healthy mirror.
            peers.find().where(DnsPeerModel.ID.eq(broken)).assign(DnsPeerModel.MIRRORS_ALL_ZONES, true).updateAll();
            MirrorDnsPeers task = new MirrorDnsPeers();
            long before = mirrorCalls(stub);
            task.executor(new DefaultTaskContext(task));
            task.markCompleted(null);
            assertThat(task.getStatus()).isEqualTo(TaskStatus.PARTIAL);
            assertThat(MicrocopyText.say(task.partialReason())).isEqualTo("Could not mirror DNS zones to: offline-mirror.");
            assertThat(mirrorCalls(stub)).isEqualTo(before + 1);
            assertThat((String) peers.findById(peerId).get(DnsPeerModel.TSIG_KEY_NAME)).isEqualTo(keyName);

            // 8. Intentionally disabled peers do not fail the run or receive requests.
            peers.find().where(DnsPeerModel.ID.eq(broken)).assign(DnsPeerModel.ENABLED, false).updateAll();
            int attempts = down.calls.size();
            MirrorDnsPeers clean = new MirrorDnsPeers();
            clean.executor(new DefaultTaskContext(clean));
            clean.markCompleted(null);
            assertThat(clean.getStatus()).isEqualTo(TaskStatus.COMPLETED);
            assertThat(down.calls).hasSize(attempts);
            assertThat(mirrorCalls(stub)).isEqualTo(before + 2);

            // 9. Acknowledging a stop before dispatch makes no further call to the healthy mirror.
            MirrorDnsPeers stopped = new MirrorDnsPeers();
            stopped.markStarted();
            assertThat(stopped.requestStop()).isTrue();
            stopped.executor(new DefaultTaskContext(stopped));
            stopped.markCompleted(null);
            assertThat(stopped.getStatus()).isEqualTo(TaskStatus.STOPPED);
            assertThat(mirrorCalls(stub)).isEqualTo(before + 2);
        }
    }

    // ------------------------------------------------------------------
    // Fixtures + plumbing
    // ------------------------------------------------------------------

    /** One field out of a urlencoded form body. */
    private static String formValue(String body, String field) {
        for (String pair : body.split("&")) {
            int split = pair.indexOf('=');
            if (split > 0 && pair.substring(0, split).equals(field)) {
                return URLDecoder.decode(pair.substring(split + 1), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalStateException("no " + field + " in the negotiation body");
    }

    private static long zoneSerial(int zoneId) {
        Integer serial = Models.get(DnsZoneModel.class).findById(zoneId).get(DnsZoneModel.SERIAL);
        return serial != null ? serial : 0;
    }

    private static int zoneIdOf(String origin) {
        return Models.get(DnsZoneModel.class).findByOrigin(origin).get(DnsZoneModel.ID);
    }

    private static int zonePeerId(String origin) {
        return Models.get(DnsZoneModel.class).findByOrigin(origin).get(DnsZoneModel.PRIMARY_PEER_ID);
    }

    private static String validationRefusal(String field, String key, String message) {
        return "{\"error\":\"validation\",\"field\":\"" + field + "\",\"key\":\"" + key
            + "\",\"message\":\"" + message + "\"}";
    }

    private static int recordIdOf(String origin, String name) {
        int zoneId = zoneIdOf(origin);
        Row record = Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.ZONE_ID.eq(zoneId))
            .where(DnsRecordModel.NAME.eq(name))
            .first();
        return record.get(DnsRecordModel.ID);
    }

    /** A bearer-token GET: the peer API's own credential shape, not X-Api-Key. */
    private HttpResponse<String> apiGet(String path) throws Exception {
        return sendRequest(requestTo(path)
            .header("Authorization", "Bearer " + apiKey)
            .GET());
    }

    private HttpResponse<String> apiPost(String path, String body) throws Exception {
        return sendRequest(requestTo(path)
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body)));
    }
    private static String remoteSubmit(int zoneId) {
        return "/admin/dns-zones/invoke/hohenheim.edit_remote_dns_record?ids=" + zoneId;
    }

    private static String invocation() {
        return CmsEndpoints.INVOCATION_PARAM.getName() + "=" + UUID.randomUUID() + "&"
            + CmsConfirmation.FIELD + "=1&" + CmsEndpoints.TAB_PARAM.getName() + "=records&";
    }

    /** A mirror request as a primary sends it, signed with {@code secret} at {@code signedAt}. */
    private static String mirrorBody(String keyName, String secret, long signedAt, List<String> origins) {
        return "key_name=" + URLEncoder.encode(keyName, StandardCharsets.UTF_8)
            + "&signed_at=" + signedAt
            + "&signature=" + DnsPeerMirrors.signature(secret, keyName, signedAt, origins)
            + "&origins=" + URLEncoder.encode(String.join("\n", origins), StandardCharsets.UTF_8);
    }

    private static long mirrorCalls(PeerStub stub) {
        return stub.calls.stream().filter(call -> call.path().equals("/api/dns/peer-mirror")).count();
    }
}
