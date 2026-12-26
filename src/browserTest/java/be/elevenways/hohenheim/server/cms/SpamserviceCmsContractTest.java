package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.spamservice.client.ManagedClient;
import be.elevenways.spamservice.client.ManagedClientKey;
import be.elevenways.spamservice.client.SampleSummary;
import be.elevenways.spamservice.client.SecurityEventEntry;
import be.elevenways.spamservice.client.SpamserviceApiException;
import be.elevenways.spamservice.client.SpamWordEntry;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.PartialWrite;
import be.elevenways.zenit.cms.common.schema.FilterState;
import be.elevenways.zenit.cms.common.schema.RangeFilterValue;
import be.elevenways.zenit.cms.common.schema.TableView;
import be.elevenways.zenit.cms.server.page.SettingsBackend;
import be.elevenways.zenit.cms.server.panel.PartsWrites;
import be.elevenways.zenit.common.data.RecordPage;
import be.elevenways.zenit.common.orm.field.DateField;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.setting.SettingGroup;
import be.elevenways.zenit.test.support.SettingAuthorityTestSupport;
import be.elevenways.zenit.test.support.TestAccessContexts;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Contract tests for Hohenheim's model-independent Spamservice administration; the shared server binds the installation
 * row the settings' provenance names the spam service in use from.
 */
class SpamserviceCmsContractTest extends HohenheimHttpTestBase {

    private HttpServer fakeService;

    @AfterEach
    void stopFakeService() {
        if (this.fakeService != null) this.fakeService.stop(0);
    }

    @Test
    void resourcesAreRemoteOnlyAndDisconnectedListsStayUsable() {
        List<PanelResource<?>> resources = List.of(
            SpamserviceClientsResource.create(() -> null),
            SpamserviceClientKeysResource.create(() -> null),
            SpamserviceSamplesResource.create(() -> null),
            SpamserviceSecurityEventsResource.create(() -> null),
            SpamserviceWordsResource.create(() -> null));

        for (PanelResource<?> resource : resources) {
            assertThat(resource.reads().isRows()).as(resource.slug()).isFalse();
            assertThat(resource.list().isStore()).as(resource.slug()).isTrue();
        }

        @SuppressWarnings("unchecked")
        PanelResource<ManagedClient> clients = (PanelResource<ManagedClient>) resources.get(0);
        TableView.Applied<ManagedClient> applied =
            TableView.forPrincipal(null, clients.id()).build().apply(clients.list().table());
        RecordPage<ManagedClient> page = clients.list().storePages().page(applied, AccessContext.anonymous());
        assertThat(page.rows()).isEmpty();
        assertThat(page.total())
            .as("a disconnected list totals the nothing it listed, never a negative total")
            .isZero();
        assertThatThrownBy(() -> clients.reads().load().apply(UUID.randomUUID().toString(),
            AccessContext.anonymous())).isInstanceOf(SpamserviceApiException.class);

        String clientId = UUID.randomUUID().toString();
        ManagedClient client = new ManagedClient(clientId, "Primary", true, false, false, false,
            null, null, null, 50, null, null, null, "r1");
        assertThat(SpamserviceClientsResource.keysTarget(client).toUrl())
            .isEqualTo("/admin/spamservice-clients/" + clientId + "/page/keys");
        assertThat(resources.get(1).parent().subpageSlug()).isEqualTo(HohenheimSlugs.Tab.KEYS);
    }

    @Test
    void remoteSchemasUseUuidTemporalAndSecretFields() {
        PanelResource<?> clients = SpamserviceClientsResource.create(() -> null);
        PanelResource<?> keys = SpamserviceClientKeysResource.create(() -> null);
        PanelResource<?> events = SpamserviceSecurityEventsResource.create(() -> null);
        PanelResource<?> samples = SpamserviceSamplesResource.create(() -> null);

        assertThat(field(clients, "provisioned_by_client_id")).isInstanceOf(UuidField.class);
        assertThat(field(keys, "client_id")).isInstanceOf(UuidField.class);
        assertThat(field(keys, "last_used")).isInstanceOf(DateTimeField.class);
        assertThat(field(keys, "created_at")).isInstanceOf(DateTimeField.class);
        assertThat(field(keys, "key").isSecret()).isTrue();
        assertThat(field(events, "client_id")).isInstanceOf(UuidField.class);
        assertThat(field(events, "day")).isInstanceOf(DateField.class);
        assertThat(field(events, "first_at")).isInstanceOf(DateTimeField.class);
        assertThat(field(events, "last_at")).isInstanceOf(DateTimeField.class);
        assertThat(field(samples, "client_id")).isInstanceOf(UuidField.class);
        assertThat(field(samples, "created_at")).isInstanceOf(DateTimeField.class);
    }

