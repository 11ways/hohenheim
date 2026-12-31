package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.hohenheim.cluster.ClusterEndpoints;
import be.elevenways.hohenheim.cluster.LinkProtocol;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.cluster.CarriedCallRefusal;
import be.elevenways.hohenheim.cluster.JoinRefusal;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.KeptServerNameModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.auth.ProteusSignIn;
import be.elevenways.hohenheim.server.cms.HohenheimPanel;
import be.elevenways.hohenheim.server.cms.LinkedServerParts;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckTarget;
import be.elevenways.hohenheim.server.security.LinkedServerHostnames;
import be.elevenways.hohenheim.server.security.ProtectedVisitors;
import be.elevenways.hohenheim.test.FixtureRows;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.OperatorIdentity;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.AuthEndpoints;
import be.elevenways.zenit.auth.model.ExternalIdentityModel;
import be.elevenways.zenit.auth.model.GrantModel;
import be.elevenways.zenit.auth.model.PasswordModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.AccountSight;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.StandInOperations;
import be.elevenways.zenit.auth.server.StandIns;
import be.elevenways.zenit.auth.server.cms.AuthAdminOperations;
import be.elevenways.zenit.auth.server.cms.AuthAdminParts;
import be.elevenways.zenit.auth.server.remote.RemoteAccountPolicy;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.schema.FilterState;
import be.elevenways.zenit.cms.common.schema.TableView;
import be.elevenways.zenit.cms.server.view.TableViews;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.data.view.SavedView;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.operation.Operations;
import be.elevenways.zenit.common.orm.code.CodeGrants;
import be.elevenways.zenit.common.orm.code.CodeWant;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.StoredDocumentValues;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.orm.history.ChangeModel;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.history.HistoryEntry;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.CredentialPresets;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.delivery.server.DeliveryModel;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.notifications.server.NotificationInboxOwners;
import be.elevenways.zenit.server.merge.AccountReferences;
import be.elevenways.zenit.server.merge.IdentityMerge;
import be.elevenways.zenit.server.operation.CarriedOperations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.HeldRows;
import be.elevenways.zenit.server.peer.PeerCalls;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.peer.PeerWire;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedRowsPage;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.ServedApp;
import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Field;
import java.util.TreeSet;
import java.util.Set;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.plant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Who finds a linked server that is kept to one person: that person everywhere, another administrator nowhere, and the
 * system's own work still reaches it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class KeptServerJourneyTest {

    private static final String NAME = "Hohenheim 7";
    private static final String HOST_CODE = "SR777";
    private static final String UNKNOWN_CODE = "SR778";
    private static final String ELSEWHERE = "https://93.184.216.34";

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app().withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes")
        .withSetting(ServerSettings.Network.MAIN_URL, "https://robbedoes.cluster.test");

    private UUID keeper;
    private UUID otherId;
    private AccessContext first;
    private AccessContext second;
    private final Deque<Runnable> cleanUp = new ArrayDeque<>();

    @BeforeEach
    void twoAdministrators() {
        this.keeper = TenantConduits.operatorUser().get(UserModel.ID);
        this.otherId = person("Other administrator");
        TenantConduits.grantOperator(this.otherId);
        this.first = AccessContext.detached(new UserPrincipal(this.keeper, "Test Admin"));
        this.second = AccessContext.detached(new UserPrincipal(this.otherId, "Other administrator"));
    }

    private static UUID person(String name) {
        UserModel users = Models.get(UserModel.class);
        Row made = users.createEmptyRow();
        made.set(UserModel.EMAIL, "kept-" + Uuids.v7() + "@hohenheim.local");
        made.set(UserModel.DISPLAY_NAME, name);
        made.set(UserModel.ENABLED, true);
        users.save(made);
        return made.get(UserModel.ID);
    }

    @AfterEach
    void forgetIt() {
        while (!this.cleanUp.isEmpty()) {
            this.cleanUp.pop().run();
        }
        ClusterJourneys.awaitSyncs();
        for (Row linked : LinkedServers.all()) {
            ClusterRecords.forget(linked.get(LinkedServerModel.ID));
        }
        Models.get(LinkedServerModel.class).find().delete();
        Models.get(KeptServerNameModel.class).find().delete();
    }

    @Test
    void aServerKeptToOnePersonIsFoundByThemAlone() throws Exception {
        // 1. The server is kept to the first administrator from its first row on, and told of one host of its own.
        UUID id = plant(NAME, "https://seven.cluster.test");
        // As the add writes it, after its first check and sync: kept, answering and in step.
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
            .assign(LinkedServerModel.KEPT_SINCE, Now.instant()).assign(LinkedServerModel.IN_STEP_SINCE, Now.instant())
            .assign(LinkedServerModel.LAST_SEEN_AT, Now.instant())
            .assign(LinkedServerModel.BUILD, LinkedServers.ownVersion()).updateAll();
        ServerSight.keepNew(id, this.first);
        Row server = Objects.requireNonNull(LinkedServers.byId(id));
        String peer = ClusterRecords.peerKey(server);
        tellsOneHost(peer);

        // 2. The decision: the first is shown it, the second and nobody are not. The system's own work is shown the
        //    servers that are not kept and never this one, while an open one beside it is shown to all three.
        UUID open = plant("Kuifje", "https://kuifje.cluster.test");
        assertThat(names(ServerSight.shown(this.first))).as("step 2: its person").containsExactly(NAME, "Kuifje");
        assertThat(names(ServerSight.shown(this.second))).as("step 2: another administrator").containsExactly("Kuifje");
        assertThat(ServerSight.shown(null)).as("step 2: nobody").isEmpty();
        ExecutionIdentity.runAsSystem(OperatorIdentity.PURPOSE, () -> {
            assertThat(names(ServerSight.shown())).as("step 2: the system").containsExactly("Kuifje");
            assertThat(ServerSight.byId(id)).as("step 2: nor by its id").isNull();
            assertThat(ServerSight.byId(open)).as("step 2: the open one by its id").isNotNull();
        });
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(open)).delete();
        assertThat(HeldRows.installs(this.first)).as("step 2: whose things are listed").containsOnlyKeys(peer);
        assertThat(HeldRows.installs(this.second)).as("step 2: the other's").isEmpty();
        assertThat(ClusterCalls.refusal(server, this.second)).as("step 2: a call there is a call to no server")
            .isEqualTo(CarriedCallRefusal.GONE);

        // 3. The pages: a row for the first; no word of it for the second on any page naming servers or their things,
        //    and its page is the page of a server that does not exist.
        //    The Hosts list is this server's own machines; a linked server's machine has its page there all the same.
        assertThat(page(this.keeper, "/" + HohenheimSlugs.SERVERS).body()).as("step 3: to its person").contains(NAME);
        assertThat(read(this.keeper, "/" + HohenheimSlugs.SERVERS)).as("step 3: and who sees it").contains("Seen by")
            .contains("Only you");
        assertThat(read(this.otherId, "/" + HohenheimSlugs.SERVERS)).as("step 3: no such column for the second")
            .doesNotContain("Seen by");
        String machine = peer + "-" + HostModel.localHostId();
        List<String> tabs = List.of(HohenheimSlugs.Tab.SPEED, HohenheimSlugs.Tab.SYSTEM);
        for (String tab : tabs) {
            assertThat(tab(this.keeper, HohenheimSlugs.HOSTS, machine, tab).statusCode())
                .as("step 3: its machine's page, %s", tab).isEqualTo(200);
            assertThat(tab(this.otherId, HohenheimSlugs.HOSTS, machine, tab).statusCode())
                .as("step 3: a machine nobody has, %s", tab)
                .isEqualTo(tab(this.otherId, HohenheimSlugs.HOSTS, peer + "-778", tab).statusCode()).isNotEqualTo(200);
        }
        for (String path : List.of("/" + HohenheimSlugs.DASHBOARD, "/" + HohenheimSlugs.SERVERS,
                "/" + HohenheimSlugs.HOSTS,
                "/" + HohenheimSlugs.SPEED, "/" + HohenheimSlugs.APPS, "/" + HohenheimSlugs.SITES,
                "/" + HohenheimSlugs.DATABASES, "/" + HohenheimSlugs.CERTIFICATES,
                "/" + HohenheimSlugs.PUT_ONLINE, "/" + HohenheimSlugs.BANS)) {
            namesItNowhere(path, id, peer);
        }
        // The palette finds this server's own records alone, whoever asks.
        assertThat(found(this.otherId)).as("step 3: the palette finds nothing").doesNotContain(NAME)
            .doesNotContain(peer);
        assertThat(tab(this.keeper, HohenheimSlugs.SERVERS, id, RecordOverview.SLUG).statusCode())
            .as("step 3: its page").isEqualTo(200);
        HttpResponse<String> hidden = tab(this.otherId, HohenheimSlugs.SERVERS, id, RecordOverview.SLUG);
        HttpResponse<String> unknown = tab(this.otherId, HohenheimSlugs.SERVERS, Uuids.v7(), RecordOverview.SLUG);
        assertThat(hidden.statusCode()).as("step 3: as an unknown one").isEqualTo(unknown.statusCode());
        assertThat(hidden.body()).as("step 3: naming nothing").doesNotContain(NAME);

        // 4. An assistant: the code of its host answers the second as a code nobody gave, tool by tool; the first
        //    reads it.
        McpHttpSession mine = assistant(this.keeper);
        McpHttpSession theirs = assistant(this.otherId);
        assertThat(mine.call("list", Map.of("kind", "server")).text()).as("step 4: listed").contains(HOST_CODE);
        assertThat(theirs.call("list", Map.of("kind", "server")).text()).as("step 4: not listed")
            .doesNotContain(HOST_CODE).doesNotContain(NAME);
        for (String tool : List.of("read", "describe", "history", "delete")) {
            McpHttpSession.Answer kept = theirs.call(tool, Map.of("code", HOST_CODE));
            McpHttpSession.Answer none = theirs.call(tool, Map.of("code", UNKNOWN_CODE));
            assertThat(kept.text().replace(HOST_CODE, UNKNOWN_CODE)).as("step 4: %s, as an unknown code", tool)
                .isEqualTo(none.text());
            assertThat(kept.error()).as("step 4: %s", tool).isEqualTo(none.error());
        }

        // 5. With only a kept server the other is offered no move and is offered a join code like anyone; a join is
        //    answered as a code nobody issued. The first hears the reason.
        as(this.second, () -> {
            assertThat(AppMoves.destinations()).as("step 5: no place to move to").isEmpty();
            assertThat(LinkedServers.whyCannotOffer()).as("step 5: nothing said").isNull();
            DomainRefusal taken = assertThrows(DomainRefusal.class, () -> LinkedServers.checkAdd(NAME,
                "https://93.184.216.34"));
            assertThat(taken.reason()).as("step 5: its name is refused as a failed join")
                .isEqualTo(ZenitRefusalReason.OUTCOME_UNKNOWN);
        });
        as(this.first, () -> {
            assertThat(AppMoves.destinations()).as("step 5: here and there").hasSize(2);
            assertThat(LinkedServers.whyCannotOffer()).as("step 5: said").isNotNull();
        });
        assertThat(LinkedServers.whyNoMaster()).as("step 5: on the wire").isEqualTo(JoinRefusal.NO_SUCH_CODE);

        // 6. The link's own work asks nobody who is looking: the sweep checks it and judges it, and it is asked
        //    nothing for others.
        ExecutionIdentity.runAsSystem(OperatorIdentity.PURPOSE, () ->
            assertThat(LinkedServers.sweep()).as("step 6: still checked").isEqualTo(1));
        assertThat(LinkState.of(Objects.requireNonNull(LinkedServers.byId(id)))).as("step 6: and judged")
            .isNotEqualTo(LinkState.REACHABLE);
        assertThat(CheckRounds.askerNames()).as("step 6: it asks for nobody else").doesNotContain(NAME);

        // 7. What the first does with it leaves no name where the second reads what happened, internal records asked
        //    for included; the check itself, which the sweep repeats every minute, writes no history at all.
        Criteria ofIt = Criteria.and(ChangeModel.MODEL.eq(LinkedServerModel.MODEL_ID.toString()),
            ChangeModel.RECORD_ID.eq(id.toString()));
        long before = changes(ofIt);
        assertThat(before).as("step 7: the making of its list is on record").isPositive();
        as(this.first, () -> OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.CHECK,
            CmsPlacementSurface.ADMIN_ACTION).caller(this.first).subjectKeys(List.of(id.toString()))));
        assertThrows(DomainRefusal.class, () -> as(this.second, () -> OperationPipeline.invoke(OperationRequest.of(
            LinkedServerParts.CHECK, CmsPlacementSurface.ADMIN_ACTION).caller(this.second)
            .subjectKeys(List.of(id.toString())))), "step 7: nothing to press for the other");
        assertThat(changes(ofIt)).as("step 7: a check is none").isEqualTo(before);
        LinkedServerModel servers = Models.get(LinkedServerModel.class);
        assertThat(History.ofRecord(servers, id, this.first, null, 20).entries()).as("step 7: told to its person")
            .isNotEmpty();
        assertThat(History.ofRecord(servers, id, this.second, null, 20).entries()).as("step 7: to nobody else")
            .isEmpty();
        List<String> told = History.ofRecord(servers, id, this.first, null, 20).entries().stream()
            .map(entry -> entry.action().id()).toList();
        assertThat(Models.get(ActionModel.class).find().where(ActionModel.ID.in(told))
            .and(Objects.requireNonNull(History.notWithheld(this.second))).count()).as("step 7: nor counted")
            .isZero();
        namesItNowhere("/activity", id, peer);
        for (String action : told) {
            assertThat(page(this.otherId, "/activity?filter.internal=true").body()).as("step 7: internal ones too")
                .doesNotContain(action);
            assertThat(page(this.keeper, "/activity/" + action).statusCode()).as("step 7: its own page")
                .isNotEqualTo(404);
            assertThat(page(this.otherId, "/activity/" + action).statusCode()).as("step 7: no such page")
                .isEqualTo(page(this.otherId, "/activity/" + Uuids.v7()).statusCode());
        }
        assertThat(theirs.call("list", Map.of("kind", "run")).text()).as("step 7: no run of it").doesNotContain(NAME);
        namesItNowhere("/" + HohenheimSlugs.DASHBOARD, id, peer);

        // 8. Who set a shared ban: the ban stays, and the second is not told the server that set it.
        List<String> setBy = List.of(String.valueOf((Object) server.get(LinkedServerModel.REMOTE_TOKEN)));
        as(this.first, () -> assertThat(LinkedServers.namesOf(setBy)).as("step 8: told").containsExactly(NAME));
        as(this.second, () -> assertThat(LinkedServers.namesOf(setBy)).as("step 8: not told").isEmpty());

        // 9. An app both may read moves there: its words, its page and its run name the server to the first, and to
        //    the second "another server", whatever way the name got into the run's words.
        int appId = FixtureRows.application(this.cleanUp, "ledger");
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
            .assign(InstanceModel.MOVE_TO, setBy.getFirst()).assign(InstanceModel.MOVE_TO_NAME, NAME)
            .updateAll();
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(appId));
        as(this.first, () -> assertThat(said(MoveWork.refusal(app))).as("step 9: refused").contains(NAME));
        as(this.second, () -> assertThat(said(MoveWork.refusal(app))).as("step 9: refused, no name")
            .contains("another server").doesNotContain(NAME));
        assertThat(tab(this.otherId, HohenheimSlugs.INSTANCES, appId, RecordOverview.SLUG).body())
            .as("step 9: its page").contains("ledger").doesNotContain(NAME);
        // What its move stamps on it is not in its history, for nobody.
        List<HistoryEntry> ofApp = History.ofRecord(Models.get(InstanceModel.class), appId, this.first, null, 20)
            .entries();
        assertThat(ofApp).as("step 9: its history").isNotEmpty();
        assertThat(ofApp.toString()).as("step 9: its history names no server").doesNotContain(NAME)
            .doesNotContain(setBy.getFirst());
        long run = movedThere(appId);
        for (AccessContext reader : List.of(this.first, this.second)) {
            String words = wordsOf(run, reader);
            if (reader == this.first) {
                assertThat(words).as("step 9: its run").contains(NAME);
            } else {
                assertThat(words).as("step 9: its run, no name").doesNotContain(NAME).isEqualTo("ledger goes to"
                    + " another server" + "Copied to another server" + "another server has no room" + "another server");
            }
        }
        assertThat(theirs.call("list", Map.of("kind", "run")).text()).as("step 9: a tool's list of runs")
            .doesNotContain(NAME);

        // 9b. A view the other saved while they could still see it picks the server: it lists nothing, never the whole
        //     list, and writes no name; so whether they are shown another server beside it or none.
        PanelEntry apps = Objects.requireNonNull(Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.ADMIN))
            .entryBySlug(HohenheimSlugs.APPS));
        String itsSlug = HeldRecords.slugOf(NAME);
        SavedView view = TableViews.saveNamed(this.second, apps, "Over there", false, TableView
            .forPrincipal(this.second.accountId(), apps.id())
            .filter(FilterState.empty().with("server", itsSlug)).build());
        String viewed = "/" + HohenheimSlugs.APPS + "?" + CmsEndpoints.LIST_VIEW_PARAM.getName() + "="
            + TableViews.slug(view);
        assertThat(read(this.otherId, "/" + HohenheimSlugs.APPS)).as("step 9b: the whole list").contains("ledger");
        assertThat(read(this.otherId, viewed)).as("step 9b: shown no server").doesNotContain("ledger")
            .doesNotContain(NAME).doesNotContain(itsSlug);
        UUID beside = plant("Kuifje", "https://kuifje.cluster.test");
        assertThat(read(this.otherId, viewed)).as("step 9b: shown another").doesNotContain("ledger")
            .doesNotContain(NAME).doesNotContain(itsSlug);
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(beside)).delete();

        // 10. What is wrong with it is told to its person alone, never to another administrator or a shared channel;
        //     an open server's alert goes to both.
        long inbox = inboxOf(this.otherId);
        assertThat(Alerts.trySendOf(Objects.requireNonNull(LinkedServers.byId(id)),
            NotificationEvents.LINKED_SERVER_DOWN, Microcopy.literal(NAME + " is down"), null))
            .as("step 10: told to one").isEqualTo(1);
        assertThat(inboxOf(this.otherId)).as("step 10: nothing in the other's inbox").isEqualTo(inbox);
        assertThat(Models.get(NotificationInboxModel.class).find()
            .where(NotificationInboxModel.TITLE.contains(NAME)).count()).as("step 10: in one inbox").isEqualTo(1);

        // 10b. The other changes nothing about it and gets in through nobody: the server is an unknown one, and every
        //      act on the first's account is refused in the same words. The last person stays, and only who sees it
        //      adds somebody, who then finds it and is told.
        String kept = said(AccountSight.refusal());
        assertThatThrownBy(() -> ServerPeople.change(id, this.second, null, List.of(this.otherId), List.of()))
            .as("step 10b: an unknown server").isInstanceOfSatisfying(DomainRefusal.class,
                refused -> assertThat(refused.reason()).isEqualTo(ZenitRefusalReason.NOT_FOUND));
        for (RemoteAccountPolicy.Act act : RemoteAccountPolicy.Act.values()) {
            assertThat(said(RemoteAccountPolicy.keptFrom(this.second, act, List.of(this.keeper)).get(this.keeper)))
                .as("step 10b: %s", act).isEqualTo(kept);
        }
        assertThat(kept).as("step 10b: names nothing").doesNotContain(NAME);
        assertThat(StandIns.eligible(this.otherId, this.keeper)).as("step 10b: standing in").isFalse();
        assertThatThrownBy(() -> ApiKeyService.create(this.second, this.keeper, "theirs", List.of("mcp:read"), null))
            .as("step 10b: a key").isInstanceOf(Violations.class);
        assertThatThrownBy(() -> ServerPeople.change(id, this.first, null, List.of(), List.of(this.keeper)))
            .as("step 10b: the last person").isInstanceOf(DomainRefusal.class);
        String code = codeOf(mine, this.otherId);
        Map<String, Object> adding = Map.of("hohenheim", NAME, "add_people", List.of(code));
        McpHttpSession.Answer unknownName = theirs.call("linked_server_people_set", adding);
        assertThat(unknownName.error()).as("step 10b: by the tool, %s", unknownName.text()).isTrue();
        assertThat(unknownName.text().replace(NAME, "Nowhere")).as("step 10b: as a name nobody has").isEqualTo(
            theirs.call("linked_server_people_set",
                Map.of("hohenheim", "Nowhere", "add_people", List.of(code))).text());
        McpHttpSession.Answer added = mine.call("linked_server_people_set", adding);
        assertThat(added.text()).as("step 10b: added").contains("Test Admin").contains("Other administrator");
        assertThat(factsOf(id, this.first)).as("step 10b: on its history, who and whom").anySatisfy(line ->
            assertThat(line).contains("Other administrator").contains("see " + NAME));
        assertThat(names(ServerSight.shown(this.second))).as("step 10b: found").contains(NAME);
        assertThat(theirs.call("list", Map.of("kind", "server")).text()).as("step 10b: by a tool").contains(HOST_CODE);
        assertThat(inboxOf(this.otherId)).as("step 10b: told").isEqualTo(inbox + 1);
        assertThat(RemoteAccountPolicy.keptFrom(this.second, RemoteAccountPolicy.Act.SIGN_IN_AS,
            List.of(this.keeper))).as("step 10b: sees as much").isEmpty();
        assertThat(Alerts.trySendOf(Objects.requireNonNull(LinkedServers.byId(id)),
            NotificationEvents.LINKED_SERVER_DOWN, Microcopy.literal(NAME + " is down"), null))
            .as("step 10b: both hear").isEqualTo(2);
        // An app's move there is told beside it, keyed on the app: that goes with the sight too.
        assertThat(Alerts.trySendOf(List.of(Objects.requireNonNull(LinkedServers.byId(id))),
            NotificationEvents.APP_MOVE_ADDRESSES, Alerts.about(InstanceModel.MODEL_ID, "AP779"),
            Microcopy.literal("AP779 moved to " + NAME), null)).as("step 10b: a move, to both").isEqualTo(2);
        // One the other had saved goes too: saving keeps an alert, never the right to know of it.
        assertThat(Models.get(NotificationInboxModel.class).find()
            .where(NotificationInboxModel.RECIPIENT.eq(NotificationInboxOwners.userKey(this.otherId)))
            .and(NotificationInboxModel.TITLE.contains(NAME + " is down"))
            .assign(NotificationInboxModel.SAVED_AT, Now.instant()).updateAll()).as("step 10b: saved").isEqualTo(1);
        // Two people added and one taken off is one change: one line of its history and one message name them all.
        UUID third = person("Third Person");
        UUID fourth = person("Fourth Person");
        assertThat(ServerPeople.change(id, this.first, null, List.of(third, fourth), List.of(this.otherId)))
            .as("step 10b: taken off").isTrue();
        assertThat(factsOf(id, this.first)).as("step 10b: that too, in one line").anySatisfy(line -> assertThat(line)
            .contains("lets Fourth Person, Third Person see " + NAME + ", and took Other administrator off"));
        assertThat(inboxOf(third)).as("step 10b: whoever is new is told once").isEqualTo(1);
        assertThat(ServerPeople.change(id, this.first, null, List.of(), List.of(third, fourth)))
            .as("step 10b: both taken off at once").isTrue();
        assertThat(factsOf(id, this.second)).as("step 10b: read by its people alone").isEmpty();
        assertThat(page(this.otherId, "/activity?filter.internal=true").body()).as("step 10b: nor in the log")
            .doesNotContain(NAME).doesNotContain("Other administrator off");
        assertThat(names(ServerSight.shown(this.second))).as("step 10b: gone again").doesNotContain(NAME);
        assertThat(inboxOf(this.otherId)).as("step 10b: the alert taken back, both changes told")
            .isEqualTo(inbox + 2);

        // 10c. The log of what was sent: a delivery about the server, or naming it in a copy to a channel, is in no
        //      list, count, page, code or history of the other's, whoever it went to; any other delivery is.
        List<Integer> before10c = deliveriesNaming(id);
        assertThat(before10c).as("step 10c: to both").hasSizeGreaterThan(4);
        Alerts.send(NotificationEvents.SITE_DOWN, Alerts.INSTALLATION, Microcopy.literal("A site is down, says "
            + NAME), null);
        List<Integer> about = deliveriesNaming(id);
        assertThat(about).as("step 10c: by name alone").hasSizeGreaterThan(before10c.size());
        Alerts.send(NotificationEvents.DISK_FULL, Alerts.INSTALLATION, Microcopy.literal("A full disk"), null);
        // One whose content is no longer kept still says that there is a linked server.
        assertThat(Models.get(DeliveryModel.class).find().where(DeliveryModel.ID.in(before10c))
            .and(DeliveryModel.NOTIFICATION_KEY.eq("hohenheim:linked_server_down"))
            .assign(DeliveryModel.PAYLOAD, "{}").assign(DeliveryModel.CONTENT_REMOVED_AT, Now.instant()).updateAll())
            .as("step 10c: content removed").isPositive();
        AccessContext firstNow = AccessContext.detached(new UserPrincipal(this.keeper, "Test Admin"));
        AccessContext secondNow = AccessContext.detached(new UserPrincipal(this.otherId, "Other administrator"));
        List<RecordSource<?>> logs = RecordSourceRegistry.INSTANCE.all().stream()
            .filter(source -> source.modelId().equals(DeliveryModel.MODEL_ID)).toList();
        assertThat(logs).as("step 10c: the sources of deliveries").isNotEmpty();
        for (RecordSource<?> log : logs) {
            assertThat(log.existingIds(about, firstNow)).as("step 10c: %s, to its person", log.id())
                .containsExactlyInAnyOrderElementsOf(about);
            assertThat(log.existingIds(about, secondNow)).as("step 10c: %s, to the other", log.id()).isEmpty();
        }
        int lists = 0;
        for (Panel panel : PanelRegistry.all()) {
            for (PanelEntry log : panel.entries()) {
                if (!DeliveryModel.MODEL_ID.equals(log.id())) {
                    continue;
                }
                lists++;
                assertThat(read(this.keeper, "/" + log.slug())).as("step 10c: its person's list")
                    .contains("linked_server_down").contains("disk_full");
                assertThat(read(this.otherId, "/" + log.slug())).as("step 10c: the other's list")
                    .contains("disk_full").doesNotContain("linked_server").doesNotContain(NAME);
                int nobodys = tab(this.otherId, log.slug(), 99_999_999, RecordOverview.SLUG).statusCode();
                for (int delivery : about) {
                    assertThat(tab(this.keeper, log.slug(), delivery, RecordOverview.SLUG).statusCode())
                        .as("step 10c: its page").isEqualTo(200);
                    for (String tab : List.of(RecordOverview.SLUG, "history")) {
                        assertThat(tab(this.otherId, log.slug(), delivery, tab).statusCode())
                            .as("step 10c: no page, %s", tab).isEqualTo(nobodys).isNotEqualTo(200);
                    }
                }
                String retry = CmsRoutes.invoke(panel.slug(), log.slug(),
                    HohenheimPanel.deliveryAdmin().retryDelivery().id()).toUrl() + "?ids=";
                assertThat(ClusterJourneys.pressed(this.otherId, APP.port(), retry + about.getFirst()).statusCode())
                    .as("step 10c: nothing to send again").isEqualTo(ClusterJourneys.pressed(this.otherId, APP.port(),
                        retry + 99_999_999).statusCode()).isNotEqualTo(200);
            }
        }
        assertThat(lists).as("step 10c: the lists of deliveries").isPositive();
        assertThat(mine.call("list", Map.of("kind", "delivery")).text()).as("step 10c: a tool, to its person")
            .contains("linked_server_people").contains("disk_full");
        assertThat(theirs.call("list", Map.of("kind", "delivery")).text()).as("step 10c: a tool, to the other")
            .contains("disk_full").doesNotContain("linked_server");
        String nd = RecordCodes.codeUnjudged(DeliveryModel.MODEL_ID, String.valueOf(about.getFirst()));
        for (String tool : List.of("read", "history", "delivery_retry")) {
            assertThat(theirs.call(tool, Map.of("code", nd)).text().replace(nd, "ND99999999"))
                .as("step 10c: %s, as an unknown code", tool)
                .isEqualTo(theirs.call(tool, Map.of("code", "ND99999999")).text());
        }
        // Nor does the installation-wide log tell of them, or of the inbox items they became.
        List<String> items = Models.get(NotificationInboxModel.class).find()
            .where(NotificationInboxModel.TITLE.contains(NAME)).all().stream()
            .map(item -> String.valueOf((Object) item.get(NotificationInboxModel.ID))).toList();
        for (Map.Entry<Identifier, List<String>> sent : Map.of(DeliveryModel.MODEL_ID,
                about.stream().map(String::valueOf).toList(), NotificationInboxModel.MODEL_ID, items).entrySet()) {
            Criteria sending = Criteria.and(ChangeModel.MODEL.eq(sent.getKey().toString()),
                ChangeModel.RECORD_ID.in(sent.getValue()));
            assertThat(changes(sending)).as("step 10c: %s is on record", sent.getKey()).isPositive();
            List<String> acts = Models.get(ChangeModel.class).find().where(sending).all().stream()
                .map(change -> change.get(ChangeModel.ACTION_ID)).distinct().toList();
            assertThat(Models.get(ActionModel.class).find().where(ActionModel.ID.in(acts))
                .and(Objects.requireNonNull(History.notWithheld(secondNow))).count())
                .as("step 10c: %s is told to nobody else", sent.getKey()).isZero();
        }

        // 11. Another server this one manages is never told its name, which this server itself still knows: not when
        //     it asks for a Git connection of it, nor when an app moves from there to it.
        Row other = Objects.requireNonNull(LinkedServers.byId(plant("Kuifje", "https://kuifje.cluster.test")));
        String git = "G" + CodeGrants.grant(Models.get(LinkedServerModel.class).getResolvedDatasource(), peer,
            List.of(new CodeWant("G", 0, 1))).getFirst().first();
        Map<String, Object> renewal = Map.of("code", git, "ticket", "a ticket", "half", "a half");
        assertThat(refusalOf(ConnectionHandOvers.renewAsked(null, renewal))).as("step 11: here").contains(NAME);
        assertThat(refusalOf(ConnectionHandOvers.renewAsked(other, renewal))).as("step 11: to another server")
            .contains("another server").doesNotContain(NAME);
        tells(ClusterRecords.peerKey(other), Models.get(InstanceModel.class), app, "AP779");
        PeerCalls.Call move = new PeerCalls.Call(CarriedOperations.SURFACE, Map.of("operation",
            InstanceOperations.MOVE_TO_SERVER.id().toString(), "invocation", Uuids.v7().toString(), "subject",
            String.valueOf(appId), "input", Map.of("values", Map.of(InstanceOperations.TARGET_SERVER.getName(),
                NAME))), this.first, true);
        // It answers while the move is ordered, and no more once the ticket is asked for.
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
            .assign(LinkedServerModel.LAST_FAILURE, (Object) null).assign(LinkedServerModel.LAST_SEEN_AT, Now.instant())
            .updateAll();
        AppMoveOrders.Ordered ordered = AppMoveOrders.orderFor(other, move);
        LinkedServers.check(Objects.requireNonNull(LinkedServers.byId(id)));
        assertThat(ordered.id()).as("step 11: ordered, %s", said(ordered.refusal())).isNotNull();
        assertThat(String.valueOf(AppMoveOrders.bodySent(ordered.id(), move))).as("step 11: the call sent there")
            .contains("another server").doesNotContain(NAME);
        AppMoveOrders.Order order = Objects.requireNonNull(AppMoveOrders.of(ordered.id(),
            String.valueOf((Object) other.get(LinkedServerModel.ID))));
        assertThat(refusalOf(AppMoveOrders.asked(order, Map.of("op", AppMoveOrders.OP_TICKET, "code", "AP779",
            "server", "another server")))).as("step 11: its ticket, the server not answering")
            .contains("another server").doesNotContain(NAME);

        // 11b. Nor is it told, in the minute's status, where this one answers or what it holds, while an open server
        //      beside it is told: only a bare address to spare. A ban of it is refused in the words of any address this
        //      server needs.
        Row feeny = Objects.requireNonNull(LinkedServers.byId(plant("Feeny", "https://feeny.cluster.test")));
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
            .assign(LinkedServerModel.BASE_URL, ELSEWHERE).updateAll();
        SiblingWire.holds(Objects.requireNonNull(LinkedServers.byId(id)), List.of("2a01:4f8:1:2::1/64"));
        SiblingWire.holds(feeny, List.of("2a01:4f8:1:3::1/64"));
        assertThat(SiblingWire.toldTo(other)).as("step 11b: the others").isEqualTo(List.of("https://feeny.cluster.test"));
        assertThat(String.valueOf(SiblingWire.siblingsHold(other))).as("step 11b: what they hold")
            .contains("2a01:4f8:1:3:").doesNotContain("2a01:4f8:1:2:").doesNotContain("93.184.216.34");
        LinkedServerHostnames.INSTANCE.refresh();
        assertThat(SiblingWire.spared(other)).as("step 11b: what to spare").isEqualTo(List.of("93.184.216.34/32"));
        assertThat(String.valueOf(LinkedServers.ownStatus(other))).as("step 11b: all it is told").doesNotContain(NAME);
        assertThat(theirs.call("ban_set", Map.of("ip", "93.184.216.34", "duration", "1h")).text())
            .as("step 11b: a ban of it").contains("an address this server works with").doesNotContain(NAME);
        // Spared, yet its requests are drawn and counted as any visitor's until it is open to all.
        assertThat(ProtectedVisitors.protects("93.184.216.34")).as("step 11b: spared here").isTrue();
        assertThat(ProtectedVisitors.isOurServer("93.184.216.34")).as("step 11b: a visitor on the map").isFalse();
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(feeny.get(LinkedServerModel.ID)))
            .delete();

        // 11c. Opened, it asks an address for others and saw it stop answering; kept again, the other servers ask that
        //      address, and who asked before is said to its person alone.
        assertThat(ServerPeople.change(id, this.first, false, List.of(), List.of())).as("step 11c: open").isTrue();
        LinkedServerHostnames.INSTANCE.refresh();
        assertThat(ProtectedVisitors.isOurServer("93.184.216.34")).as("step 11c: open, one of ours").isTrue();
        Row nas = Models.get(WatchedThingModel.class).createEmptyRow();
        nas.set(WatchedThingModel.KIND, "web");
        nas.set(WatchedThingModel.NAME, "NAS");
        nas.set(WatchedThingModel.ADDRESS, "http://nas.example.be/");
        nas.set(WatchedThingModel.ASKED_FROM, NAME);
        Models.get(WatchedThingModel.class).save(nas);
        UUID thing = nas.get(WatchedThingModel.ID);
        Row outage = Models.get(SiteOutageModel.class).createEmptyRow();
        outage.set(SiteOutageModel.WATCHED_THING_ID, thing);
        outage.set(SiteOutageModel.OPEN_KEY, CheckTarget.thingKey(thing));
        outage.set(SiteOutageModel.ASKED_BY, NAME);
        outage.set(SiteOutageModel.DOWN_SINCE, Now.instant());
        outage.set(SiteOutageModel.DOWN_ALERTED_AT, Now.instant());
        Models.get(SiteOutageModel.class).save(outage);
        Map<String, Object> asked = Map.of("codes",
            List.of(RecordCodes.codeUnjudged(WatchedThingModel.MODEL_ID, thing.toString())));
        assertThat(theirs.call("read", asked).text()).as("step 11c: open, told to all").contains(NAME);
        assertThat(ServerPeople.change(id, this.first, true, List.of(), List.of())).as("step 11c: kept").isTrue();
        LinkedServerHostnames.INSTANCE.refresh();
        assertThat(ProtectedVisitors.isOurServer("93.184.216.34")).as("step 11c: kept, a visitor").isFalse();
        assertThat((String) Models.get(WatchedThingModel.class).findById(thing).get(WatchedThingModel.ASKED_FROM))
            .as("step 11c: asked by whoever can").isNull();
        assertThat(mine.call("read", asked).text()).as("step 11c: to its person").contains(NAME);
        assertThat(theirs.call("read", asked).text()).as("step 11c: to the other").contains("another server has had")
            .doesNotContain(NAME);
        Models.get(SiteOutageModel.class).find().where(SiteOutageModel.WATCHED_THING_ID.eq(thing)).delete();
        Models.get(WatchedThingModel.class).find().where(WatchedThingModel.ID.eq(thing)).delete();

        // 12. Removed, nobody can be shown any more to be allowed to know it: the words kept of it name it to nobody,
        //     its person included. An open server of that name later is named again.
        LinkedServers.remove(server);
        for (AccessContext reader : List.of(this.first, this.second)) {
            assertThat(wordsOf(run, reader)).as("step 12: its run").contains("another server").doesNotContain(NAME);
            as(reader, () -> assertThat(said(MoveWork.movedTo(app))).as("step 12: the app").isEqualTo("another server"));
            assertThat(said(ServerSight.askersTold(reader).apply(Microcopy.literal(NAME)))).as("step 12: who asked")
                .isEqualTo("another server");
        }
        assertThat(theirs.call("list", Map.of("kind", "run")).text()).as("step 12: a tool's list of runs")
            .doesNotContain(NAME);
        namesItNowhere("/activity", id, peer);
        plant(NAME, "https://seven.cluster.test");
        assertThat(wordsOf(run, this.second)).as("step 12: an open one of that name").contains(NAME);
    }

    /** One way for another administrator to become, change or end the account of somebody who sees more. */
    private interface Way {
        /** @return the words of the answer, null where a way only has to change nothing */
        String tried(KeptServerJourneyTest test, McpHttpSession assistant, String code) throws Exception;
    }

    private static Arguments way(String name, Way way) {
        return Arguments.of(name, way);
    }

    private static Way tool(String tool, Map<String, Object> arguments) {
        return (test, assistant, code) -> {
            Map<String, Object> given = new HashMap<>(arguments);
            given.put("code", code);
            McpHttpSession.Answer answer = assistant.call(tool, given);
            assertThat(answer.error()).as("refused: %s", answer.text()).isTrue();
            return answer.text();
        };
    }

    private static Way button(Operation<?, ?, ?> operation) {
        return (test, assistant, code) -> ClusterJourneys.pressed(test.otherId, APP.port(), test.address(operation))
            .body();
    }

    static Stream<Arguments> ways() {
        return Stream.of(
            way("tool: a right taken", tool("person_set", Map.of("clear", List.of("*")))),
            way("tool: a right given", tool("person_set", Map.of("allow", List.of(
                AuthEndpoints.PERM_SESSIONS_REVOKE.value())))),
            way("tool: no roles", tool("person_set", Map.of("deny", List.of(AuthEndpoints.PERM_USERS_EDIT.value())))),
            way("tool: another address", tool("person_set", Map.of("email", "mine@hohenheim.local"))),
            way("tool: another name", tool("person_set", Map.of("name", "Somebody"))),
            way("tool: switched off", tool("person_set", Map.of("enabled", false))),
            way("tool: a password", tool("person_reset", Map.of("what", "password"))),
            way("tool: signed out", tool("person_reset", Map.of("what", "sign_out_everywhere"))),
            way("tool: ended", tool("delete", Map.of())),
            way("panel: a password", button(AuthAdminOperations.SET_PASSWORD)),
            way("panel: switched off", button(AuthAdminOperations.TOGGLE_ENABLED)),
            way("panel: signed out", button(AuthAdminOperations.LOGOUT_EVERYWHERE)),
            way("panel: ended", button(AuthAdminOperations.DELETE_USER)),
            way("tool: the sign-in pointed elsewhere", (test, assistant, code) -> {
                McpHttpSession.Answer answer = assistant.call("settings_signin_set", Map.of("endpoint", ELSEWHERE));
                assertThat(answer.error()).as("refused: %s", answer.text()).isTrue();
                return answer.text();
            }),
            way("panel: the sign-in pointed elsewhere", (test, assistant, code) -> {
                HttpResponse<String> answer = ClusterJourneys.posted(test.otherId, APP.port(), "/admin/settings",
                    "signin.auth_proteus.endpoint=" + ELSEWHERE + "&signin.auth_proteus.endpoint__base=");
                assertThat(answer.statusCode()).as("the page comes back, unsaved").isEqualTo(422);
                return answer.body();
            }),
            way("a new key", (test, assistant, code) -> refusal(() -> ApiKeyService.create(test.second, test.keeper,
                "theirs", List.of("mcp:read"), null))),
            way("an invitation to their address", (test, assistant, code) -> {
                assistant.call("person_set", Map.of("email", test.keeperAddress(), "name", "Again", "invite", true));
                return null;
            }),
            way("standing in", (test, assistant, code) -> {
                ClusterJourneys.pressed(test.otherId, APP.port(), test.address(StandInOperations.ACT_AS_START));
                assertThat(StandIns.eligible(test.otherId, test.keeper)).isFalse();
                return null;
            }),
            way("merged into one's own", (test, assistant, code) -> merged(test, test.keeper, test.otherId)),
            way("one's own merged into it", (test, assistant, code) -> merged(test, test.otherId, test.keeper)),
            way("API: the panel's button by a key", (test, assistant, code) -> {
                assertThat(test.byKey(test.address(AuthAdminOperations.SET_PASSWORD))).as("no key presses a button")
                    .isIn(302, 303, 401, 403);
                return null;
            }));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ways")
    void nobodyGetsInThroughTheAccountOfWhoSeesMore(String name, Way way) throws Exception {
        UUID id = plant(NAME, "https://seven.cluster.test");
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
            .assign(LinkedServerModel.KEPT_SINCE, Now.instant()).updateAll();
        ServerSight.keepNew(id, this.first);
        McpHttpSession theirs = assistant(this.otherId);
        String code = codeOf(theirs, this.keeper);
        this.signsInThroughProteus();
        String before = this.accountKept();

        String words = way.tried(this, theirs, code);

        assertThat(this.accountKept()).as("nothing of the account changed").isEqualTo(before);
        assertThat(names(ServerSight.shown(this.second))).as("the server stays unknown").isEmpty();
        assertThat(names(ServerSight.shown(this.first))).as("and known to its person").containsExactly(NAME);
        if (words != null) {
            assertThat(words).as("the one refusal").contains(said(AccountSight.refusal())).doesNotContain(NAME);
        }
    }

    /** @return the code a person's own address finds them under, as an administrator's assistant is told it */
    private static String codeOf(McpHttpSession assistant, UUID account) {
        String address = Objects.requireNonNull(Models.get(UserModel.class).findById(account)).get(UserModel.EMAIL);
        String found = assistant.call("list", Map.of("kind", "user", "search", address)).text();
        Matcher code = Pattern.compile("\\bU\\d+\\b").matcher(found);
        assertThat(code.find()).as("a code in: %s", found).isTrue();
        return code.group();
    }

    private String address(Operation<?, ?, ?> operation) {
        return CmsRoutes.invoke(HohenheimSlugs.ADMIN, AuthAdminParts.USERS_SLUG, operation.id()).toUrl() + "?ids="
            + this.keeper;
    }

    private String keeperAddress() {
        return Objects.requireNonNull(Models.get(UserModel.class).findById(this.keeper)).get(UserModel.EMAIL);
    }

    /** The first is linked at the realm people sign in at, so whoever points that elsewhere signs in as them. */
    private void signsInThroughProteus() {
        ExternalIdentityModel identities = Models.get(ExternalIdentityModel.class);
        Row link = identities.createEmptyRow();
        link.set(ExternalIdentityModel.PROVIDER_SLUG, ProteusSignIn.SLUG);
        link.set(ExternalIdentityModel.SUBJECT, "kept-server");
        link.set(ExternalIdentityModel.USER_ID, this.keeper);
        link.set(ExternalIdentityModel.LINKED_AT, Now.instant());
        link.set(ExternalIdentityModel.UPDATED_AT, Now.instant());
        identities.save(link);
        this.cleanUp.push(() -> identities.find().where(ExternalIdentityModel.SUBJECT.eq("kept-server")).delete());
    }

    /** @return everything of the first's account another could change and what signs them in, in one text */
    private String accountKept() {
        Row user = Objects.requireNonNull(Models.get(UserModel.class).findById(this.keeper));
        return user.get(UserModel.EMAIL) + " " + user.get(UserModel.DISPLAY_NAME) + " " + user.get(UserModel.ENABLED)
            + " " + Models.get(PasswordModel.class).find().noCache().where(PasswordModel.USER_ID.eq(this.keeper)).all()
                .stream().map(row -> String.valueOf((Object) row.get(PasswordModel.HASH))).toList()
            + " " + Models.get(GrantModel.class).find().noCache().where(GrantModel.SUBJECT_ID.eq(this.keeper)).all()
                .stream().map(row -> row.get(GrantModel.PERMISSION) + "=" + row.get(GrantModel.VALUE)).sorted().toList()
            + " " + Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.AuthProteus.ENDPOINT);
    }

    private int byKey(String address) throws Exception {
        String key = ApiKeyService.create(this.second, this.otherId, "by key", List.of("*"), null).plaintext();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + APP.port() + address))
                .header("Authorization", "Bearer " + key).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
        }
    }

    /** @return what refuses a merge of the two accounts, as its dry run says it */
    private static String merged(KeptServerJourneyTest test, UUID from, UUID into) {
        List<Microcopy> refusals = new ArrayList<>();
        as(test.second, () -> {
            IdentityMerge.Pair pair = new IdentityMerge.Pair(from, into);
            IdentityMerge dry = IdentityMerge.prepare(Models.get(UserModel.class).getResolvedDatasource(),
                List.of(pair), true);
            AccountReferences.merge(dry, pair);
            refusals.addAll(dry.refusals());
        });
        return refusals.stream().map(KeptServerJourneyTest::said).toList().toString();
    }

    private static String refusal(ThrowableAssert.ThrowingCallable refused) {
        Violations thrown = catchThrowableOfType(Violations.class, refused);
        assertThat((Throwable) thrown).as("refused").isNotNull();
        return thrown.all().stream().map(each -> said(each.message())).toList().toString();
    }

    private static String refusalOf(Map<String, Object> answer) {
        return said(StoredRefusalWords.read(String.valueOf(answer.get("refusal"))));
    }

    /** @return the words of a run as this reader is told them */
    private static String wordsOf(long run, AccessContext reader) {
        OperationRun read = Objects.requireNonNull(OperationRuns.of(run, reader));
        return said(read.lead()) + said(read.stepDetail(0)) + said(read.outcome()) + said(read.title());
    }

    /** @return what a page of the panel says to its reader, its addresses and data left out */
    private String read(UUID account, String path) {
        HttpResponse<String> page = page(account, path);
        assertThat(page.statusCode()).as("%s", path).isEqualTo(200);
        return page.body().replaceAll("(?s)<script.*?</script>|<style.*?</style>|<[^>]*>", " ");
    }

    private void namesItNowhere(String path, UUID id, String peer) {
        HttpResponse<String> page = page(this.otherId, path);
        assertThat(page.statusCode()).as("%s", path).isEqualTo(200);
        assertThat(page.body()).as("%s names it nowhere", path).doesNotContain(NAME).doesNotContain("seven.cluster")
            .doesNotContain(id.toString()).doesNotContain(peer).doesNotContain(HOST_CODE);
    }

    private String found(UUID account) {
        return ClusterJourneys.as(account, APP.port(), CmsEndpoints.PALETTE_RECORDS
            .with(CmsEndpoints.PANEL_PARAM, HohenheimSlugs.ADMIN).with(CmsEndpoints.PALETTE_QUERY_PARAM, NAME)
            .toUrl()).body();
    }

    private static long inboxOf(UUID account) {
        return Models.get(NotificationInboxModel.class).find()
            .where(NotificationInboxModel.RECIPIENT.contains(account.toString())).count();
    }

    /** @return the ids of the deliveries that hold the server's id or its name, whoever they went to */
    private static List<Integer> deliveriesNaming(UUID server) {
        return Models.get(DeliveryModel.class).find().noCache().where(Criteria.or(
                DeliveryModel.PAYLOAD.icontains(server.toString()), DeliveryModel.PAYLOAD.icontains(NAME))).all()
            .stream().map(delivery -> delivery.get(DeliveryModel.ID)).toList();
    }

    private static String said(Microcopy words) {
        return words == null ? "" : words.resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    /** @return the id of an ended run of the app's move there, whose words name it as a message, a value and a text */
    private static long movedThere(int appId) {
        Operation<?, ?, ?> move = Objects.requireNonNull(Operations.registry().get(
            HohenheimIds.id("move_instance_to_server")));
        OperationRunModel runs = Models.get(OperationRunModel.class);
        Row run = runs.createEmptyRow();
        run.set(OperationRunModel.OPERATION, move.id().toString());
        run.set(OperationRunModel.INVOCATION_ID, Uuids.v7());
        run.set(OperationRunModel.SUBJECT_TYPE, move.subjectType().id().toString());
        run.set(OperationRunModel.SUBJECT_KEY, String.valueOf(appId));
        run.set(OperationRunModel.STATUS, OperationRunStatus.FAILED.storageKey());
        run.set(OperationRunModel.STARTED_AT, Now.instant());
        run.set(OperationRunModel.ENDED_AT, Now.instant());
        run.set(OperationRunModel.LEAD, Zenit.DRY.stringify(Microcopy.literal("ledger goes to " + NAME)));
        run.set(OperationRunModel.STEP_DETAILS, Zenit.DRY.stringify(Map.of("0", Microcopy.literal(
            "Copied to " + NAME))));
        run.set(OperationRunModel.OUTCOME, Zenit.DRY.stringify(Microcopy.literal(NAME + " has no room")));
        run.set(OperationRunModel.TITLE, Zenit.DRY.stringify(Microcopy.literal(NAME)));
        runs.save(run);
        return run.get(OperationRunModel.ID);
    }

    /** @return the lines of a server's history as this reader is told them */
    private static List<String> factsOf(UUID id, AccessContext reader) {
        return History.ofRecord(Models.get(LinkedServerModel.class), id, reader, null, 50).entries().stream()
            .map(entry -> HistoryText.heading(entry, reader).text()
                + entry.changes().stream().map(change -> said(HistoryText.change(change, reader))).toList()).toList();
    }

    private static long changes(Criteria about) {
        return Models.get(ChangeModel.class).find().where(about).count();
    }

    private static List<String> names(List<Row> servers) {
        return servers.stream().map(server -> server.get(LinkedServerModel.NAME)).toList();
    }

    private static void as(AccessContext caller, Runnable work) {
        ExecutionIdentity.run(ExecutionIdentity.caller(caller, CallerChannel.of(caller)), work);
    }

    private static HttpResponse<String> page(UUID account, String path) {
        return ClusterJourneys.as(account, APP.port(), "/admin" + path);
    }

    private static HttpResponse<String> tab(UUID account, String entry, Object key, String tab) {
        return ClusterJourneys.as(account, APP.port(), CmsRoutes.subpage(HohenheimSlugs.ADMIN, entry, key, tab).toUrl());
    }

    private static McpHttpSession assistant(UUID account) throws Exception {
        AccessContext person = AccessContext.detached(new UserPrincipal(account, "assistant"));
        CredentialPresets.Preset preset = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME)
            .credentialPreset(person));
        String key = ApiKeyService.create(person, account, "kept-server", ApiKeyService.presetScopes(person, preset),
            null).plaintext();
        return McpHttpSession.open(McpHttpSession.endpoint(APP.port(), HohenheimMcpModule.SERVER_NAME),
            "Authorization", "Bearer " + key);
    }

    /** The server told of one host: this server's own record, under its key there and a code of its own. */
    private static void tellsOneHost(String peer) {
        HostModel hosts = Models.get(HostModel.class);
        tells(peer, hosts, Objects.requireNonNull(hosts.findById(HostModel.localHostId())), HOST_CODE);
    }

    /** The server told of one record: this server's own, under its key there and a code of its own. */
    private static void tells(String peer, Model model, Row own, String code) {
        String key = String.valueOf((Object) own.get(model.getPrimaryKeyField()));
        String document = Zenit.DRY.toJson(StoredDocumentValues.portableDocument(
            model, own, model.getResolvedDatasource()));
        PeerRecords.sync(peer, new PeerWire() {
            @Override
            public Map<Identifier, Long> generations() {
                return Map.of(model.getModelId(), 1L);
            }

            @Override
            public SharedRowsPage rows(Identifier asked, String after, int limit) {
                return new SharedRowsPage(1L, 1L, List.of(new SharedRow(
                    key, code, NAME, document)), null);
            }
        });
    }

    /** The recovery archive holds the key of every linked server: while one is kept, only a sealed archive is made. */
    @Test
    void theRecoveryArchiveHandsNobodyAKeptServersKey() {
        SettingDefinition<Boolean> on = HohenheimSettings.Database.CONTROL_PLANE_PASSPHRASE_ON;
        SettingDefinition<String> passphrase = HohenheimSettings.Database.CONTROL_PLANE_PASSPHRASE;
        this.cleanUp.push(() -> {
            Zenit.SETTINGS_VALUES.setValue(on, false);
            Zenit.SETTINGS_VALUES.setValue(passphrase, null);
        });

        // 1. An open linked server asks nothing: the passphrase stays a choice, and any administrator makes it.
        UUID id = plant(NAME, "https://seven.cluster.test");
        assertThat(KeptArchive.refusal()).as("step 1: nothing is kept").isNull();

        // 2. Kept to the first, an archive in the clear is refused, in words that name nothing.
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
            .assign(LinkedServerModel.KEPT_SINCE, Now.instant()).updateAll();
        ServerSight.keepNew(id, this.first);
        assertThat(KeptArchive.refusal()).as("step 2: in the clear").isNotNull();
        assertThat(String.valueOf(KeptArchive.refusal())).as("step 2: without its name").doesNotContain(NAME);

        // 3. The second administrator seals it with no passphrase of his own; the first does, and it is made again.
        as(this.second, () -> assertThatThrownBy(() -> Zenit.SETTINGS_VALUES.setValue(passphrase, "his own"))
            .as("step 3: not by whom it is kept from").isInstanceOf(RuntimeException.class));
        as(this.first, () -> {
            Zenit.SETTINGS_VALUES.setValue(passphrase, "kept elsewhere");
            Zenit.SETTINGS_VALUES.setValue(on, true);
        });
        assertThat(KeptArchive.refusal()).as("step 3: sealed").isNull();

        // 4. Nor does the second take the seal off again.
        as(this.second, () -> assertThatThrownBy(() -> Zenit.SETTINGS_VALUES.setValue(on, false))
            .as("step 4: the switch").isInstanceOf(RuntimeException.class));
        assertThat(Zenit.SETTINGS_VALUES.getValue(on)).as("step 4: as it was").isTrue();
    }

    /** Root in a privileged system container is close to root on the machine, which holds a kept server's key. */
    @Test
    void aPrivilegedContainerIsMadeByWhoSeesEveryLinkedServer() throws Exception {
        int host = HostFixtures.admittedIncusHost("kept-incus");
        String code = RecordCodes.codeUnjudged(HostModel.MODEL_ID, String.valueOf(host));
        InstanceModel apps = Models.get(InstanceModel.class);
        this.cleanUp.push(() -> HardDeletes.where(apps, InstanceModel.HOST_ID.eq(host)));
        McpHttpSession mine = assistant(this.keeper);
        McpHttpSession theirs = assistant(this.otherId);
        Map<String, Object> asked = Map.of("host", code, "image", "images:debian/12", "privileged", true);

        // 1. While a linked server is open to every administrator, each of them makes one.
        UUID id = plant(NAME, "https://seven.cluster.test");
        assertThat(theirs.call("app_system_container_set", named(asked, "kept-before")).error())
            .as("step 1: nothing is kept").isFalse();

        // 2. Kept to the first, the second makes none, and the refusal says why without a name.
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(id))
            .assign(LinkedServerModel.KEPT_SINCE, Now.instant()).updateAll();
        ServerSight.keepNew(id, this.first);
        McpHttpSession.Answer refused = theirs.call("app_system_container_set", named(asked, "kept-refused"));
        assertThat(refused.error()).as("step 2: refused").isTrue();
        assertThat(refused.text()).as("step 2: in words, on the setting").contains("privileged")
            .contains("made by an administrator who sees all of it").doesNotContain(NAME);
        assertThat(apps.find().where(InstanceModel.NAME.eq("kept-refused")).count()).as("step 2: none is made")
            .isZero();

        // 3. An ordinary one is his to make, and stays ordinary; the one made before can still be changed.
        assertThat(theirs.call("app_system_container_set", Map.of("name", "kept-plain", "host", code, "image",
            "images:debian/12")).error()).as("step 3: an ordinary one").isFalse();
        Row plain = apps.find().where(InstanceModel.NAME.eq("kept-plain")).first();
        String plainCode = codeOf(plain);
        assertThat(theirs.call("app_system_container_set", Map.of("code", plainCode, "privileged", true)).text())
            .as("step 3: not made privileged").contains("made by an administrator who sees all of it");
        Row before = apps.find().where(InstanceModel.NAME.eq("kept-before")).first();
        assertThat(theirs.call("app_system_container_set", Map.of("code", codeOf(before), "memory_limit_mb",
            1024)).error()).as("step 3: changed").isFalse();

        // 4. Whoever sees every linked server makes it privileged.
        assertThat(mine.call("app_system_container_set", Map.of("code", plainCode, "privileged", true)).error())
            .as("step 4: by its person").isFalse();
    }

    private static String codeOf(Row app) {
        return RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf((Object) app.get(InstanceModel.ID)));
    }

    private static Map<String, Object> named(Map<String, Object> asked, String name) {
        Map<String, Object> named = new HashMap<>(asked);
        named.put("name", name);
        return named;
    }

    /** A managed server that lets its master only look: what it answers, and what its master then offers. */
    @Test
    void aManagedServerLetsItsMasterOnlyLook() throws Exception {
        SettingDefinition<Boolean> onlyLooks = HohenheimSettings.Cluster.MASTER_ONLY_LOOKS;
        this.cleanUp.push(() -> Zenit.SETTINGS_VALUES.setValue(onlyLooks, false));

        // 1. This server under a master: off, no call is refused for it.
        String key = SecureTokens.randomToken(32);
        UUID master = plant("Master", "https://master.cluster.test");
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(master))
            .assign(LinkedServerModel.ROLE, LinkRole.MANAGED_BY.token())
            .assign(LinkedServerModel.LINK_KEY_DIGEST, LinkedServers.digestOf(key)).updateAll();
        assertThat(asked(ClusterEndpoints.CALL, key).statusCode()).as("step 1: a call is read").isEqualTo(400);
        assertThat(asked(ClusterEndpoints.STATUS, key).body()).as("step 1: said").contains("\"only_look\":false");

        // 2. On, every call but the ones that show is refused before it is read, whatever it is; one added later too,
        //    until it is named here and in MasterReach. A stranger's key hears nothing of it.
        Zenit.SETTINGS_VALUES.setValue(onlyLooks, true);
        Set<String> answered = new TreeSet<>();
        for (Field field : ClusterEndpoints.class.getFields()) {
            if (!(field.get(null) instanceof Endpoint<?> endpoint) || endpoint == ClusterEndpoints.JOIN
                    || endpoint == ClusterEndpoints.LEAVE) {
                continue;
            }
            HttpResponse<String> answer = asked(endpoint, key);
            if (answer.statusCode() != 422) {
                answered.add(endpoint.toUrl());
                continue;
            }
            assertThat(answer.body()).as("step 2: %s", endpoint.toUrl()).contains("only_look");
            assertThat(asked(endpoint, "a-strangers-key").statusCode()).as("step 2: a stranger at %s", endpoint.toUrl())
                .isEqualTo(401);
        }
        assertThat(answered).as("step 2: what a master that may only look is answered").containsExactly(
            "/api/cluster/codes/granted", "/api/cluster/generations", "/api/cluster/move/abort",
            "/api/cluster/move/landing", "/api/cluster/rows", "/api/cluster/status", "/api/cluster/traffic");
        assertThat(asked(ClusterEndpoints.STATUS, key).body()).as("step 2: said").contains("\"only_look\":true");
        assertThat(asked(ClusterEndpoints.GENERATIONS, key).statusCode()).as("step 2: it still sees").isEqualTo(200);

        // 3. Nor does the master let anybody in over SFTP, and the page of the master says what it may do.
        assertThat(ClusterSftp.VOUCHER.asks()).as("step 3: nobody is asked for").isFalse();
        assertThat(tab(this.keeper, HohenheimSlugs.SERVERS, master, RecordOverview.SLUG).body())
            .as("step 3: the page here").contains("Only look; everything it asks beyond that is refused here");
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(master)).delete();

        // 4. The master's side: once told, nothing is sent or offered there, in words, until it is told otherwise.
        UUID id = plant(NAME, "https://seven.cluster.test");
        Row server = Objects.requireNonNull(LinkedServers.byId(id));
        assertThat(ClusterCalls.refusal(server, this.first)).as("step 4: before").isNull();
        MasterReach.heard(server, Map.of(MasterReach.KEY, true));
        assertThat(ClusterCalls.refusal(server, this.first)).as("step 4: told").isEqualTo(CarriedCallRefusal.ONLY_LOOK);
        assertThat(PeerCalls.carries(id.toString(), this.first)).as("step 4: nothing is offered").isFalse();
        assertThat(tab(this.keeper, HohenheimSlugs.SERVERS, id, RecordOverview.SLUG).body())
            .as("step 4: the page there").contains("Only look; changes are made on");
        MasterReach.heard(server, Map.of());
        assertThat(ClusterCalls.refusal(server, this.first)).as("step 4: told otherwise").isNull();
    }

    /** @return the answer to an empty call of the link under a key */
    private static HttpResponse<String> asked(Endpoint<?> call, String key) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + APP.port() + call.toUrl()))
            .header("Content-Type", "application/json").header("Authorization", "Bearer " + key)
            .header(LinkProtocol.HEADER, String.valueOf(LinkProtocol.VERSION))
            .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