    @Test
    void remoteSettingsPreserveSecretsProvenanceRevisionAndRestartFlag() throws Exception {
        AtomicReference<String> patchBody = new AtomicReference<>();
        SpamserviceClient client = client(exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                return """
                    {"revision":"r1","settings":[
                      {"path":"scoring.threshold","label":"Threshold","description":"Cutoff","type":"integer","secret":false,"multiline":false,"suffix":"points","filesystem_path":false,"restart_required":true,"configured":true,"readonly":false,"source":"settings/spamservice.dry","value":50,"has_secret":false,"default_value":40,"allowed_values":[]},
                      {"path":"datasets.token","label":"Token","description":null,"type":"string","secret":true,"multiline":false,"suffix":null,"filesystem_path":false,"restart_required":false,"configured":true,"readonly":false,"source":"settings/spamservice.dry","value":null,"has_secret":true,"default_value":null,"allowed_values":[]},
                      {"path":"network.port","label":"Port","description":null,"type":"integer","secret":false,"multiline":false,"suffix":null,"filesystem_path":false,"restart_required":false,"configured":true,"readonly":true,"source":"env:PORT","value":8095,"has_secret":false,"default_value":8095,"allowed_values":[]},
                      {"path":"reputation.refresh_days","label":"Refresh interval","description":null,"type":"integer","secret":false,"multiline":false,"suffix":null,"filesystem_path":false,"restart_required":false,"configured":false,"readonly":false,"source":"default","value":15,"has_secret":false,"default_value":15,"allowed_values":[]},
                      {"path":"events.retention_days","label":"Retention","description":null,"type":"integer","secret":false,"multiline":false,"suffix":null,"filesystem_path":false,"restart_required":false,"configured":false,"readonly":false,"source":"default","value":90,"has_secret":false,"default_value":90,"allowed_values":[]}
                    ]}
                    """;
            }
            patchBody.set(readBody(exchange));
            return "{\"revision\":\"r2\",\"changed\":1,\"restart_required\":true}";
        });
        SpamserviceSettingsBackend backend = new SpamserviceSettingsBackend(() -> client);

        SettingsBackend.Snapshot snapshot = backend.snapshot();
        assertThat(snapshot.revision()).isEqualTo("r1");
        assertThat(snapshot.settings().get("datasets.token").value()).isNull();
        assertThat(snapshot.settings().get("datasets.token").secretPresent()).isTrue();
        assertThat(snapshot.settings().get("network.port").readOnly()).isTrue();
        assertThat(snapshot.settings().get("network.port").provenance()).isEqualTo("env:PORT");
        assertThat(snapshot.rootGroup().getChildGroup("scoring").getDefinition("threshold")
                .isRestartRequired()).isTrue();
        assertThat(SettingAuthorityTestSupport.problems(definitionsUnder(snapshot.rootGroup())))
            .as("every remote setting declares its read and write authority").isEmpty();
        assertThat(snapshot.rootGroup().getChildGroup("scoring").getDefinition("threshold").getReadPermission())
            .as("only the system tier reads the spam service").isEqualTo(HohenheimSources.ADMIN_SYSTEM);

        // The host owns group copy only: labels localize without changing remote definitions or snapshot facts.
        var scoring = snapshot.rootGroup().getChildGroup("scoring");
        assertThat(snapshot.rootGroup().displayLabel().key()).isEqualTo("settings.spamservice.label");
        assertThat(scoring.displayLabel().key()).isEqualTo("settings.spamservice.scoring.label");
        ShippedCatalogs catalogs = new ShippedCatalogs();
        assertThat(scoring.displayLabel().resolve(LocaleChain.ofTags("en"), catalogs)).isEqualTo("Scoring");
        assertThat(scoring.displayLabel().resolve(LocaleChain.ofTags("nl"), catalogs)).isEqualTo("Scoring");
        assertThat(snapshot.rootGroup().displayDescription().key()).isEqualTo("settings.spamservice.help");
        assertThat(scoring.displayDescription().key()).isEqualTo("settings.spamservice.scoring.help");
        assertThat(scoring.displayDescription().resolve(LocaleChain.ofTags("en"), catalogs))
            .isEqualTo("Spam verdict thresholds");
        assertThat(scoring.displayDescription().resolve(LocaleChain.ofTags("nl"), catalogs))
            .isEqualTo("Drempels voor spamverdicts");
        for (String name : List.of("scoring", "reputation", "events")) {
            var description = snapshot.rootGroup().getChildGroup(name).displayDescription();
            assertThat(description.key()).isEqualTo("settings.spamservice." + name + ".help");
            assertThat(description.fallback()).as("group copy is declared, not a remote-data fallback").isNull();
            for (String language : List.of("en", "nl")) {
                assertThat(catalogs.resolveSource(description.key(), LocaleChain.ofTags(language),
                        description.filters()))
                    .as("%s group description is shipped in %s", name, language).isNotNull();
            }
        }
        assertThat(snapshot.rootGroup().getChildGroup("datasets").displayLabel().fallback())
            .as("an unknown remote group retains its offered fallback title").isEqualTo("Datasets");
        assertThat(snapshot.rootGroup().getChildGroup("datasets").displayDescription())
            .as("an unknown remote group has no invented description identity").isNull();
        assertThat(scoring.getDefinition("threshold").getLabel()).isEqualTo("Threshold");
        assertThat(scoring.getDefinition("threshold").getDescription()).isEqualTo("Cutoff");
        assertThat(scoring.isAdvanced()).as("translated labels do not change remote grouping facts").isFalse();

        // The spam service is written with the controller key: a delegated admin, nobody, or system work without the
        // system tier is refused before any write leaves this host, and only the system tier writes.
        SettingsBackend.Patch threshold = new SettingsBackend.Patch("r1", List.of(
            SettingsBackend.Change.set("scoring.threshold", "60")));
        AccessContext delegated = TestAccessContexts.withPermissions(HohenheimSources.ADMIN_ACCESS.value());
        assertThat(as(delegated, () -> backend.apply(threshold)).refusals()).extracting(SettingsBackend.Refusal::kind)
            .as("a delegated admin may not change the spam service")
            .containsExactly(SettingsBackend.RefusalKind.NOT_PERMITTED);
        assertThat(ExecutionIdentity.supply(null, () -> backend.validate(threshold)))
            .extracting(SettingsBackend.Refusal::kind)
            .as("nor may a write without identity").containsExactly(SettingsBackend.RefusalKind.NOT_PERMITTED);
        assertThat(backend.validate(threshold)).extracting(SettingsBackend.Refusal::kind)
            .as("nor the harness's system work, whose purpose holds no system tier")
            .containsExactly(SettingsBackend.RefusalKind.NOT_PERMITTED);
        assertThat(patchBody.get()).as("nothing was sent").isNull();

        AccessContext operator = TestAccessContexts.withPermissions(HohenheimSources.ADMIN_SYSTEM.value());
        assertThat(as(operator, () -> backend.validate(
            new SettingsBackend.Patch("r1", List.of(SettingsBackend.Change.set("network.port", "9000"))))))
            .extracting(SettingsBackend.Refusal::kind).containsExactly(SettingsBackend.RefusalKind.READ_ONLY);

        SettingsBackend.ApplyResult result = as(operator, () -> backend.apply(threshold));
        assertThat(result.succeeded()).isTrue();
        assertThat(result.restartRequired()).isTrue();
        assertThat(result.revision()).isEqualTo("r2");
        assertThat(patchBody.get()).contains("scoring.threshold").contains("60").doesNotContain("secret-value");

        this.fakeService.stop(0);
        this.fakeService = null;
        SettingsBackend.Snapshot unavailable = backend.snapshot();
        assertThat(unavailable.available()).isFalse();
        assertThat(unavailable.settings()).containsKeys("scoring.threshold", "datasets.token", "network.port");
        assertThat(unavailable.unavailableReason()).as("a failed read says the service did not answer").isNotNull();
        assertThat(unavailable.unavailableReason().resolve(LocaleChain.ofTags("en"), catalogs))
            .startsWith("Abuse protection did not answer when its settings were read: ");
        assertThat(as(operator, () -> backend.apply(
            new SettingsBackend.Patch("r1", List.of(SettingsBackend.Change.set("scoring.threshold", "70")))))
            .succeeded()).isFalse();
    }

    /**
     * A change of the spam service's own settings that it refuses is told for what the service said of it.
     */
    @Test
    void aRefusedChangeOfTheRemoteSettingsIsToldForWhatTheServiceSaid() throws Exception {
        AtomicReference<Reply> patched = new AtomicReference<>();
        SpamserviceClient client = answering(exchange -> "GET".equals(exchange.getRequestMethod()) ? new Reply(200, """
            {"revision":"r1","settings":[
              {"path":"scoring.threshold","label":"Threshold","description":"Cutoff","type":"integer","secret":false,"multiline":false,"suffix":"points","filesystem_path":false,"restart_required":true,"configured":true,"readonly":false,"source":"settings/spamservice.dry","value":50,"has_secret":false,"default_value":40,"allowed_values":[]}
            ]}
            """) : patched.get());
        SpamserviceSettingsBackend backend = new SpamserviceSettingsBackend(() -> client);
        AccessContext operator = TestAccessContexts.withPermissions(HohenheimSources.ADMIN_SYSTEM.value());
        Supplier<SettingsBackend.Refusal> refusal = () -> {
            SettingsBackend.ApplyResult result = as(operator, () -> backend.apply(new SettingsBackend.Patch("r1",
                List.of(SettingsBackend.Change.set("scoring.threshold", "60")))));
            assertThat(result.refusals()).as("one refusal of the whole save").hasSize(1);
            return result.refusals().getFirst();
        };

        // 1. Settings that moved since the page read them are looked at again and saved again.
        patched.set(new Reply(409, "{\"error\":{\"code\":\"settings_revision_conflict\","
            + "\"message\":\"The settings changed since the snapshot was read\"}}"));
        assertThat(refusal.get().kind()).as("1: moved").isEqualTo(SettingsBackend.RefusalKind.STALE_REVISION);

        // 2. A settings file the service cannot use is said in the words of the service, which alone knows that file: no
        //    look at the settings and no other value helps.
        patched.set(new Reply(422, "{\"error\":{\"code\":\"settings_file_unusable\",\"message\":\"The settings file"
            + " /srv/spam/local.dry is not there any more. Nothing was saved. Put it back, then save again.\"}}"));
        SettingsBackend.Refusal unusable = refusal.get();
        assertThat(unusable.kind()).as("2: the file").isEqualTo(SettingsBackend.RefusalKind.FILE_UNUSABLE);
        assertThat(unusable.ruleCopy().resolve(LocaleChain.ofTags("en"), new ShippedCatalogs())).as("2: in its words")
            .isEqualTo("The spam service refused it: The settings file /srv/spam/local.dry is not there any more."
                + " Nothing was saved. Put it back, then save again.");

        // 3. A service older than that code fails on such a file, which is refused as it always was.
        patched.set(new Reply(500, "{\"error\":{\"code\":\"management_failed\","
            + "\"message\":\"The management operation failed\"}}"));
        assertThat(refusal.get().kind()).as("3: an older one").isEqualTo(SettingsBackend.RefusalKind.NOT_ALLOWED);
    }

    private static List<SettingDefinition<?>> definitionsUnder(SettingGroup group) {
        List<SettingDefinition<?>> definitions = new ArrayList<>(group.getSettingDefinitions().values());
        for (SettingGroup child : group.getChildGroups().values()) {
            definitions.addAll(definitionsUnder(child));
        }
        return definitions;
    }

    /**
     * Runs {@code body} as {@code caller} itself; inside the harness's system frame actingFor keeps system authority.
     */
    private static <T> T as(AccessContext caller, Supplier<T> body) {
        return ExecutionIdentity.supply(ExecutionIdentity.caller(caller, CallerChannel.of(caller)), body);
    }

    /** @return the write the update lane hands a store writer: the submitted entries over the record's form values */
    private static <T> PartialWrite submitted(PanelResource<T> resource, T existing, Map<String, Object> entries) {
        return PartsWrites.guarded(resource, entries).over(() -> resource.formValues(existing));
    }

    /**
     * A one-entry write of a spam word never blanks the rest of the remote word.
     *
     * AIDEV-NOTE: the word resource rebuilds a FULL remote DTO from the coerced map, and the inline cell lane hands
     * updateRow a map holding EXACTLY ONE entry -- so a correction of the word used to PUT a zero score and leet=false
     * to the live spam filter. The fix fills every field the write does not carry from the STORED record rather than
     * assuming the remote API treats absence as unchanged. A client's and a key's change are operations now, proven
     * by SpamserviceRemoteWritesTest.
     */
    @Test
    void aOneEntryWordWriteKeepsEveryRemoteFieldItDoesNotCarry() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        String wordId = UUID.randomUUID().toString();
        SpamserviceClient client = client(exchange -> {
            body.set(readBody(exchange));
            return "{}";
        });

        // 1. A spam word: score, language and leet survive a correction of the word itself.
        PanelResource<SpamWordEntry> words = SpamserviceWordsResource.create(() -> client);
        SpamWordEntry word = new SpamWordEntry(wordId, "viagraa", 70, "eng", true, null, null);
        words.writes().storeUpdate().update(word, submitted(words, word, Map.of("word", "viagra")),
            AccessContext.anonymous());

        assertThat(body.get()).as("step 1: the word's score, language and leet flag survive")
            .contains("\"word\":\"viagra\"").contains("\"score\":70")
            .contains("eng").contains("\"leet\":true");
    }

    @Test
    void securityEventDetailUsesTheDirectTypedEndpoint() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        String eventId = UUID.randomUUID().toString();
        String clientId = UUID.randomUUID().toString();
        SpamserviceClient client = client(exchange -> {
            path.set(exchange.getRequestURI().getPath());
            return "{\"id\":\"" + eventId + "\",\"client_id\":\"" + clientId
                + "\",\"type\":\"auth.failed\",\"ip\":\"203.0.113.4\",\"day\":\"2026-07-23\","
                + "\"count\":2,\"first_at\":\"2026-07-23T00:00:00Z\","
                + "\"last_at\":\"2026-07-23T01:00:00Z\",\"last_detail\":null}";
        });
        PanelResource<SecurityEventEntry> resource = SpamserviceSecurityEventsResource.create(() -> client);

        SecurityEventEntry event = resource.reads().load().apply(eventId, AccessContext.anonymous());

        assertThat(event).isNotNull();
        assertThat(event.day()).isEqualTo(LocalDate.parse("2026-07-23"));
        assertThat(event.lastAt()).isEqualTo(Instant.parse("2026-07-23T01:00:00Z"));
        assertThat(path.get()).isEqualTo("/v1/manage/security-events/" + eventId);
    }

    /**
     * BEHAVIOUR journey: the list search and the day leaf reach the management API as its own q and from/to
     * parameters, and every store declares the fields its filters name.
     */
    @Test
    void listSearchAndDayLeafRideTheManagementApisOwnParameters() throws Exception {
        AtomicReference<String> query = new AtomicReference<>();
        SpamserviceClient client = client(exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            return "{\"items\":[],\"page\":1,\"page_size\":25,\"total\":0}";
        });

        // 1. A clients search is forwarded as the API's q, beside the enabled filter it always sent.
        PanelResource<ManagedClient> clients = SpamserviceClientsResource.create(() -> client);
        assertThat(clients.list().searchColumns()).as("step 1: the API searches client names").containsExactly("name");
        TableView.Applied<ManagedClient> clientView = TableView.forPrincipal(null, clients.id()).build()
            .apply(clients.list().table()).withSearch("  prim ")
            .withFilter(FilterState.of(Map.of("enabled", "true")));
        clients.list().storePages().page(clientView, AccessContext.anonymous());
        assertThat(parameters(query.get())).as("step 1: q carries the trimmed search")
            .containsEntry("q", "prim").containsEntry("enabled", "true");

        // 2. A words search is forwarded as the API's q.
        PanelResource<SpamWordEntry> words = SpamserviceWordsResource.create(() -> client);
        assertThat(words.list().searchColumns()).as("step 2: the API searches words").containsExactly("word");
        words.list().storePages().page(TableView.forPrincipal(null, words.id()).build().apply(words.list().table())
            .withSearch("viagra"), AccessContext.anonymous());
        assertThat(parameters(query.get())).as("step 2: q carries the search").containsEntry("q", "viagra");

        // 3. The day leaf's bounds become the API's from/to; a lone lower bound sends only from.
        PanelResource<SecurityEventEntry> events = SpamserviceSecurityEventsResource.create(() -> client);
        TableView.Applied<SecurityEventEntry> eventView = TableView.forPrincipal(null, events.id()).build()
            .apply(events.list().table());
        events.list().storePages().page(eventView.withFilter(FilterState.of(Map.of(
            "day", new RangeFilterValue("2026-07-01", "2026-07-31")))), AccessContext.anonymous());
        assertThat(parameters(query.get())).as("step 3: both bounds")
            .containsEntry("from", "2026-07-01").containsEntry("to", "2026-07-31");
        events.list().storePages().page(eventView.withFilter(FilterState.of(Map.of(
            "day", new RangeFilterValue("2026-07-01", null)))), AccessContext.anonymous());
        assertThat(parameters(query.get())).as("step 3: a lone lower bound")
            .containsEntry("from", "2026-07-01").doesNotContainKey("to");

        // 4. No search and no bound sends neither parameter, as the unfiltered list always asked.
        events.list().storePages().page(eventView, AccessContext.anonymous());
        assertThat(parameters(query.get())).as("step 4: an unfiltered list")
            .doesNotContainKeys("q", "from", "to").containsKey("page_size");
    }

    private static Map<String, String> parameters(String rawQuery) {
        Map<String, String> result = new java.util.HashMap<>();
        for (String pair : rawQuery.split("&")) {
            int equals = pair.indexOf('=');
            result.put(pair.substring(0, equals), java.net.URLDecoder.decode(pair.substring(equals + 1),
                StandardCharsets.UTF_8));
        }
        return result;
    }

    @Test
    void generatedKeysAreCreateOnlyAndSampleActionsUseStrictManagementCalls() throws Exception {
        AtomicReference<String> lastPath = new AtomicReference<>();
        String clientId = UUID.randomUUID().toString();
        String keyId = UUID.randomUUID().toString();
        String sampleId = UUID.randomUUID().toString();
        SpamserviceClient client = client(exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            if (lastPath.get().endsWith("/keys")) {
                return "{\"id\":\"" + keyId + "\",\"code\":\"SPK1\",\"client_id\":\"" + clientId
                    + "\",\"name\":\"primary\",\"key\":\"spam_once\",\"generated\":true}";
            }
            return "{\"id\":\"" + sampleId + "\",\"code\":\"SPS1\",\"client_id\":\"" + clientId
                + "\",\"ip\":\"203.0.113.9\",\"spam\":true,\"score\":70,\"confirmed\":true,"
                + "\"flags\":\"\",\"languages\":\"eng\",\"created_at\":\"2026-07-23T00:00:00Z\","
                + "\"updated_at\":null,\"useragent\":null,\"heuristic_score\":70,\"threshold\":50,"
                + "\"confirmed_origin\":\"manual\",\"location\":{},\"asn\":{},\"properties\":[],\"breakdown\":[]}";
        });

        PanelResource<ManagedClientKey> keys = SpamserviceClientKeysResource.create(() -> client);
        var created = SpamserviceClientKeysResource.mint(client, clientId, "primary", "", true);
        assertThat(created.key()).isEqualTo(clientId + "~" + keyId);
        assertThat(created.secret().reveal()).as("the generated key is the create's one-time result")
            .isEqualTo("spam_once");
        assertThat(keys.reads().values().apply(new ManagedClientKey(keyId, clientId, "primary", true, null,
            Instant.parse("2026-07-23T00:00:00Z"))))
            .containsEntry("key", "").doesNotContainValue("spam_once");

        SampleSummary sample = new SampleSummary(sampleId, clientId, "203.0.113.9", false,
            10, false, "", "eng", null, null);
        SpamserviceSamplesResource.markSpam(() -> client, sample);
        assertThat(lastPath.get()).isEqualTo("/v1/manage/samples/" + sampleId + "/mark-spam");
    }

    private static Field<?, ?> field(PanelResource<?> resource, String name) {
        return resource.form().spec().entries().stream().map(entry -> entry.field())
            .filter(field -> field.getName().equals(name)).findFirst()
            .orElseThrow(() -> new AssertionError(resource.slug() + " has no form field " + name));
    }

    private SpamserviceClient client(Function<HttpExchange, String> responder) throws IOException {
        return answering(exchange -> new Reply(200, responder.apply(exchange)));
    }

    /** What the stub of the spam service answers. */
    private record Reply(int status, String body) {}

    private SpamserviceClient answering(Function<HttpExchange, Reply> responder) throws IOException {
        this.fakeService = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.fakeService.createContext("/", exchange -> respond(exchange, responder.apply(exchange)));
        this.fakeService.start();
        return SpamserviceClient.builder("http://127.0.0.1:" + this.fakeService.getAddress().getPort(), "test-key").build();
    }

    private static void respond(HttpExchange exchange, Reply reply) throws IOException {
        byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.status(), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String readBody(HttpExchange exchange) {
        try {
            return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not read test request", failure);
        }
    }
}
