package be.elevenways.hohenheim.test.project;

import be.elevenways.hawkeye.common.NavigationTransport;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.model.ReleasedRouteClaimModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.DatabaseRecordWrites;
import be.elevenways.hohenheim.server.cms.InstancePlayPage;
import be.elevenways.hohenheim.server.cms.ProjectAddressParts;
import be.elevenways.hohenheim.server.cms.ProjectAllowancePage;
import be.elevenways.hohenheim.server.cms.ProjectAllowanceParts;
import be.elevenways.hohenheim.server.cms.ProjectInvitationParts;
import be.elevenways.hohenheim.server.cms.ProjectMembershipParts;
import be.elevenways.hohenheim.server.cms.TenantScopes;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.hohenheim.server.database.DatabaseService;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.game.GameTemplateSeeder;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.InstancePlacement;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.hohenheim.server.instance.variable.IntegerVariableType;
import be.elevenways.hohenheim.server.instance.variable.StringVariableType;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.project.ProjectAllowances;
import be.elevenways.hohenheim.server.project.ProjectDoors;
import be.elevenways.hohenheim.server.project.ProjectPeople;
import be.elevenways.hohenheim.server.project.ProjectRoles;
import be.elevenways.hohenheim.server.project.Projects;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.proxy.ReleasedClaims;
import be.elevenways.hohenheim.server.quota.OwnerBudget;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.McpCalls;
import be.elevenways.hohenheim.test.PointedNames;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.instance.FakeMinecraftServer;
import be.elevenways.hohenheim.test.instance.GameAppRows;
import be.elevenways.hohenheim.test.tls.FakeAcmeServer;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.testsupport.browser.FailureCaptureExtension;
import be.elevenways.protoblast.testsupport.browser.PlaywrightEngine;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpScopes;
import be.elevenways.zenit.auth.CapabilityScopes;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.EmailVerificationModel;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.GroupMembershipToken;
import be.elevenways.zenit.auth.model.PermissionGroupModel;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.Accounts;
import be.elevenways.zenit.auth.server.AdministratorRole;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.auth.server.AuthMail;
import be.elevenways.zenit.auth.server.GrantService;
import be.elevenways.zenit.auth.server.GroupDoors;
import be.elevenways.zenit.auth.server.Invitations;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.auth.server.RecordSharing;
import be.elevenways.zenit.auth.server.identity.AutoProvisioningSink;
import be.elevenways.zenit.auth.server.identity.IdentityProviderRegistry;
import be.elevenways.zenit.auth.server.identity.proteus.ProteusIdentityProvider;
import be.elevenways.zenit.auth.server.session.SessionSignIn;
import be.elevenways.zenit.auth.test.FakeProteus;
import be.elevenways.zenit.auth.test.RecordHistory;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelNav;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.test.support.PanelResourceCalls;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.ZenitIds;
import be.elevenways.zenit.common.channel.ChannelGateway;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.conduit.ConduitAttributes;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.orm.activity.ZenitActivityAction;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.history.HistoryEntry;
import be.elevenways.zenit.common.orm.history.HistoryText;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.orm.quota.Quotas;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.routing.Door;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.session.SessionToken;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.delivery.server.DeliveryModel;
import be.elevenways.zenit.server.http.Doors;
import be.elevenways.zenit.server.http.RateLimitMiddleware;
import be.elevenways.zenit.server.http.SessionCookies;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.server.setting.ServerSettings;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.RawWebSocketUpgrade;
import be.elevenways.zenit.test.support.SqliteLockWait;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.Proxy;
import org.assertj.core.data.Offset;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.protoblast.testsupport.browser.FailureCaptureExtension.closeAfterTest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;

/**
 * A project behind its own address: the operator gives it one on the project's page, and through the proxy that
 * address is the project's own Hohenheim. Its sign-in page carries the project's name, a person of the project finds
 * there what his role gives of the project's things (a Manager, a Creator, a Helper; an operator who is one of its
 * people too) and the same on the main address, the address itself stays the operator's, every other route and every
 * credential minted elsewhere is not found, an account that is not one of its people is told so, and the main
 * address is untouched.
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class ProjectAddressJourneyTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "door-";
    private static final String DOOR = "feeny.door.test";
    private static final String MAIN_URL = "https://main.door.test";
    private static final String MAIN_HOST = "main.door.test";
    private static final String ROWAN = "rowan.door.test";
    private static final String LARK = "lark.door.test";
    private static final String QUARRY = "quarry.door.test";
    private static final String MINE = "mine.door.test";
    /** The provider of the address sign-in journey: a Proteus realm the test plays. */
    private static final String REALM = "door-proteus";

    private static ProxyServer proxy;
    private static Integer previousPort;
    private static String previousMainUrl;
    /** The class's one browser, launched at its first walk and closed after the class; each walk a context of it. */
    private static @Nullable Playwright playwright;
    private static @Nullable Browser browser;

    /** A page or form at a desk and on a phone, the two layouts it takes; a laptop's 1280 lays it out as 1440 does. */
    private static final int[] DESK_AND_PHONE = {1440, 390};

    /** A step whose outcome no layout decides, walked once at a desk's width. */
    private static final int[] DESK = {1440};

    /** A list at a desk, at a laptop's 1280, where its table may need to give way, and on a phone, as cards. */
    private static final int[] LIST_WIDTHS = {1440, 1280, 390};

    @BeforeAll
    static void startProxy() {
        // The address site forwards to the panel's own listener, which a test's served app answers on.
        previousPort = ServerSettings.VALUES.getValue(ServerSettings.Network.PORT);
        Zenit.SETTINGS_VALUES.setValue(ServerSettings.Network.PORT, APP.port());
        // The main address the account page through a project's address leads to.
        previousMainUrl = ServerSettings.VALUES.getValue(ServerSettings.Network.MAIN_URL);
        Zenit.SETTINGS_VALUES.setValue(ServerSettings.Network.MAIN_URL, MAIN_URL);
    }

    @AfterAll
    static void stopProxy() {
        if (proxy != null) {
            proxy.stop();
            proxy = null;
        }
        if (playwright != null) {
            playwright.close();
            playwright = null;
            browser = null;
        }
        Zenit.SETTINGS_VALUES.setValue(ServerSettings.Network.PORT, previousPort);
        Zenit.SETTINGS_VALUES.setValue(ServerSettings.Network.MAIN_URL, previousMainUrl);
    }

    @Test
    void aProjectsAddressIsItsOwnHohenheimForItsPeopleAndNothingElse() throws Exception {
        UUID memberId = ApiSupport.user(PREFIX + "member@door.test", PREFIX + "Member");
        UUID strangerId = ApiSupport.user(PREFIX + "stranger@door.test", PREFIX + "Stranger");
        Row feeny = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Feeny"));
        Row other = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Other"));
        ProjectPeople.setRole(TenantConduits.operator(), feeny, user(memberId), ProjectRoles.MANAGER, List.of());
        Projects.addMember(other, memberId);
        Projects.addMember(feeny, TenantConduits.operatorUser().get(UserModel.ID));
        int feenySite = site(feeny, PREFIX + "feeny-game-page");
        int otherSite = site(other, PREFIX + "other-shop");
        String member = sessionFor(memberId).token();
        String stranger = sessionFor(strangerId).token();
        String key = ApiKeyService.create(memberId, PREFIX + "key", List.of(
            CapabilityScopes.format(SiteModel.MODEL_ID, HohenheimCapabilities.MANAGE)), null).plaintext();

        // 1. The operator gives Feeny an address on its page: one action, the address site made unseen, the
        //    operator's own and naming the project, held by nobody; with Let's Encrypt on, its certificate is ordered
        //    by itself, as any new address's is, through the running proxy's ACME service as on a host.
        ProxyServer ordering = ProxyTestSupport.startProxy();
        ProxyServer previousProxy = ServerMain.getProxyServer();
        Boolean letsEncryptWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED);
        String directoryWas = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL);
        ServerMain.adoptProxyServer(ordering);
        try (FakeAcmeServer ca = new FakeAcmeServer(); PointedNames names = new PointedNames("door.test",
                "203.0.113.31")) {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, true);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, ca.directoryUrl());
            RateLimitMiddleware.limiter().clear();
            // The name's nameserver answers the address the local host declares: an order Hohenheim places by
            // itself needs it.
            names.point(List.of(DOOR), Map.of());
            OperationPipeline.invoke(OperationRequest.of(ProjectAddressParts.ADD, ZenitPlacementSurface.HTTP_API)
                .caller(TenantConduits.operator())
                .subjects(List.of(feeny))
                .form(Map.of("hostname", DOOR))).value();
            assertThat(ca.requestCount("/new-order"))
                .as("step 1: THE ASSERTION -- its certificate is ordered by itself").isEqualTo(1);
            // The order is the add's own act: every change of the certificate it made (its row, its issue, its
            // "requested") is a change of the act that gave Feeny the address, so the activity says one thing
            // happened, never a bare "You changed <address>" beside it (S5.6).
            Row ordered = Objects.requireNonNull(Models.get(CertificateModel.class).find()
                .where(CertificateModel.NICE_NAME.eq(DOOR)).orderBy(CertificateModel.ID, SortOrder.DESC).first(),
                "step 1: the certificate the add ordered");
            HistoryEntry gave = RecordHistory.withFact(Models.get(ProjectModel.class), feeny.get(ProjectModel.ID),
                HohenheimActivityAction.PROJECT_ADDRESS_CHANGED).getLast();
            assertThat(RecordHistory.of(Models.get(CertificateModel.class), ordered.get(CertificateModel.ID)))
                .extracting(entry -> entry.action().id())
                .as("step 1: THE ASSERTION -- the certificate's every change is the address add's act").isNotEmpty()
                .containsOnly(gave.action().id());
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED, letsEncryptWas);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, directoryWas);
            ServerMain.adoptProxyServer(previousProxy);
            ordering.stop();
        }
        // The address is routed by a proxy started after it exists, as a restarted host would route it.
        proxy = ProxyTestSupport.startProxy();
        int port = ProxyTestSupport.httpPort(proxy);
        assertThat(ProjectDoors.addressesOf(feeny)).as("step 1: the project has the address")
            .extracting(row -> String.valueOf((Object) row.get(SiteDomainModel.HOSTNAME)))
            .containsExactly(DOOR);
        int addressSite = ProjectDoors.addressSitesOf(feeny).getFirst().get(SiteModel.ID);
        assertThat(HohenheimAccess.manageSubjectsOf(SiteModel.MODEL_ID, addressSite))
            .as("step 1: the address site is held by nobody, never adopted").isEmpty();
        String addressPage = adminGet("/admin/projects/" + feeny.get(ProjectModel.ID) + "/page/"
            + HohenheimSlugs.Tab.ADDRESS).body();
        assertThat(addressPage).as("step 1: and its Address and look tab lists it").contains(DOOR)
            .as("step 1: THE ASSERTION -- its Addresses card adds another in place, at its foot (board FO135)")
            .contains("data-cms-child-list-foot").contains("/invoke/hohenheim.project_address_add")
            .as("step 1: THE ASSERTION -- the Name and mark card is the project_look form on the tab")
            .contains("/invoke/hohenheim.project_look").contains("Name and mark");
        assertThat(adminGet("/admin/projects/" + feeny.get(ProjectModel.ID)).body())
            .as("step 1: the page's heading offers neither: the tab's cards are their one screen")
            .doesNotContain("Give it an address").doesNotContain("Add an address");

        // 2. Anyone opening the address gets the sign-in page under the project's name, asking the email address.
        String signIn = ProxyTestSupport.rawRequest(port, DOOR, "/login");
        assertThat(signIn).as("step 2: the sign-in page answers there").startsWith("HTTP/1.1 200")
            .contains(PREFIX + "Feeny").contains("Email address");

        // 3. A member finds Feeny's things there and nothing of the other project it is also in.
        String sites = door(port, "/manage/sites", member);
        assertThat(sites).as("step 3: the project's site is listed").startsWith("HTTP/1.1 200")
            .contains(PREFIX + "feeny-game-page").doesNotContain(PREFIX + "other-shop");
        assertThat(door(port, "/manage/sites/" + feenySite, member)).as("step 3: and opens")
            .startsWith("HTTP/1.1 200");
        assertThat(door(port, "/manage/sites/" + otherSite, member))
            .as("step 3: the other project's site is not found by its address").startsWith("HTTP/1.1 404");

        // 5. Guessing reaches nothing else: the operator panel, the API, the assistant tools, the account's own pages
        //    beyond what its Account page offers there (step 13).
        for (String guessed : List.of("/admin", "/admin/sites/" + otherSite, "/api/v1/projects", "/zn/mcp/hohenheim",
                "/account/sessions")) {
            assertThat(door(port, guessed, member)).as("step 5: " + guessed + " is not found there")
                .startsWith("HTTP/1.1 404");
        }
        assertThat(ProxyTestSupport.rawRequest(port, DOOR, "/manage/sites", "X-Api-Key: " + key))
            .as("step 5: a key minted elsewhere reads nothing there, not even what it may read").startsWith(
                "HTTP/1.1 404");
        assertThat(ProxyTestSupport.rawRequest(port, DOOR, "/api/v1/projects", "X-Api-Key: " + key))
            .as("step 5: nor the API").startsWith("HTTP/1.1 404");

        // 6. An operator who is one of Feeny's people is only that there.
        String operatorSites = door(port, "/manage/sites", sessionToken);
        assertThat(operatorSites).as("step 6: the operator sees Feeny's things").startsWith("HTTP/1.1 200")
            .contains(PREFIX + "feeny-game-page").doesNotContain(PREFIX + "other-shop");
        // A page the address has not is Feeny's not-found page in its own shell, for its member and its operator
        // alike: the operator panel's path names no panel there, so the operator is never handed that panel's shell.
        for (String reader : List.of(member, sessionToken)) {
            for (String guessed : List.of("/admin", "/admin/sites/" + otherSite)) {
                assertThat(door(port, guessed, reader)).as("step 6: THE ASSERTION -- " + guessed + " for the "
                        + (reader.equals(member) ? "member" : "operator") + " is Feeny's not-found page in its own"
                        + " shell, one way home and never a bare Home beside it (S3.7, S4.3)")
                    .startsWith("HTTP/1.1 404").contains(PREFIX + "Feeny").contains(">Apps<")
                    .doesNotContain("<title>404 Not Found").doesNotContain("<strong>Home</strong>")
                    .doesNotContain("href=\"/admin/apps\"");
            }
        }

        // 7. Someone signed in who is not one of Feeny's people is told so, under Feeny's name, by the account's name
        //    and the address it signed in with, with only the way out.
        String notOurs = door(port, "/manage/sites", stranger);
        assertThat(notOurs).as("step 7: not a member").startsWith("HTTP/1.1 403")
            .contains("Not part of " + PREFIX + "Feeny").contains("data-refusal-signout")
            .doesNotContain("data-refusal-account");
        assertThat(notOurs.replaceAll("<[^>]+>", "")).as("step 7: by the account's name and address")
            .contains(PREFIX + "Stranger, " + PREFIX + "stranger@door.test");
        assertThat(notOurs).as("step 7: THE ASSERTION -- the address drawn as one unit, never broken at its dash")
            .containsPattern("data-refusal-address(?:=\"\")?>" + Pattern.quote(PREFIX + "stranger@door.test")
                + "</span>")
            .as("step 7: THE ASSERTION -- Sign out, its one act, in the door's accent (board FO135 Not-A-Member)")
            .containsPattern("<pl-button(?=[^>]*\\bdata-refusal-signout\\b)[^>]*\\bvariant=\"primary\"");
        assertThat(notOurs.substring(0, notOurs.indexOf("<h1"))).as("step 7: under the door's name")
            .contains("auth-brand-name");
        // The outsider holds nothing of the address: its account page, its home and its panel are that same page, and
        // an account owing the change of a password an administrator set is told so before any change is asked
        // (S2.5, S2.6: the account page answered 200 and the password change came first).
        for (String path : List.of("/account", "/", "/manage")) {
            assertThat(door(port, path, stranger)).as("step 7: THE ASSERTION -- " + path + " is the Not part of page")
                .startsWith("HTTP/1.1 403").contains("Not part of " + PREFIX + "Feeny")
                .doesNotContain("data-auth-account-profile");
        }
        assertThat(door(port, "/manage/sites", sessionOwingPasswordChange(strangerId).token()))
            .as("step 7: THE ASSERTION -- membership is judged before the forced password change")
            .startsWith("HTTP/1.1 403").contains("Not part of " + PREFIX + "Feeny").doesNotContain("password-form");

        // 8. The main address is untouched: the same person sees both projects' things there.
        assertThat(httpGet("/manage/sites", member).body()).as("step 8: the main address lists both")
            .contains(PREFIX + "feeny-game-page").contains(PREFIX + "other-shop");
        assertThat(httpGet("/admin/projects", sessionToken).statusCode()).as("step 8: and the operator's panel")
            .isEqualTo(200);

        // 9. The list through the address reads as many times whatever the projects and their sites number.
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        Runnable list = () -> {
            try {
                door(port, "/manage/sites", member);
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        };
        int few = probe.warmedRoundTrips(list);
        for (int more = 0; more < 3; more++) {
            site(feeny, PREFIX + "feeny-more-" + more);
            site(Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "grown-" + more)),
                PREFIX + "grown-site-" + more);
        }
        assertThat(probe.warmedRoundTrips(list)).as("step 9: flat as projects and rows grow").isEqualTo(few);

        // 10. Every file and route the page loads is served there: a page under the address is whole.
        List<String> missing = new ArrayList<>();
        for (String loaded : sameOriginLoads(sites)) {
            if (door(port, loaded, member).startsWith("HTTP/1.1 404")) {
                missing.add(loaded);
            }
        }
        assertThat(missing).as("step 10: nothing the page loads is missing through the address").isEmpty();
        // What its script fetches is served there too, its words; and so is the change of a password the operator set,
        // which a sign-in there leads to first.
        for (String fetched : List.of("/_microcopy/bundle/en", "/account/password")) {
            assertThat(door(port, fetched, member)).as("step 10: " + fetched + " through the address")
                .doesNotStartWith("HTTP/1.1 404");
        }

        // 11. Every request asks which door its host is, from a kept answer: warmed, neither the address nor the main
        //     address reads an address again, and neither does a plain main-site page, as before doors existed.
        assertThat(addressReads(probe, () -> Doors.resolve(DOOR))).as("step 11: the address, kept").isZero();
        assertThat(addressReads(probe, () -> Doors.resolve("127.0.0.1"))).as("step 11: the main address, kept")
            .isZero();
        assertThat(addressReads(probe, () -> {
            try {
                httpGet("/login", null);
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        })).as("step 11: a plain main-site page reads no address").isZero();

        // 12. The operator sets the mark and colour the address carries: written, the kept answer is dropped and the
        //     address's frame wears them; the main address does not.
        OperationPipeline.invoke(OperationRequest.of(ProjectAddressParts.LOOK, ZenitPlacementSurface.HTTP_API)
            .caller(TenantConduits.operator())
            .subjects(List.of(feeny))
            .form(Map.of("mark", "F", "hue", ColorHue.TEAL.token()))).value();
        Door through = Doors.resolve(DOOR);
        assertThat(through).as("step 12: the address is the project's door").isNotNull();
        assertThat(through.name()).as("step 12: under the project's name").isEqualTo(PREFIX + "Feeny");
        assertThat(through.mark()).as("step 12: with its mark").isEqualTo("F");
        assertThat(through.hue()).as("step 12: in its colour").isEqualTo(ColorHue.TEAL);
        String home = door(port, "/manage/apps", member);
        assertThat(home).as("step 12: the home page is framed by the mark").startsWith("HTTP/1.1 200")
            .contains("data-cms-brand-mark").contains(PREFIX + "Feeny");
        assertThat(httpGet("/manage/apps", member).body()).as("step 12: the main address is not")
            .doesNotContain("data-cms-brand-mark");
        assertThat(ProxyTestSupport.rawRequest(port, DOOR, "/login"))
            .as("step 12: its sign-in page wears the mark beside the name").contains("data-auth-brand-mark")
            .contains(PREFIX + "Feeny");
        // The Not part of page wears the mark too, above its words (board FO135 Not-A-Member).
        String notOursMarked = door(port, "/manage/sites", stranger);
        assertThat(notOursMarked.substring(0, notOursMarked.indexOf("<h1")))
            .as("step 12: THE ASSERTION -- Not part of wears the mark above its words")
            .contains("data-auth-brand-mark");
        screens(port, DOOR, "/manage/sites", stranger, "f32-not-part-of");

        // 13. Through the address the rail holds the project's one home (its apps), its sites and My account, and the
        //     panel lands on that home; the main address's rail is as it was. My account opens at the address itself,
        //     its name and preferences there, its sign-in and security withheld; a refusal there speaks the door's words.
        Panel manage = PanelRegistry.getBySlug(HohenheimSlugs.MANAGE);
        AccessContext doorReader = doorOf(memberId, feeny, through);
        assertThat(railOf(manage, doorReader)).as("step 13: the rail at the address, People for its Manager")
            .containsExactly(HohenheimSlugs.APPS, HohenheimSlugs.SITES, HohenheimSlugs.PROJECT_MEMBERS, "my-account");
        // A site of its own is no app since board FO137, so the rail offers the project's sites beside its apps: its
        // Manager reaches its files-only site from the menu there, opens its page and may switch it, as before.
        assertThat(door(port, "/manage/" + HohenheimSlugs.SITES, member)).as("step 13: the sites at the address")
            .startsWith("HTTP/1.1 200").contains(PREFIX + "feeny-game-page");
        assertThat(door(port, "/manage/" + HohenheimSlugs.SITES + "/" + feenySite + "/page/" + RecordOverview.SLUG,
            member)).as("step 13: its page at the address").startsWith("HTTP/1.1 200")
            .contains(PREFIX + "feeny-game-page");
        Row gamePage = Models.get(SiteModel.class).findById(feenySite);
        assertThat(Boolean.TRUE.equals(gamePage.get(SiteModel.ENABLED))
            ? OperationPipeline.offer(SiteOperations.DISABLE, doorReader, gamePage)
            : OperationPipeline.offer(SiteOperations.ENABLE, doorReader, gamePage))
            .as("step 13: THE ASSERTION -- its switch is offered to the Manager at the address")
            .isInstanceOf(OperationPipeline.Offer.Available.class);
        // Its home is named "Apps" at the address too (board FO137: no word of its own there), in the rail, the
        // heading and the title alike, and its lead speaks of the project's apps; the main address keeps its own lead.
        assertThat(door(port, "/manage/" + HohenheimSlugs.APPS, member))
            .as("step 13: Apps at the address").contains("<title>Apps")
            .contains(">Apps<").doesNotContain("Servers and sites")
            .contains("apps, and whether they work.</pb-microcopy>");
        assertThat(httpGet("/manage/" + HohenheimSlugs.APPS, member).body()).as("step 13: Apps on the main address")
            .contains("<title>Apps").doesNotContain("Servers and sites")
            .contains("Your apps, with their addresses and whether they work.");
        // The home draws Feeny's apps in their bands (board FO135 Home): its stopped server, each row opening its
        // row opening its page; the main address keeps the table. It reads as often whatever the servers number,
        // asking no server anything (players and load are what this server already holds).
        Projects.adoptRecord(feeny, InstanceModel.MODEL_ID, ApiSupport.instance(PREFIX + "feeny-server"));
        Runnable homeRead = () -> {
            try {
                door(port, "/manage/" + HohenheimSlugs.APPS, member);
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        };
        String banded = door(port, "/manage/" + HohenheimSlugs.APPS, member);
        assertThat(banded).as("step 13: the home in bands").contains("data-cms-grouped-list")
            .contains("data-cms-row-opener").doesNotContain(">Running<");
        String bands = banded.substring(banded.indexOf("data-cms-grouped-list"));
        assertThat(banded.indexOf(">Stopped<")).as("step 13: the stopped server's band")
            .withFailMessage(() -> "step 13: no Stopped band in " + bands.substring(0, Math.min(4000, bands.length())))
            .isPositive();
        assertThat(banded.indexOf(PREFIX + "feeny-server", banded.indexOf(">Stopped<"))).as("step 13: under Stopped")
            .isPositive();
        String inMain = bands.contains("</main") ? bands.substring(0, bands.indexOf("</main")) : bands;
        assertThat(inMain).as("step 13: a site is an address, never a band of the apps (board FO137)")
            .doesNotContain(">Sites<");
        assertThat(httpGet("/manage/" + HohenheimSlugs.APPS, member).body()).as("step 13: the main address's table")
            .doesNotContain("data-cms-grouped-list");
        int fewHome = probe.warmedRoundTrips(homeRead);
        for (int more = 0; more < 3; more++) {
            Projects.adoptRecord(feeny, InstanceModel.MODEL_ID, ApiSupport.instance(PREFIX + "feeny-server-" + more));
        }
        assertThat(probe.warmedRoundTrips(homeRead)).as("step 13: the home flat as servers grow").isEqualTo(fewHome);
        // There no cluster frames People: the page is headed People alone, the roles card under it, and the main
        // address keeps its Team cluster.
        String peopleAtDoor = door(port, "/manage/" + HohenheimSlugs.PROJECT_MEMBERS, member);
        assertThat(peopleAtDoor).as("step 13: People at the address heads itself").startsWith("HTTP/1.1 200")
            .contains("<title>People").contains("What a role may do")
            .doesNotContain("The projects you are in and the people in them.");
        assertThat(peopleAtDoor.substring(peopleAtDoor.indexOf("<pl-page-header"),
                peopleAtDoor.indexOf("</pl-page-header>")))
            .as("step 13: THE ASSERTION -- its lead speaks of this one project's people (S2.7)")
            .contains("Everyone in " + PREFIX + "Feeny, and what each may do.")
            .doesNotContain("Who else is in the projects you belong to");
        assertThat(railOf(manage, mainOf(memberId))).as("step 13: the main address's Team")
            .contains(HohenheimSlugs.Cluster.TEAM).doesNotContain(HohenheimSlugs.PROJECT_MEMBERS);
        assertThat(PanelNav.landingEntry(manage, doorReader)).as("step 13: the landing is the home")
            .extracting(PanelEntry::slug).isEqualTo(HohenheimSlugs.APPS);
        assertThat(railOf(manage, AccessContext.of(TenantConduits.stubFor(new UserPrincipal(memberId,
                PREFIX + "Member"))))).as("step 13: the main address's rail")
            .contains(HohenheimSlugs.APPS).doesNotContain("my-account").doesNotContain(HohenheimSlugs.SITES);
        String account = door(port, "/account", member);
        assertThat(account).as("step 13: THE ASSERTION -- My account opens at the address").startsWith("HTTP/1.1 200")
            .contains(PREFIX + "Member")
            .as("step 13: no key, browser or picture of the whole account is read there")
            .doesNotContain("data-account-api-keys-none").doesNotContain("data-account-password")
            .as("step 13: THE ASSERTION -- in the address's shell, its rail beside it, never a lone card")
            .contains("cms-framed-page").contains(">Apps<");
        // What the address does not serve is not shown there, not even locked: no Sign-in and security, API keys or
        // apps card, no section naming them; one quiet line under the title says where they are changed, linked.
        assertThat(account).as("step 13: THE ASSERTION -- the withheld cards and their sections are left out")
            .doesNotContain("data-auth-account-security").doesNotContain("data-auth-account-api-keys")
            .doesNotContain("href=\"#security\"").doesNotContain("href=\"#api-keys\"")
            .doesNotContain("data-stand-in-withheld")
            .as("step 13: what it serves stays").contains("data-auth-account-profile")
            .contains("data-auth-account-appearance").contains("data-auth-account-preferences");
        String accountHead = account.substring(account.indexOf("<pl-page-header"),
            account.indexOf("</pl-page-header>"));
        assertThat(accountHead).as("step 13: one line under the title says where, linking the main address")
            .contains("data-account-withheld-line")
            .as("step 13: THE ASSERTION -- nothing false: the first password change is the address's own (S2.3)")
            .contains("After your first sign-in here, you change your password, sign-ins and keys at the main"
                + " address.").doesNotContain("are managed at the main address")
            .contains("href=\"" + MAIN_URL + "/account\"");
        // The link leads there when clicked (S3.4): the browser leaves the address for the main address's account.
        inBrowser(port, DOOR, member, (shown, width) -> {
            List<String> reached = new ArrayList<>();
            shown.route(MAIN_URL + "/**", route -> {
                reached.add(route.request().url());
                route.fulfill(new Route.FulfillOptions().setStatus(200).setContentType("text/html")
                    .setBody("<!DOCTYPE html><title>main</title>"));
            });
            shown.navigate(url(port, DOOR, "/account"));
            settled(shown);
            shown.locator("[data-account-main-link]").first().click();
            shown.waitForURL(MAIN_URL + "/account");
            assertThat(reached).as("step 13: THE ASSERTION -- Open the main address leaves the address, " + width)
                .contains(MAIN_URL + "/account");
        });
        // The main address's account page leads to each of the person's projects' addresses (S2.3): Feeny's, by its
        // name; the other project has none.
        String mainAccount = httpGet("/account", member).body();
        assertThat(mainAccount).as("step 13: THE ASSERTION -- the main account page lists the projects' addresses")
            .contains("data-auth-account-doors").contains("Your projects").contains(PREFIX + "Feeny")
            .contains("href=\"https://" + DOOR + "/\"").doesNotContain(PREFIX + "Other</pl-setting-label>");
        // The theme choice is the account page's Appearance there, one click away: the rail draws no pickers, and
        // the account menu offers the theme instead; the main address keeps its rail's pickers.
        String doorHome = door(port, "/manage/" + HohenheimSlugs.APPS, member);
        assertThat(doorHome).as("step 13: THE ASSERTION -- no pickers in the rail at the address")
            .doesNotContain("<pl-theme-selector").contains("theme-choice=\"always\"");
        assertThat(httpGet("/manage/" + HohenheimSlugs.APPS, member).body()).as("step 13: the main address keeps them")
            .contains("<pl-theme-selector");
        // The rail's count at the address is its apps needing attention: exactly the home's rows wearing an attention
        // or broken glyph (a stopped or idle app wears none), so it stays.
        Matcher needing = Pattern.compile("data-cms-health=\"(attention|broken)\"")
            .matcher(doorHome.substring(doorHome.indexOf("data-cms-grouped-list")));
        long glyphs = 0;
        while (needing.find()) {
            glyphs++;
        }
        Long badge = Objects.requireNonNull(manage.entryBySlug(HohenheimSlugs.APPS)).navBadge(doorReader);
        assertThat(badge).as("step 13: the rail counts the apps needing attention, as the home marks them")
            .isNotNull().isEqualTo(glyphs);
        // The rail is the viewport's height and stays in view while the page scrolls under it (sticky, as on every
        // panel page): scrolled to its end, the tall account page still has the rail's whole panel beside it. A full
        // page screenshot draws it only as tall as the first screen, the viewport it is sized by.
        inBrowser(port, DOOR, member, new int[] {1440}, (shown, width) -> {
            shown.navigate(url(port, DOOR, "/account"));
            settled(shown);
            shown.evaluate("() => window.scrollTo(0, document.scrollingElement.scrollHeight)");
            Object rail = shown.evaluate("() => { const r = document.querySelector('pl-app-sidebar')"
                + ".getBoundingClientRect(); return Math.round(r.bottom) + ' ' + window.innerHeight"
                + " + ' ' + (window.scrollY > 0); }");
            assertThat(String.valueOf(rail)).as("step 13: THE ASSERTION -- scrolled to the end, the rail reaches the"
                + " viewport's foot").isEqualTo("900 900 true");
            Path scrolled = Path.of("build", "screens", "f7-account-scrolled-1440.png");
            if (System.getProperty("hohenheim.screens") != null) {
                Files.createDirectories(scrolled.getParent());
                shown.screenshot(new Page.ScreenshotOptions().setPath(scrolled));
            }
        });
        String refused = door(port, "/manage/" + HohenheimSlugs.DATABASES + "/new", member);
        assertThat(refused).as("step 13: a page the member may not open is refused at the address")
            .startsWith("HTTP/1.1 403")
            .as("step 13: in the door's words: its home by its name there, never the main panel's")
            .contains(">Apps<").doesNotContain("Your services");
        screens(port, DOOR, "/account", member, "f2-account-at-address");
        screens(port, DOOR, "/manage/" + HohenheimSlugs.DATABASES + "/new", member, "f2-refused-at-address");
        screens(port, DOOR, "/manage", member, "f2-home-at-address");
        screens(port, DOOR, "/manage/" + HohenheimSlugs.SITES, member, "v3-door-sites");
        screens(null, "", "/admin/projects/" + feeny.get(ProjectModel.ID), sessionToken, "f2-project-page");

        // 14. Live updates come through the address: the channel socket opens there for a member, as the project's
        //     member alone (the door admits no other principal), the machines' socket, opened by a key minted
        //     elsewhere, never does, and what its links are judged by holds the project's things and no other's.
        assertThat(upgradeThroughDoor(ChannelGateway.DEFAULT_PATH, Map.of("Cookie", sessionCookieHeader(member))))
            .as("step 14: the member's socket opens").startsWith("HTTP/1.1 101");
        assertThat(upgradeThroughDoor(ChannelGateway.MACHINE_PATH, Map.of("Authorization", "Bearer " + key)))
            .as("step 14: a key's does not").startsWith("HTTP/1.1 404");
        assertThat(doorReader.hasCapability(SiteModel.MODEL_ID, feenySite, HohenheimCapabilities.MANAGE))
            .as("step 14: a link hears the project's site").isTrue();
        assertThat(doorReader.hasCapability(SiteModel.MODEL_ID, otherSite, HohenheimCapabilities.MANAGE))
            .as("step 14: never the other project's, which the same person holds elsewhere").isFalse();

        // 15. The address site is out of every member's reach: neither at the address nor on the main address does a
        //     Manager see or change it; the operator's tab still lists the addresses and adds one.
        AccessContext mainReader = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(memberId,
            PREFIX + "Member")));
        for (AccessContext reader : List.of(doorReader, mainReader)) {
            assertThat(reader.hasCapability(SiteModel.MODEL_ID, addressSite, HohenheimCapabilities.VIEW))
                .as("step 15: the address site is not seen").isFalse();
        }
        assertThat(door(port, "/manage/sites/" + addressSite, member)).as("step 15: not opened at the address")
            .startsWith("HTTP/1.1 404");
        assertThat(httpGet("/manage/sites/" + addressSite, member).statusCode())
            .as("step 15: nor on the main address").isEqualTo(404);
        OperationPipeline.invoke(OperationRequest.of(ProjectAddressParts.ADD, ZenitPlacementSurface.HTTP_API)
            .caller(TenantConduits.operator())
            .subjects(List.of(feeny))
            .form(Map.of("hostname", "play." + DOOR))).value();
        assertThat(ProjectDoors.addressesOf(feeny)).as("step 15: the operator adds a second address to the same site")
            .extracting(row -> (Object) row.get(SiteDomainModel.SITE_ID)).containsOnly(addressSite);
        assertThat(Doors.resolve("play." + DOOR)).as("step 15: and it is the project's door at once").isNotNull();
        // The tab lists each address with what HTTPS gives it under it and a Remove of its own (S2.16); the set's
        // remove takes one away through the same writer, and the address is no door at once.
        String addressTab = adminGet("/admin/projects/" + feeny.get(ProjectModel.ID) + "/page/"
            + HohenheimSlugs.Tab.ADDRESS).body();
        assertThat(addressTab).as("step 15: THE ASSERTION -- each address with a Remove")
            .contains("play." + DOOR).contains("/invoke/hohenheim.project_address_remove?ids=")
            .as("step 15: no HTTPS column: the certificate line is the address's own").doesNotContain(
                "HTTPS</pb-microcopy>");
        assertThat(Pattern.compile("data-cms-second-line(?:=\"\")?>\\s*<span class=\"hh-state-line\"")
                .matcher(addressTab).results().count())
            .as("step 15: THE ASSERTION -- under each address what HTTPS gives it, never blank (S3.3, board FO135)")
            .isGreaterThanOrEqualTo(2);
        // In a browser, at each width, the operator sets the mark on the tab's Name and mark card and saves it from
        // the page's heading, where Save stands beside the unsaved count while the card is changed (board FO135
        // Project-Address-Look); typing an address into the Addresses card's field is no change of that card.
        String lookTab = "/admin/projects/" + feeny.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.ADDRESS;
        inBrowser(null, "", sessionToken, (shown, width) -> {
            shown.navigate(url(null, "", lookTab));
            settled(shown);
            shot(shown, "f32-address-and-look");
            String mark = width == 1440 ? "G" : "F";
            shown.locator("pl-field[data-path='mark'] input:not([type='hidden'])").first().fill(mark);
            waitForReactiveIdle(shown, "step 15: the mark typed");
            shot(shown, "f32-address-and-look-unsaved");
            assertThat(shown.locator("[data-cms-record-save]").count())
                .as("step 15: THE ASSERTION -- the changed card's Save stands in the heading, " + width).isEqualTo(1);
            String posts = String.valueOf(shown.evaluate("() => document.getElementById('cms-record-form')?.action"));
            Response saved;
            try {
                saved = shown.waitForResponse(response -> "POST".equals(response.request().method()),
                    new Page.WaitForResponseOptions().setTimeout(15_000),
                    () -> shown.locator("[data-cms-record-save]").first().click());
            } catch (TimeoutError none) {
                throw new AssertionError("step 15: nothing posted after the heading's Save, its form posting to "
                    + posts + "; open dialogs: " + shown.evaluate("() => [...document.querySelectorAll("
                    + "'dialog[open], [role=dialog], [role=alertdialog]')].map(d => d.innerText).join(' | ')"), none);
            }
            assertThat(saved.url()).as("step 15: the heading's Save posts the card's form (" + posts + "), " + width)
                .contains("project_look");
            assertThat(saved.status()).as("step 15: THE ASSERTION -- the heading's Save saves the card, " + width)
                .isLessThan(400);
            assertThat(Objects.requireNonNull(Doors.resolve(DOOR)).mark()).as("step 15: the address wears it, " + width)
                .isEqualTo(mark);
            // An address typed into the Addresses card is no unsaved change of the Name and mark card.
            shown.navigate(url(null, "", lookTab));
            settled(shown);
            shown.locator("[data-cms-child-list-foot] pl-field[data-path='hostname'] input:not([type='hidden'])")
                .first().fill("typed." + DOOR);
            waitForReactiveIdle(shown, "step 15: an address typed");
            assertThat(shown.locator("[data-cms-record-save]").count())
                .as("step 15: THE ASSERTION -- typing an address is no unsaved change of the card, " + width).isZero();
        });
        // The certificate made for the address alone goes with it, and the answer says so (it named the host alone).
        Row playCertificate = Models.get(CertificateModel.class).createEmptyRow();
        playCertificate.set(CertificateModel.NICE_NAME, PREFIX + "play-certificate");
        playCertificate.set(CertificateModel.DOMAIN_NAMES_TEXT, "play." + DOOR);
        playCertificate.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
        playCertificate.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        playCertificate.set(CertificateModel.AUTO_RENEW, true);
        playCertificate.set(CertificateModel.EXPIRES_ON, Now.instant().plus(Duration.ofDays(60)));
        Models.get(CertificateModel.class).save(playCertificate);
        // In a browser, at each width, every address draws its HTTPS line under it, never cut short of its words (S5.7:
        // "Works B..." in a two-column table at 390): the line is the address's second line (board FO135), which
        // breaks between its words within two lines in a table and wraps whole in a card.
        String addressPath = "/admin/projects/" + feeny.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.ADDRESS;
        String httpsLines = "pl-table-cell[data-column='hostname'] [data-cms-second-line]";
        inBrowser(null, "", sessionToken, LIST_WIDTHS, (shown, width) -> {
            shown.navigate(url(null, "", addressPath));
            settled(shown);
            assertThat(shown.locator(httpsLines + " .hh-state-line").count())
                .as("step 15: every address draws its HTTPS line under it at " + width).isEqualTo(2);
            assertThat(((Number) shown.evaluate("() => [...document.querySelectorAll(\"" + httpsLines + "\")]"
                    + ".filter(c => c.scrollWidth > c.clientWidth + 1 || c.scrollHeight > c.clientHeight + 1)"
                    + ".length")).intValue())
                .as("step 15: THE ASSERTION -- no HTTPS line is cut at " + width).isZero();
            shot(shown, "f30-project-addresses");
        });
        Object removed = OperationPipeline.invoke(OperationRequest.of(ProjectAddressParts.ADD,
                ZenitPlacementSurface.HTTP_API)
            .caller(TenantConduits.operator())
            .subjects(List.of(feeny))
            .form(Map.of("hostname", "play." + DOOR, "remove", true))).value();
        assertThat(String.valueOf(removed)).as("step 15: THE ASSERTION -- the answer says the address and its certificate")
            .contains("play." + DOOR + " is no longer " + PREFIX + "Feeny's address.")
            .contains("Its certificate " + PREFIX + "play-certificate, made for it alone, was deleted with it.");
        assertThat(Models.get(CertificateModel.class).find()
            .where(CertificateModel.NICE_NAME.eq(PREFIX + "play-certificate")).count())
            .as("step 15: THE ASSERTION -- and it is gone").isZero();
        assertThat(ProjectDoors.addressesOf(feeny)).as("step 15: THE ASSERTION -- remove takes the address away")
            .extracting(row -> String.valueOf((Object) row.get(SiteDomainModel.HOSTNAME))).containsExactly(DOOR);
        assertThat(Doors.resolve("play." + DOOR)).as("step 15: and it is no door at once").isNull();
        assertThat(catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(ProjectAddressParts.ADD,
                ZenitPlacementSurface.HTTP_API).caller(TenantConduits.operator()).subjects(List.of(feeny))
            .form(Map.of("hostname", "nowhere." + DOOR, "remove", true))).value()))
            .as("step 15: an address the project has not is refused in words").isInstanceOf(Violations.class);
        // The activity names the project and the address each act gave or took, each marked as its act (S4.6).
        List<String> addressActs = actLines(feeny, HohenheimActivityAction.PROJECT_ADDRESS_CHANGED, 2);
        assertThat(addressActs.get(0)).as("step 15: THE ASSERTION -- the line names the project and the address given")
            .contains("gave " + PREFIX + "Feeny the address play." + DOOR);
        assertThat(addressActs.get(1)).as("step 15: THE ASSERTION -- and the one taken")
            .contains("took the address play." + DOOR + " from " + PREFIX + "Feeny");

        // 16. A Helper with "Console and power" only starts and stops the project's server, and neither reads its
        //     files, changes its configuration nor deletes it, at the address and on the main address alike.
        int feenyServer = ApiSupport.instance(PREFIX + "feeny-server");
        int otherServer = ApiSupport.instance(PREFIX + "other-server");
        Projects.adoptRecord(feeny, InstanceModel.MODEL_ID, feenyServer);
        Projects.adoptRecord(other, InstanceModel.MODEL_ID, otherServer);
        UUID helperId = ApiSupport.user(PREFIX + "helper@door.test", PREFIX + "Helper");
        ProjectPeople.setRole(TenantConduits.operator(), feeny, user(helperId), ProjectRoles.HELPER,
            List.of(Objects.requireNonNull(ProjectRoles.right("console_power"))));
        AccessContext helperMain = mainOf(helperId);
        AccessContext helperDoor = doorOf(helperId, feeny, through);
        for (AccessContext helper : List.of(helperMain, helperDoor)) {
            for (String verb : List.of(HohenheimCapabilities.CONSOLE, HohenheimCapabilities.POWER)) {
                assertThat(helper.hasCapability(InstanceModel.MODEL_ID, feenyServer, verb))
                    .as("step 16: the Helper may " + verb).isTrue();
            }
            for (String verb : List.of(HohenheimCapabilities.FILES_READ, HohenheimCapabilities.CONFIG,
                    HohenheimCapabilities.DESTROY, HohenheimCapabilities.MANAGE)) {
                assertThat(helper.hasCapability(InstanceModel.MODEL_ID, feenyServer, verb))
                    .as("step 16: the Helper may not " + verb).isFalse();
            }
            assertThat(helper.hasCapability(InstanceModel.MODEL_ID, otherServer, HohenheimCapabilities.POWER))
                .as("step 16: nor anything of another project").isFalse();
            assertThat(Projects.mayCreate(helper, feeny.get(ProjectModel.ID), null))
                .as("step 16: and creates nothing").isFalse();
        }

        // 17. A Creator creates into the project without the global permission, never into another project.
        UUID creatorId = ApiSupport.user(PREFIX + "creator@door.test", PREFIX + "Creator");
        ProjectPeople.setRole(TenantConduits.operator(), feeny, user(creatorId), ProjectRoles.CREATOR, List.of());
        for (AccessContext creator : List.of(mainOf(creatorId), doorOf(creatorId, feeny, through))) {
            assertThat(HohenheimAccess.canCreateInstances(creator)).as("step 17: no global permission").isFalse();
            assertThat(Projects.mayCreate(creator, feeny.get(ProjectModel.ID), null))
                .as("step 17: creates into Feeny").isTrue();
            assertThat(Projects.mayCreate(creator, other.get(ProjectModel.ID), null))
                .as("step 17: never into another project").isFalse();
            assertThat(creator.hasCapability(InstanceModel.MODEL_ID, feenyServer, HohenheimCapabilities.DESTROY))
                .as("step 17: and manages Feeny's servers").isTrue();
        }

        // 18. A Manager sets a person's role at the address by his address, through the operation every surface and
        //     tool runs (inviting him: he holds nothing until he joins, then exactly the role picked; then changing
        //     him), changes a listed person's role, takes one out by address (an address of nobody in the project is
        //     refused alike whether an account has it or not), and cannot change his own role or leave the project
        //     without a Manager.
        UUID newcomerId = ApiSupport.user(PREFIX + "newcomer@door.test", PREFIX + "Newcomer");
        setPerson(doorReader, Map.of("email", PREFIX + "newcomer@door.test", "role", ProjectRoles.HELPER.key(),
            "files", "files_read"));
        assertThat(roleIn(feeny, newcomerId)).as("step 18: invited, holding nothing yet").isNull();
        assertThat(mainOf(newcomerId).hasCapability(InstanceModel.MODEL_ID, feenyServer,
            HohenheimCapabilities.FILES_READ)).as("step 18: not even the right he is invited to").isFalse();
        ProjectPeople.accept(mainOf(newcomerId), feeny);
        assertThat(roleIn(feeny, newcomerId)).as("step 18: a Helper once he joins").isEqualTo(ProjectRoles.HELPER);
        assertThat(mainOf(newcomerId).hasCapability(InstanceModel.MODEL_ID, feenyServer,
            HohenheimCapabilities.FILES_READ)).as("step 18: holding exactly what was picked").isTrue();
        OperationPipeline.invoke(OperationRequest.of(ProjectMembershipParts.CHANGE, ZenitPlacementSurface.HTTP_API)
            .caller(doorReader)
            .subjectKeys(List.of(feeny.get(ProjectModel.ID) + ":" + user(newcomerId).token()))
            .form(Map.of("role", ProjectRoles.CREATOR.key()))).value();
        assertThat(roleIn(feeny, newcomerId)).as("step 18: now a Creator").isEqualTo(ProjectRoles.CREATOR);
        setPerson(doorReader, Map.of("email", PREFIX + "newcomer@door.test", "role", ProjectRoles.HELPER.key(),
            "console_power", true));
        assertThat(roleIn(feeny, newcomerId)).as("step 18: set again by his address, a Helper once more")
            .isEqualTo(ProjectRoles.HELPER);
        UUID leaverId = ApiSupport.user(PREFIX + "leaver@door.test", PREFIX + "Leaver");
        setPerson(doorReader, Map.of("email", PREFIX + "leaver@door.test", "role", ProjectRoles.HELPER.key(),
            "shell", true));
        setPerson(doorReader, Map.of("email", PREFIX + "leaver@door.test", "remove", true));
        assertThat(roleIn(feeny, leaverId)).as("step 18: taken out by his address").isNull();
        assertThat(Projects.directMembersOf(feeny)).as("step 18: his membership is gone too")
            .doesNotContain(user(leaverId));
        // The activity names the person and the project of each act, each marked as a change (S5.6: "You set a
        // person's role in a project", an info icon beside the pencil of a record's own edit).
        List<String> personActs = actLines(feeny, HohenheimActivityAction.PROJECT_PERSON_CHANGED, 4);
        assertThat(personActs.get(0)).as("step 18: THE ASSERTION -- a listed person's change names him and the project")
            .contains("set the role of ").contains(" in " + PREFIX + "Feeny");
        assertThat(personActs.get(1)).as("step 18: THE ASSERTION -- a set by address names the address")
            .contains("set the role of " + PREFIX + "newcomer@door.test in " + PREFIX + "Feeny");
        assertThat(personActs.get(3)).as("step 18: THE ASSERTION -- and a removal says he was taken out")
            .contains("took " + PREFIX + "leaver@door.test out of " + PREFIX + "Feeny");
        for (String nobody : List.of(PREFIX + "leaver@door.test", PREFIX + "no-account@door.test")) {
            assertThatThrownBy(() -> ProjectPeople.removeByAddress(doorReader, feeny, nobody))
                .as("step 18: removing " + nobody + " says the same as any address of nobody here")
                .isInstanceOf(Violations.class).hasMessageContaining("person_not_in");
        }
        assertThatThrownBy(() -> ProjectPeople.setRole(doorReader, feeny, user(memberId), ProjectRoles.CREATOR,
            List.of())).as("step 18: never his own role").isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> setPerson(helperDoor, Map.of("email", PREFIX + "stranger@door.test", "role",
            ProjectRoles.MANAGER.key()))).as("step 18: a Helper sets nobody").isInstanceOf(RuntimeException.class);
        Row solo = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Solo"));
        ProjectPeople.setRole(TenantConduits.operator(), solo, user(memberId), ProjectRoles.MANAGER, List.of());
        assertThatThrownBy(() -> ProjectPeople.setRole(TenantConduits.operator(), solo, user(memberId),
            ProjectRoles.HELPER, List.of(Objects.requireNonNull(ProjectRoles.right("console_power")))))
            .as("step 18: the last Manager is never demoted").isInstanceOf(Violations.class);
        assertThatThrownBy(() -> ProjectPeople.remove(TenantConduits.operator(), solo, user(memberId)))
            .as("step 18: nor removed").isInstanceOf(Violations.class);

        // 19. A member holding no role sees nothing, at the address and on the main address, and the operator's
        //     People tab shows him with no role and what that holds.
        UUID rolelessId = ApiSupport.user(PREFIX + "roleless@door.test", PREFIX + "Roleless");
        GrantService.createDirectGrant(GrantSubjectType.USER, rolelessId,
            GroupMembershipToken.throughRights(Objects.requireNonNull(GroupMembershipToken.slugOf(
                Projects.membershipPermissionOf(feeny)))), true);
        for (AccessContext roleless : List.of(mainOf(rolelessId), doorOf(rolelessId, feeny, through))) {
            assertThat(Projects.visibleTo(roleless)).as("step 19: no project").isEmpty();
            assertThat(roleless.hasCapability(SiteModel.MODEL_ID, feenySite, HohenheimCapabilities.VIEW))
                .as("step 19: none of its things").isFalse();
        }
        assertThat(door(port, "/manage/apps", sessionFor(rolelessId).token()))
            .as("step 19: its pages list nothing of the project").doesNotContain(PREFIX + "feeny-game-page");
        // A Helper of a project that holds nothing yet still lands on its home there, never on My account (which
        // led him out to the main address's sign-in).
        Row bare = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Bare"));
        ProjectPeople.setRole(TenantConduits.operator(), bare, user(rolelessId), ProjectRoles.HELPER,
            List.of(Objects.requireNonNull(ProjectRoles.right("backups"))));
        assertThat(PanelNav.landingEntry(manage, doorOf(rolelessId, bare, through)))
            .as("step 19: THE ASSERTION -- a Helper of a project holding nothing lands on its home")
            .extracting(PanelEntry::slug).isEqualTo(HohenheimSlugs.APPS);
        assertThat(adminGet("/admin/projects/" + feeny.get(ProjectModel.ID) + "/page/"
                + HohenheimSlugs.Tab.MEMBERS).body())
            .as("step 19: the operator finds him on People, with no role and nothing it holds")
            .contains(PREFIX + "Roleless").contains("No role").contains("Nothing: no role holds these rights.");
        // Its "Add a person" runs under the project the tab is drawn on (the invoke names it, the route admits it), so
        // its dialog asks for no project.
        assertThat(adminGet("/admin/projects/" + feeny.get(ProjectModel.ID) + "/page/"
                + HohenheimSlugs.Tab.MEMBERS).body())
            .as("step 19: the tab's Add a person names the project it is drawn on")
            .contains("invoke/hohenheim.project_person_set?parent=" + feeny.get(ProjectModel.ID));

        // 20. A member of before roles (a whole membership) keeps exactly what he could do: manage on the project's
        //     things and never its files or shell; he holds no role, still creates into it with the global permission
        //     alone, and does not manage its people.
        Row legacy = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Legacy"));
        int legacySite = site(legacy, PREFIX + "legacy-site");
        int legacyServer = ApiSupport.instance(PREFIX + "legacy-server");
        Projects.adoptRecord(legacy, InstanceModel.MODEL_ID, legacyServer);
        UUID oldMemberId = ApiSupport.user(PREFIX + "old@door.test", PREFIX + "Old");
        Projects.addMember(legacy, oldMemberId);
        AccessContext old = mainOf(oldMemberId);
        assertThat(old.hasCapability(SiteModel.MODEL_ID, legacySite, HohenheimCapabilities.MANAGE))
            .as("step 20: he manages its site").isTrue();
        assertThat(old.hasCapability(InstanceModel.MODEL_ID, legacyServer, HohenheimCapabilities.POWER))
            .as("step 20: and powers its server").isTrue();
        for (String verb : List.of(HohenheimCapabilities.FILES_READ, HohenheimCapabilities.SHELL,
                HohenheimCapabilities.BACKUPS)) {
            assertThat(old.hasCapability(InstanceModel.MODEL_ID, legacyServer, verb))
                .as("step 20: never " + verb + ", which he never held").isFalse();
        }
        assertThat(ProjectPeople.peopleOf(List.of(legacy)).getFirst()).as("step 20: a whole member, no role")
            .extracting(ProjectPeople.Person::role, ProjectPeople.Person::whole)
            .containsExactly(tuple(null, true));
        assertThat(ProjectPeople.mayManagePeople(old, legacy)).as("step 20: not its people").isFalse();
        assertThat(Projects.mayCreateInto(old, legacy)).as("step 20: creates into it as before").isTrue();
        assertThat(Projects.mayCreate(old, legacy.get(ProjectModel.ID), null))
            .as("step 20: with the global permission alone, as before").isFalse();

        // 21. The People list through the address reads as many times whatever its people and servers number.
        String people = "/manage/" + HohenheimSlugs.PROJECT_MEMBERS;
        assertThat(door(port, people, member)).as("step 21: People opens for the Manager").startsWith("HTTP/1.1 200")
            .contains(PREFIX + "Helper").contains(PREFIX + "Newcomer").doesNotContain(PREFIX + "Old")
            // Each person as his face, name and address; a Manager's May in his role's own word.
            .contains("zn-auth-person-cell").contains("Everything")
            // A row opens the change dialog: its title is that dialog's button, never a link (PanelAction.rowDefault).
            .containsPattern("<button[^>]*class=\"cms-row-link\"[^>]*data-action-id=\"hohenheim:project_person_role\"");
        Runnable peopleList = () -> {
            try {
                door(port, people, member);
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        };
        peopleList.run();
        DatasourceProbe.Statements fewPeople = probe.statementsOf(peopleList);
        int fewTrips = probe.roundTrips();
        for (int more = 0; more < 3; more++) {
            Projects.adoptRecord(feeny, InstanceModel.MODEL_ID, ApiSupport.instance(PREFIX + "feeny-grown-" + more));
            ProjectPeople.setRole(TenantConduits.operator(), feeny,
                user(ApiSupport.user(PREFIX + "grown-" + more + "@door.test", PREFIX + "Grown " + more)),
                ProjectRoles.HELPER, List.of(Objects.requireNonNull(ProjectRoles.right("console_power")),
                    Objects.requireNonNull(ProjectRoles.right("backups"))));
        }
        peopleList.run();
        DatasourceProbe.Statements morePeople = probe.statementsOf(peopleList);
        System.out.println("People at the address: " + fewTrips + " round trips, by table " + tablesOf(fewPeople));
        assertThat(probe.roundTrips()).as("step 21: flat as people and servers grow")
            .withFailMessage(() -> "step 21: " + fewTrips + " round trips grew to " + probe.roundTrips()
                + "\nfew: " + tablesOf(fewPeople) + "\nmore: " + tablesOf(morePeople))
            .isEqualTo(fewTrips);
        assertThat(door(port, people, sessionFor(helperId).token()))
            .as("step 21: THE ASSERTION -- a Helper is refused People, never shown an empty list (S2.4)")
            .startsWith("HTTP/1.1 403").doesNotContain(PREFIX + "Newcomer").doesNotContain("No people yet");
        // The Databases row and list stand behind one gate (S3.6): a Helper without Backups is offered neither and the
        // list does not open by its address, though Feeny has a database he sees on Home; given Backups, Download
        // backup is his and both are there.
        Row feenyDatabase = Models.get(DatabaseModel.class).createEmptyRow();
        Map.<String, Object>of(DatabaseModel.NAME.getName(), PREFIX + "feeny_db", DatabaseModel.ENGINE.getName(),
            "mysql", DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_DEDICATED,
            DatabaseModel.HOST_ID.getName(), HostModel.localHostId(), DatabaseModel.DB_NAME.getName(), "feenydb",
            DatabaseModel.DB_USER.getName(), "feenydb", DatabaseModel.DB_PASSWORD.getName(),
            "feeny-db-secret-password", DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE)
            .forEach(feenyDatabase::set);
        Models.get(DatabaseModel.class).save(feenyDatabase);
        Projects.adoptRecord(feeny, DatabaseModel.MODEL_ID, feenyDatabase.get(DatabaseModel.ID));
        String databasesList = "/manage/" + HohenheimSlugs.DATABASES;
        String helperSession = sessionFor(helperId).token();
        assertThat(door(port, databasesList, helperSession))
            .as("step 21: THE ASSERTION -- a Helper without Backups does not open the Databases list (S3.6)")
            .startsWith("HTTP/1.1 404");
        assertThat(door(port, "/manage/" + HohenheimSlugs.APPS, helperSession)).as("step 21: nor is it in his rail")
            .doesNotContain("href=\"" + databasesList + "\"");
        ProjectPeople.setRole(TenantConduits.operator(), feeny, user(helperId), ProjectRoles.HELPER,
            List.of(Objects.requireNonNull(ProjectRoles.right("console_power")),
                Objects.requireNonNull(ProjectRoles.right("backups"))));
        assertThat(door(port, databasesList, helperSession))
            .as("step 21: THE ASSERTION -- with Backups the list opens").startsWith("HTTP/1.1 200");
        assertThat(door(port, "/manage/" + HohenheimSlugs.APPS, helperSession)).as("step 21: and his rail offers it")
            .contains("href=\"" + databasesList + "\"");
        ProjectPeople.setRole(TenantConduits.operator(), feeny, user(helperId), ProjectRoles.HELPER,
            List.of(Objects.requireNonNull(ProjectRoles.right("console_power"))));
        HardDeletes.row(Models.get(DatabaseModel.class), feenyDatabase);
        // A Helper's rights read as a list, never "Console and power and Backups" (S2.7), as the words are read: each
        // right is its own microcopy element, so the page's markup is left out.
        assertThat(door(port, people, member).replaceAll("<[^>]+>", "")).as("step 21: rights in a short list")
            .contains("Console and power, Backups").doesNotContain("Console and power and Backups");

        // 22. Two Managers each demoting the other at once never leave the project without one: the second change
        //     waits for the first one's commit behind the project's people fence and is refused as the last Manager.
        Row pair = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Pair"));
        UUID firstId = ApiSupport.user(PREFIX + "first@door.test", PREFIX + "First");
        UUID secondId = ApiSupport.user(PREFIX + "second@door.test", PREFIX + "Second");
        for (UUID manager : List.of(firstId, secondId)) {
            ProjectPeople.setRole(TenantConduits.operator(), pair, user(manager), ProjectRoles.MANAGER, List.of());
        }
        List<ProjectRoles.Right> console = List.of(Objects.requireNonNull(ProjectRoles.right("console_power")));
        Datasource datasource = Datasources.getDefault();
        ExecutorService rival = Executors.newSingleThreadExecutor();
        Future<?> rivalDemotion;
        try (SqliteLockWait lockWait = probe.observeLockWait()) {
            List<Future<?>> started = new ArrayList<>();
            datasource.withTransaction(transaction -> {
                ProjectPeople.setRole(TenantConduits.operator(), pair, user(firstId), ProjectRoles.HELPER, console);
                started.add(rival.submit(() -> ProjectPeople.setRole(TenantConduits.operator(), pair,
                    user(secondId), ProjectRoles.HELPER, console)));
                try {
                    assertThat(lockWait.await(Duration.ofSeconds(20)))
                        .as("step 22: the second demotion waits for the first one's transaction").isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("step 22: interrupted awaiting the second demotion", interrupted);
                }
            });
            rivalDemotion = started.getFirst();
        }
        try {
            assertThatThrownBy(() -> rivalDemotion.get(20, TimeUnit.SECONDS))
                .as("step 22: the second demotion reads the first and is refused")
                .hasCauseInstanceOf(Violations.class).hasMessageContaining("last_manager");
        } finally {
            rival.shutdownNow();
        }
        assertThat(ProjectPeople.peopleOf(List.of(pair)).getFirst()).as("step 22: one Manager is left")
            .filteredOn(person -> person.role() == ProjectRoles.MANAGER)
            .extracting(ProjectPeople.Person::subject).containsExactly(user(secondId));

        // 23. By tool: the operator gives a person a role in Feeny by its code and his address, reads the project's
        //     people, and takes him out again; a Manager's own key sets a Helper in his project the same way.
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(server, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        String feenyCode = Objects.requireNonNull(RecordCodes.codeUnjudged(ProjectModel.MODEL_ID,
            String.valueOf((Object) feeny.get(ProjectModel.ID))));
        UUID toolId = ApiSupport.user(PREFIX + "tool@door.test", PREFIX + "Tooled");
        McpHttpSession.Answer set = admin.call("project_person_set", Map.of("project", feenyCode,
            "email", PREFIX + "tool@door.test", "role", ProjectRoles.HELPER.key(), "shell", true,
            "request", UUID.randomUUID().toString()));
        assertThat(set.error()).as("step 23: " + set.text()).isFalse();
        assertThat(set.text()).as("step 23: the answer names the address and the role")
            .contains(PREFIX + "tool@door.test").contains("Helper");
        assertThat(roleIn(feeny, toolId)).as("step 23: a Helper by tool").isEqualTo(ProjectRoles.HELPER);
        McpHttpSession.Answer read = admin.call("read", Map.of("codes", List.of(feenyCode)));
        assertThat(read.text()).as("step 23: read of the project lists its people with their roles")
            .contains(PREFIX + "Tooled: Helper (Shell)").contains(PREFIX + "Member: Manager");
        // A second call is a patch: a right it does not name stays as it is; a value no choice takes is refused by
        // the values the choice takes.
        McpHttpSession.Answer patch = admin.call("project_person_set", Map.of("project", feenyCode,
            "email", PREFIX + "tool@door.test", "role", ProjectRoles.HELPER.key(), "files", "files_read",
            "request", UUID.randomUUID().toString()));
        assertThat(patch.error()).as("step 23: " + patch.text()).isFalse();
        assertThat(Objects.requireNonNull(ProjectPeople.personByAddress(feeny, PREFIX + "tool@door.test")).picks())
            .as("step 23: THE ASSERTION -- Shell stays beside the files right the second call named")
            .extracting(ProjectRoles.Right::key).containsExactlyInAnyOrder("shell", "files_read");
        McpHttpSession.Answer unfit = admin.call("project_person_set", Map.of("project", feenyCode,
            "email", PREFIX + "tool@door.test", "role", ProjectRoles.HELPER.key(), "files", true,
            "request", UUID.randomUUID().toString()));
        assertThat(unfit.error()).as("step 23: files true is refused").isTrue();
        assertThat(unfit.text()).as("step 23: in the values Files takes, never \"any value\"")
            .contains("none").contains("files_read").contains("files_change").doesNotContain("any value");
        McpHttpSession.Answer out = admin.call("project_person_set", Map.of("project", feenyCode,
            "email", PREFIX + "tool@door.test", "remove", true, "request", UUID.randomUUID().toString()));
        assertThat(out.error()).as("step 23: " + out.text()).isFalse();
        assertThat(roleIn(feeny, toolId)).as("step 23: and out again").isNull();
        McpHttpSession manager = McpCalls.presetSession(server, endpoint, memberId, PREFIX + "Member");
        McpHttpSession.Answer byManager = manager.call("project_person_set", Map.of("project", feenyCode,
            "email", PREFIX + "tool@door.test", "role", ProjectRoles.HELPER.key(), "console_power", true,
            "request", UUID.randomUUID().toString()));
        assertThat(byManager.error()).as("step 23: " + byManager.text()).isFalse();
        assertThat(roleIn(feeny, toolId)).as("step 23: a Manager's key invites him, holding nothing yet").isNull();
        ProjectPeople.accept(mainOf(toolId), feeny);
        assertThat(roleIn(feeny, toolId)).as("step 23: a Helper once he joins").isEqualTo(ProjectRoles.HELPER);

        // 24. A project's people are changed through People only: the sharing surfaces neither open on the project
        //     group's row nor write it, the operator's included; and a role is a person's, never a group's.
        UUID feenyGroup = Objects.requireNonNull(feeny.get(ProjectModel.GROUP_ID));
        assertThat(RecordSharing.mayOpen(TenantConduits.operator(), PermissionGroupModel.MODEL_ID, feenyGroup))
            .as("step 24: no sharing page opens on the row").isFalse();
        assertThat(keyOf(catchThrowable(() -> RecordSharing.setCells(TenantConduits.operator(),
                PermissionGroupModel.MODEL_ID, feenyGroup, GrantSubjectType.USER, strangerId,
                Map.of(HohenheimCapabilities.CONSOLE, true)))))
            .as("step 24: share_set's writer is refused there").isEqualTo("record_owned");
        assertThat(roleIn(feeny, strangerId)).as("step 24: and wrote nothing").isNull();
        UUID otherGroup = Objects.requireNonNull(other.get(ProjectModel.GROUP_ID));
        assertThat(keyOf(catchThrowable(() -> ProjectPeople.setRole(TenantConduits.operator(), feeny,
                new SubjectTag(GrantSubjectType.GROUP, otherGroup), ProjectRoles.HELPER,
                List.of(Objects.requireNonNull(ProjectRoles.right("console_power")))))))
            .as("step 24: a group holds no role").isEqualTo("role_person_only");

        // 25. A Manager adds an address nobody has an account for and one an account has, as Helpers of his project,
        //     without the right to create accounts: both alike all the way. The answers read the same, both are
        //     invitations People shows by the typed address alone (no name, no face), neither holds anything until
        //     he joins, and joining holds exactly the role picked; an address of the operator's own add is direct.
        String unknown = PREFIX + "unknown@door.test";
        String known = PREFIX + "known@door.test";
        UUID knownId = ApiSupport.user(known, PREFIX + "Known");
        Supplier<Long> invitationMails = () -> Models.get(DeliveryModel.class).find().noCache()
            .where(DeliveryModel.NOTIFICATION_KEY.eq(ZenitIds.id("invitation").toString())).count();
        long mailsBefore = invitationMails.get();
        String saidUnknown = doorReader.text(setPersonSaid(doorReader, Map.of("email", unknown,
            "role", ProjectRoles.HELPER.key(), "console_power", true)));
        String saidKnown = doorReader.text(setPersonSaid(doorReader, Map.of("email", known,
            "role", ProjectRoles.HELPER.key(), "console_power", true)));
        assertThat(saidUnknown.replace(unknown, "@")).as("step 25: both addresses answer alike")
            .isEqualTo(saidKnown.replace(known, "@")).contains("invited");
        // How they get in is said as it is: an invitation mail where mail reaches the address, else an
        // administrator's resend (this test host has no mail lane for addresses: AuthMail.canMail).
        boolean mailed = AuthMail.canMail(unknown);
        assertThat(saidUnknown).as("step 25: THE ASSERTION -- the answer says how they get in")
            .contains(mailed ? "an invitation was mailed to that address, the way in for them"
                : "no mail can reach that address from here: an administrator resends the invitation");
        assertThat(invitationMails.get()).as("step 25: and an invitation mail went out exactly where it says so")
            .isEqualTo(mailed ? mailsBefore + 1 : mailsBefore);
        Row invited = Objects.requireNonNull(Models.get(UserModel.class).findFirst(UserModel.EMAIL, unknown),
            "step 25: the invitation is an account");
        UUID invitedId = invited.get(UserModel.ID);
        for (UUID person : List.of(invitedId, knownId)) {
            assertThat(roleIn(feeny, person)).as("step 25: no role held before joining").isNull();
            assertThat(mainOf(person).hasCapability(InstanceModel.MODEL_ID, feenyServer,
                HohenheimCapabilities.POWER)).as("step 25: THE ASSERTION -- nothing of the project held").isFalse();
        }
        String listed = door(port, people, member);
        assertThat(listed).as("step 25: People shows both by the typed address").contains(unknown).contains(known)
            .contains("Invited: nothing until they accept.");
        assertThat(listed).as("step 25: and nothing of the account the known address names")
            .doesNotContain(PREFIX + "Known");
        // The known account is told of its invitation as the unknown address is told of its own, through the
        // notifications home; at Feeny's address the refusal leads it to its invitations on the main address.
        assertThat(Models.get(DeliveryModel.class).find().noCache()
            .where(DeliveryModel.NOTIFICATION_KEY.eq(HohenheimIds.id("project_invitation").toString()))
            .and(DeliveryModel.RECIPIENT_NAME.eq(PREFIX + "Known")).count()).as("step 25: the known account is told")
            .isPositive();
        assertThat(door(port, "/manage/" + HohenheimSlugs.APPS, sessionFor(knownId).token()))
            .as("step 25: at the address it is led to its invitation").startsWith("HTTP/1.1 403")
            .contains("data-refusal-invitation").contains(MAIN_URL + "/manage/" + HohenheimSlugs.PROJECT_INVITATIONS);
        assertThat(roleIn(other, invitedId)).as("step 25: of no other project").isNull();
        String link = Objects.requireNonNull(Invitations.resend(TenantConduits.operator(), invitedId).link());
        assertThat(Invitations.accept(link.substring(link.lastIndexOf('/') + 1), null, "a password long enough")
            .outcome()).as("step 25: the account invitation is accepted").isEqualTo(Invitations.Outcome.ACCEPTED);
        AccessContext invitee = mainOf(invitedId);
        assertThat(invitee.hasCapability(InstanceModel.MODEL_ID, feenyServer, HohenheimCapabilities.POWER))
            .as("step 25: an account now, still nothing of the project").isFalse();
        assertThat(httpGet("/manage/" + HohenheimSlugs.PROJECT_INVITATIONS, sessionFor(invitedId).token()).body())
            .as("step 25: his Invitations list the project with its Join").contains(PREFIX + "Feeny")
            .contains("Helper").contains("Join");
        OperationPipeline.invoke(OperationRequest.of(ProjectInvitationParts.ACCEPT, CmsPlacementSurface.ADMIN_ACTION)
            .caller(invitee).subjectKeys(List.of(String.valueOf((Object) feeny.get(ProjectModel.ID))))).value();
        assertThat(invitee.hasCapability(InstanceModel.MODEL_ID, feenyServer, HohenheimCapabilities.POWER))
            .as("step 25: joined, he holds what the role gives").isTrue();
        assertThat(invitee.hasCapability(InstanceModel.MODEL_ID, feenyServer, HohenheimCapabilities.FILES_READ))
            .as("step 25: and nothing more").isFalse();
        ProjectPeople.decline(mainOf(knownId), feeny);
        assertThat(ProjectPeople.peopleOf(List.of(feeny)).getFirst()).as("step 25: a declined invitation is gone")
            .noneMatch(person -> person.subject().equals(user(knownId)));
        assertThat(keyOf(catchThrowable(() -> ProjectPeople.accept(mainOf(knownId), feeny))))
            .as("step 25: and joins nothing").isEqualTo("invitation_none");
        // Withdrawn, an unknown address's invitation takes its never-used account with it; an account something else
        // holds (a role the operator gave it in another project) stays.
        String withdrawn = PREFIX + "withdrawn@door.test";
        String kept = PREFIX + "kept@door.test";
        ProjectPeople.set(TenantConduits.operator(), other, kept, ProjectRoles.HELPER,
            List.of(Objects.requireNonNull(ProjectRoles.right("console_power"))));
        for (String address : List.of(withdrawn, kept)) {
            setPerson(doorReader, Map.of("email", address, "role", ProjectRoles.HELPER.key(), "console_power", true));
            setPerson(doorReader, Map.of("email", address, "remove", true));
        }
        assertThat(Models.get(UserModel.class).findFirst(UserModel.EMAIL, withdrawn))
            .as("step 25: the withdrawn address's account is gone").isNull();
        assertThat(Models.get(UserModel.class).findFirst(UserModel.EMAIL, kept))
            .as("step 25: one holding a role elsewhere stays").isNotNull();
        // A refused role leaves nothing behind: the invitation and the grant are one transaction.
        String refusedAddress = PREFIX + "refused@door.test";
        assertThat(keyOf(catchThrowable(() -> ProjectPeople.set(doorReader, feeny, refusedAddress,
                ProjectRoles.HELPER, List.of()))))
            .as("step 25: a Helper of no right, refused after the invitation").isEqualTo("role_needs_rights");
        assertThat(Models.get(UserModel.class).findFirst(UserModel.EMAIL, refusedAddress))
            .as("step 25: and leaves no account").isNull();
        assertThat(Models.get(EmailVerificationModel.class).find()
            .where(EmailVerificationModel.EMAIL.eq(refusedAddress)).count())
            .as("step 25: nor an invitation").isZero();

        // 26. The operator sets what Feeny may use by tool: one template, one host, its quota; read says it.
        Row allowedTemplate = template(PREFIX + "allowed-game");
        Row otherTemplate = template(PREFIX + "other-game");
        int allowedHost = HostFixtures.admittedDockerHost(PREFIX + "feeny-host", 16384);
        int otherHost = HostFixtures.admittedDockerHost(PREFIX + "other-host", 65536);
        String templateCode = Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceTemplateModel.MODEL_ID,
            String.valueOf((Object) allowedTemplate.get(InstanceTemplateModel.ID))));
        String hostCode = Objects.requireNonNull(RecordCodes.codeUnjudged(HostModel.MODEL_ID,
            String.valueOf(allowedHost)));
        McpHttpSession.Answer allowed = admin.call("project_allowance_set", Map.of("code", feenyCode,
            "templates", List.of(templateCode), "hosts", List.of(hostCode), "request", UUID.randomUUID().toString()));
        assertThat(allowed.error()).as("step 26: " + allowed.text()).isFalse();
        assertThat(allowed.text()).as("step 26: the answer says what the project may use now")
            .contains("may use templates: " + allowedTemplate.get(InstanceTemplateModel.NAME));
        assertThat(admin.call("describe", Map.of("kind", "project")).text())
            .as("step 26: describe offers each template by the code the tool takes and its name, never its id")
            .contains(templateCode + " (" + allowedTemplate.get(InstanceTemplateModel.NAME) + ")");
        assertThat(ProjectAllowances.of(feeny)).as("step 26: stored as the group's grants")
            .isEqualTo(new ProjectAllowances.Allowance(Set.of(allowedTemplate.get(InstanceTemplateModel.ID)),
                Set.of(allowedHost)));
        assertThat(admin.call("read", Map.of("codes", List.of(feenyCode))).text())
            .as("step 26: read of the project says what it may use").contains(PREFIX + "allowed-game")
            .contains(PREFIX + "feeny-host").doesNotContain(PREFIX + "other-game");
        // The operator's "What it may use" tab is the same operation: his alone, its checkboxes posting the records'
        //     ids on the panel's surface; there he sets that one server may take up to 256 MB.
        ProjectAllowancePage useTab = new ProjectAllowancePage();
        assertThat(useTab.visibleFor(feeny, TenantConduits.operator())).as("step 26: the operator's tab").isTrue();
        assertThat(useTab.visibleFor(feeny, mainOf(memberId))).as("step 26: never a Manager's").isFalse();
        Map<String, Object> onTab = new LinkedHashMap<>();
        onTab.put("templates", List.of(String.valueOf((Object) allowedTemplate.get(InstanceTemplateModel.ID))));
        onTab.put("hosts", List.of(String.valueOf(allowedHost)));
        onTab.put("max_app_memory_mb", 256);
        onTab.put("max_memory_mb", 4096);
        OperationPipeline.invoke(OperationRequest.of(ProjectAllowanceParts.SET, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator())
            .subjectKeys(List.of(String.valueOf((Object) feeny.get(ProjectModel.ID))))
            .patch(onTab)).value();
        assertThat(ProjectAllowances.of(feeny)).as("step 26: the tab keeps what it may use")
            .isEqualTo(new ProjectAllowances.Allowance(Set.of(allowedTemplate.get(InstanceTemplateModel.ID)),
                Set.of(allowedHost)));
        assertThat(admin.call("read", Map.of("codes", List.of(feenyCode))).text())
            .as("step 26: and read says one server's ceiling").contains("256 MB");
        // The activity names what each save changed of Feeny's, each line marked as the save (S4.6).
        List<String> allowanceActs = actLines(feeny, HohenheimActivityAction.PROJECT_ALLOWANCE_CHANGED, 2);
        assertThat(allowanceActs.get(0)).as("step 26: THE ASSERTION -- the tool's save names its parts")
            .contains("changed the templates and servers " + PREFIX + "Feeny may use");
        assertThat(allowanceActs.get(1)).as("step 26: THE ASSERTION -- the tab's names the quota")
            .contains("changed the quota " + PREFIX + "Feeny may use");
        // On screen each choice says what it chooses in the project's words; the tool keeps naming codes.
        String useTabPage = adminGet("/admin/projects/" + feeny.get(ProjectModel.ID) + "/page/"
            + HohenheimSlugs.Tab.USE).body();
        assertThat(useTabPage).as("step 26: the tab speaks of choices")
            .contains("What a Creator of " + PREFIX + "Feeny may make a new server from.")
            .contains("Where " + PREFIX + "Feeny").contains("new things run.").doesNotContain("by their codes")
            // The quota in its own card, its memory with the "in use" gauge.
            .contains("What all of the project's things may use together.").contains("data-zf-meter")
            .containsPattern("<pl-usage-bar[^>]*value=\"0\"");
        assertThat(TenantConduits.operator().text(Objects.requireNonNull(ProjectAllowanceParts.SET.input().form()
                .entries().stream().filter(entry -> entry.name().equals("templates")).findFirst().orElseThrow()
                .help()))).as("step 26: the tool's words name codes").contains("by their codes");
        // The operator's People tab: the people first, the roles card under them, as at the address; the strip names
        // the tabs as the board does (board FO135 Project-People).
        String peopleTab = adminGet("/admin/projects/" + feeny.get(ProjectModel.ID) + "/page/"
            + HohenheimSlugs.Tab.MEMBERS).body();
        assertThat(peopleTab).as("step 26: the operator's People tab")
            .contains("What a role may do").contains("Everything in " + PREFIX + "Feeny")
            .as("step 26: THE ASSERTION -- the strip's first tab is Overview").containsPattern(">\\s*Overview\\s*<");
        assertThat(peopleTab.indexOf("data-cms-child-list=\"" + HohenheimSlugs.PROJECT_MEMBERS + "\""))
            .as("step 26: THE ASSERTION -- the people stand above What a role may do").isPositive()
            .isLessThan(peopleTab.indexOf("data-cms-child-list-band"));
        screens(null, "", "/admin/projects/" + feeny.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.MEMBERS,
            sessionToken, "f32-project-people");

        // 27. A Creator at the address sees only the allowed template, and "New server" on Home; a Helper does not.
        AccessContext creatorDoor = doorOf(creatorId, feeny, through);
        assertThat(templateNames(creatorDoor)).as("step 27: the catalog at the address is the project's")
            .contains(PREFIX + "allowed-game").doesNotContain(PREFIX + "other-game");
        String creatorSession = sessionFor(creatorId).token();
        assertThat(door(port, "/manage/" + HohenheimSlugs.PUT_ONLINE, creatorSession))
            .as("step 27: the New server chooser offers the allowed template alone").startsWith("HTTP/1.1 200")
            .contains(PREFIX + "allowed-game").doesNotContain(PREFIX + "other-game")
            .as("step 27: under the name of the button that opened it").contains("<title>New app")
            .contains(">Apps<")
            .doesNotContain("Creates the app, its address and its certificate in one go.");
        assertThat(Projects.mayCreateAtDoor(creatorDoor)).as("step 27: New server for the Creator").isTrue();
        assertThat(Projects.mayCreateAtDoor(helperDoor)).as("step 27: never for a Helper").isFalse();
        // A Creator of a project that has nothing yet still has its Home, where New server is.
        Row empty = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Empty"));
        ProjectPeople.setRole(TenantConduits.operator(), empty, user(creatorId), ProjectRoles.CREATOR, List.of());
        ProjectAllowances.set(TenantConduits.operator(), empty, new ProjectAllowances.Allowance(
            Set.of(allowedTemplate.get(InstanceTemplateModel.ID)), Set.of(allowedHost)));
        AccessContext emptyDoor = doorOf(creatorId, empty, new Door(through.kind(), "empty", PREFIX + "Empty"));
        assertThat(railOf(manage, emptyDoor)).as("step 27: Home for a Creator of a project with nothing yet")
            .contains(HohenheimSlugs.APPS);

        // 28. The Creator makes a server there: beyond what one server may take it is refused; within it, it lands in
        //     Feeny, on Feeny's host; growing it beyond the ceiling later is refused alike.
        assertThat(keyOf(catchThrowable(() -> new InstanceTemplates().createFromTemplate(allowedTemplate,
                PREFIX + "too-big", null, Map.of(), creatorDoor))))
            .as("step 28: a 512 MB server beyond the 256 MB ceiling").isEqualTo("app_memory_ceiling");
        assertThat(admin.call("project_allowance_set", Map.of("code", feenyCode, "max_app_memory_mb", 512,
            "request", UUID.randomUUID().toString())).error()).as("step 28: the ceiling raised").isFalse();
        int made = new InstanceTemplates().createFromTemplate(allowedTemplate, PREFIX + "made-at-door", null,
            Map.of(), creatorDoor);
        Row madeRow = Objects.requireNonNull(Models.get(InstanceModel.class).findById(made));
        assertThat(Projects.projectOf(InstanceModel.MODEL_ID, made)).as("step 28: it is Feeny's")
            .extracting(row -> (Object) row.get(ProjectModel.ID)).isEqualTo(feeny.get(ProjectModel.ID));
        assertThat((Object) madeRow.get(InstanceModel.HOST_ID)).as("step 28: on the allowed host")
            .isEqualTo(allowedHost);
        Map<String, Object> grown = new LinkedHashMap<>(InstanceModel.settingsOf(madeRow));
        grown.put(InstanceKindFields.MEMORY_LIMIT_MB, 1024);
        madeRow.set(InstanceModel.SETTINGS, grown);
        assertThat(keyOf(catchThrowable(() -> Models.get(InstanceModel.class).save(madeRow))))
            .as("step 28: grown beyond the ceiling").isEqualTo("app_memory_ceiling");
        // A question the template marks as the server's memory gives the server its memory, judged at that question
        // against the ceiling, and the New server form says beside it what Feeny has left.
        Row memoryQuestion = Models.get(InstanceTemplateVariableModel.class).createEmptyRow();
        memoryQuestion.set(InstanceTemplateVariableModel.TEMPLATE_ID, allowedTemplate.get(InstanceTemplateModel.ID));
        memoryQuestion.set(InstanceTemplateVariableModel.KEY, "MEMORY_MB");
        memoryQuestion.set(InstanceTemplateVariableModel.LABEL, "Memory");
        memoryQuestion.set(InstanceTemplateVariableModel.TYPE, IntegerVariableType.ID.toString());
        memoryQuestion.set(InstanceTemplateVariableModel.REQUIRED, false);
        memoryQuestion.set(InstanceTemplateVariableModel.ROLE, InstanceTemplateVariableModel.ROLE_MEMORY);
        Models.get(InstanceTemplateVariableModel.class).save(memoryQuestion);
        Violations atQuestion = (Violations) catchThrowable(() -> new InstanceTemplates().createFromTemplate(
            allowedTemplate, PREFIX + "asked-too-much", null, Map.of("MEMORY_MB", "2048"), creatorDoor));
        assertThat(keyOf(atQuestion)).as("step 28: beyond the ceiling at the question").isEqualTo(
            "app_memory_ceiling");
        assertThat(atQuestion.all().getFirst().fieldName()).as("step 28: on the question itself")
            .isEqualTo("MEMORY_MB");
        int asked = new InstanceTemplates().createFromTemplate(allowedTemplate, PREFIX + "asked-memory", null,
            Map.of("MEMORY_MB", "128"), creatorDoor);
        assertThat(InstanceModel.settingsOf(Objects.requireNonNull(Models.get(InstanceModel.class).findById(asked)))
            .get(InstanceKindFields.MEMORY_LIMIT_MB)).as("step 28: the server takes the answered memory")
            .isEqualTo(128);
        String newServer = door(port, "/manage/" + HohenheimSlugs.PUT_ONLINE + "?"
            + HohenheimParams.FROM_TEMPLATE_TEMPLATE.getName() + "=" + allowedTemplate.get(InstanceTemplateModel.ID),
            creatorSession);
        assertThat(newServer).as("step 28: the memory line stands by the memory question")
            .contains(PREFIX + "Feeny has").contains("One server may take up to");
        assertThat(newServer).as("step 28: its Where step in the project's words, never the operator's")
            .contains("Its name, as the people of " + PREFIX + "Feeny see it.")
            .doesNotContain("App name").doesNotContain("address of the proxy");

        // 29. Another template is refused alike by a forged post at the address, by the main address naming the
        //     project, and by tool.
        Map<String, Object> intoFeeny = Map.of("project_id", String.valueOf((Object) feeny.get(ProjectModel.ID)));
        assertThat(keyOf(catchThrowable(() -> new InstanceTemplates().createFromTemplate(otherTemplate,
                PREFIX + "forged", null, Map.of(), creatorDoor))))
            .as("step 29: a forged post at the address").isEqualTo("template_not_allowed");
        assertThat(keyOf(catchThrowable(() -> new InstanceTemplates().createFromTemplate(otherTemplate,
                PREFIX + "forged-main", null, intoFeeny, mainOf(creatorId)))))
            .as("step 29: the main address naming Feeny").isEqualTo("template_not_allowed");
        McpHttpSession creatorTools = McpCalls.presetSession(server, endpoint, creatorId, PREFIX + "Creator");
        McpHttpSession.Answer byTool = creatorTools.call("app_create_from_template", Map.of("template",
            Objects.requireNonNull(RecordCodes.codeUnjudged(InstanceTemplateModel.MODEL_ID,
                String.valueOf((Object) otherTemplate.get(InstanceTemplateModel.ID)))),
            "name", PREFIX + "by-tool", "project", feenyCode, "request", UUID.randomUUID().toString()));
        assertThat(byTool.error()).as("step 29: by tool, " + byTool.text()).isTrue();
        assertThat(Models.get(InstanceModel.class).find().where(InstanceModel.NAME.startsWith(PREFIX + "forged"))
            .count() + Models.get(InstanceModel.class).find().where(InstanceModel.NAME.eq(PREFIX + "by-tool")).count())
            .as("step 29: nothing was made").isZero();

        // 30. Beyond the quota the Creator is refused in the quota's own words; a project allowing nothing lets its
        //     Creators make nothing (and offers them no New server); the operator is bound by none of it.
        String bucket = OwnerBudget.INSTANCES.bucketOf(HohenheimAccess.packSubjects(Projects.ownerSubjectsOf(feeny)));
        long used = Quotas.usedOf(List.of(bucket)).getOrDefault(bucket, 0L);
        assertThat(admin.call("project_allowance_set", Map.of("code", feenyCode, "max_apps", (int) used,
            "request", UUID.randomUUID().toString())).error()).as("step 30: the quota is set").isFalse();
        assertThat(keyOf(catchThrowable(() -> new InstanceTemplates().createFromTemplate(allowedTemplate,
                PREFIX + "over-quota", null, Map.of(), creatorDoor))))
            .as("step 30: beyond the quota").isEqualTo("quota_reached");
        ProjectAllowances.set(TenantConduits.operator(), feeny, new ProjectAllowances.Allowance(Set.of(), Set.of()));
        assertThat(keyOf(catchThrowable(() -> new InstanceTemplates().createFromTemplate(allowedTemplate,
                PREFIX + "nothing-allowed", null, Map.of(), creatorDoor))))
            .as("step 30: a project allowing nothing").isEqualTo("template_not_allowed");
        assertThat(Projects.mayCreateAtDoor(creatorDoor)).as("step 30: and no New server").isFalse();
        // A fresh request: a scope's criteria are kept per request.
        assertThat(templateNames(doorOf(creatorId, feeny, through))).as("step 30: nor any template")
            .doesNotContain(PREFIX + "allowed-game", PREFIX + "other-game");
        assertThat(otherHost).as("fixture: a host Feeny never allowed").isNotEqualTo(allowedHost);

        // 31. Work started at Feeny's address carries its door caller to the end: a route the member himself released
        //     (his own grant on another project's site), claimed onto a site holding no grant yet (the one case the
        //     ACTOR is judged, ReleasedClaims.allows), stays quarantined against him there, since at the address he is
        //     Feeny's member alone, never his account's own walk; on the main address, his own authority, the same
        //     claim is the former owner taking it back.
        Model domains = Models.get(SiteDomainModel.class);
        String releasedName = PREFIX + "released.door.test";
        int releasing = site(other, PREFIX + "releasing");
        RecordGrants.grant(GrantSubjectType.USER, memberId, SiteModel.MODEL_ID, releasing,
            HohenheimCapabilities.MANAGE, true);
        domains.save(domainOn(domains, releasing, releasedName));
        PanelResourceCalls.delete(HohenheimSlugs.ADMIN, HohenheimSlugs.SITES, releasing, TenantConduits.operator());
        int fresh = ProxyTestSupport.setupSite("hohenheim:static", PREFIX + "reclaiming", PREFIX + "reclaiming",
            new LinkedHashMap<>()).get(SiteModel.ID);
        String claimKey = Objects.requireNonNull(Models.get(ReleasedRouteClaimModel.class).find()
            .where(ReleasedRouteClaimModel.HOSTNAME.eq(releasedName)).first(), "step 31: the release is ledgered")
            .get(ReleasedRouteClaimModel.CLAIM_KEY);
        AccessContext memberAtDoor = doorOf(memberId, feeny, through);
        assertThat(ExecutionIdentity.supply(ExecutionIdentity.caller(memberAtDoor, CallerChannel.of(memberAtDoor)),
                () -> ReleasedClaims.refusalFor(claimKey, SiteDomainModel.MATCH_EXACT, fresh)))
            .as("step 31: at the address the released route stays quarantined against him").isNotNull();
        AccessContext memberOnMain = mainOf(memberId);
        assertThat(ExecutionIdentity.supply(ExecutionIdentity.caller(memberOnMain, CallerChannel.of(memberOnMain)),
                () -> ReleasedClaims.refusalFor(claimKey, SiteDomainModel.MATCH_EXACT, fresh)))
            .as("step 31: on the main address he, its former owner, may take it back").isNull();

        // 32. The operator's People list is a table where it has room and cards on a phone, no role or right it names
        //     ever cut (S5.3: cards at every width beside a person named by a long address, one holding four rights of
        //     a server, one who signed in 22 days and 23 hours ago, unconfirmed addresses offering "Confirm address").
        //     A name that is one long word (the address of a person who gave no name) gives way first: it breaks
        //     inside itself over two lines and holds its column at the title's floor, so at 1280 the list is a table
        //     (its 950 px card needed 985 with that name held whole). Each width prints the list laid out whole as the
        //     stack measures it (every share whole) and every column at its least; 1024 is printed, not judged.
        //     The list is searched for these two alone, so the people the class's other journeys make never push
        //     them off its first page (run 114: 28 rows, these two on page 2).
        UUID nobodyId = ApiSupport.user(PREFIX + "rehearsal-nobody@example.invalid");
        ProjectPeople.setRole(TenantConduits.operator(), other, user(nobodyId), ProjectRoles.MANAGER, List.of());
        UUID tenantId = ApiSupport.user(PREFIX + "rehearsal-tenant@door.test", PREFIX + "Rehearsal Tenant");
        for (String right : List.of(HohenheimCapabilities.CONSOLE, HohenheimCapabilities.POWER,
                HohenheimCapabilities.CONFIG, HohenheimCapabilities.EXEC)) {
            RecordGrants.grant(GrantSubjectType.USER, tenantId, InstanceModel.MODEL_ID, feenyServer, right, true);
        }
        Row tenant = Objects.requireNonNull(Models.get(UserModel.class).findById(tenantId), "step 32: the tenant");
        tenant.set(UserModel.LAST_LOGIN_AT, Now.instant().minus(Duration.ofDays(22).plusHours(23)));
        Models.get(UserModel.class).save(tenant);
        inBrowser(null, "", sessionToken, new int[] {1440, 1280, 1024, 390}, (shown, width) -> {
            shown.navigate(url(null, "", "/admin/users?text=" + PREFIX + "rehearsal-"));
            settled(shown);
            shown.locator("pl-table-row[data-row-key='" + tenantId + "']").waitFor();
            shown.evaluate("() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))");
            System.out.println("step 32 people-list " + width + " " + shown.evaluate(PEOPLE_LIST_LAYOUT));
            shot(shown, "f30-operator-people");
            if (width != 1024) {
                assertThat(shown.locator(".cms-table-scroll[data-pl-fit-stack]").count())
                    .as("step 32: THE ASSERTION -- the people are " + (width == 390 ? "cards" : "a table") + " at "
                        + width).isEqualTo(width == 390 ? 1 : 0);
            }
            // A name with room is whole; a one-word name without it takes two lines, broken inside the word, and what
            // they do not hold rides its hover. At 1440 even the 37-character address is whole on its two lines.
            assertThat((List<?>) shown.evaluate("strict => [...document.querySelectorAll('pl-table-body"
                + " .zn-auth-person-name-words')].filter(n => n.scrollWidth > n.clientWidth + 1"
                + " || n.scrollHeight > n.clientHeight + 1).filter(n => strict || n.textContent.trim().includes(' ')"
                + " || getComputedStyle(n).webkitLineClamp !== '2'"
                + " || n.closest('.cms-cell-words').title !== n.textContent.trim()).map(n => n.textContent.trim())",
                width == 1440)).as("step 32: THE ASSERTION -- no name is cut past its two lines, the one-word address"
                    + " of rehearsal-nobody included, at " + width).isEmpty();
            assertThat(shown.locator("pl-table-row[data-row-key='" + tenantId + "'] pl-table-cell[data-column='role']"
                + " .cms-record-links").count()).as("step 32: the tenant's four rights are listed at " + width).isOne();
            assertThat((List<?>) shown.evaluate("() => [...document.querySelectorAll('pl-table-body pl-table-cell"
                + "[data-column=\"role\"] .cms-cell-clamp')].filter(c => c.scrollWidth > c.clientWidth + 1"
                + " || c.scrollHeight > c.clientHeight + 1).map(c => c.textContent.trim())"))
                .as("step 32: THE ASSERTION -- no role and nothing held is cut at " + width).isEmpty();
        });
    }

    /**
     * A provider's sign-in started at a project's address: the provider knows the main address's one callback alone,
     * which signs nobody in there and hands the sign-in to that address with a code it alone, in the browser that
     * started, opens once and within seconds.
     */
    @Test
    void aProvidersSignInAtTheAddressFinishesThereThroughTheMainAddressesOneCallback() throws Exception {
        RateLimitMiddleware.limiter().clear();
        Row rowan = addressed(PREFIX + "Rowan", ROWAN);
        addressed(PREFIX + "Lark", LARK);
        // The proxy reads its routes at start: one started before these addresses existed knows neither.
        if (proxy != null) {
            proxy.stop();
        }
        proxy = ProxyTestSupport.startProxy();
        int port = ProxyTestSupport.httpPort(proxy);
        Path accessLog = Files.createTempDirectory("hh-door-sign-in").resolve("access.log");
        String previousLog = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Logging.ACCESS_PATH);
        Boolean previousLogging = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Logging.ACCESS_TO_FILE);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_PATH, accessLog.toString());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_TO_FILE, true);
        FakeProteus realm = new FakeProteus("hohenheim-door");
        IdentityProviderRegistry.register(new ProteusIdentityProvider(REALM, "Proteus", realm.client(), null, false),
            AutoProvisioningSink.builder().build());
        FakeProteus.Person person = FakeProteus.Person.of(4207).vouching(PREFIX + "realm@door.test");
        String start = "/login/" + REALM + "/start";
        try {
            // 1. The address's sign-in page offers the provider the main address offers.
            assertThat(ProxyTestSupport.rawRequest(port, ROWAN, "/login")).as("step 1: at the address")
                .contains(start);
            assertThat(httpGet("/login", null).body()).as("step 1: as on the main address").contains(start);

            // 2. Starting there keeps the trip in the address's own session and sends the browser to the main
            //    address, asking the provider nothing yet.
            int asked = realm.requests().size();
            String departed = ProxyTestSupport.rawRequest(port, ROWAN, start, "Accept: text/html");
            assertThat(departed).as("step 2: a redirect").matches("(?s)HTTP/1.1 30\\d.*");
            String doorBrowser = cookieOf(departed);
            assertThat(doorBrowser).as("step 2: the address's own session").isNotNull();
            assertThat(ProxyTestSupport.headerValue(departed, "Location")).as("step 2: to the main address")
                .startsWith(MAIN_URL + start + "?trip=");
            assertThat(realm.requests()).as("step 2: the provider is not asked from the address").hasSize(asked);

            // 3. There the provider's own trip starts in the main session, returning to the one registered callback.
            String relayed = main(pathOf(ProxyTestSupport.headerValue(departed, "Location")), null);
            assertThat(relayed).as("step 3: to the realm").matches("(?s)HTTP/1.1 30\\d.*");
            String mainBrowser = cookieOf(relayed);
            assertThat(realm.lastRequest("create_login_session").get("return_url"))
                .as("step 3: the realm learns the main address's callback alone")
                .isEqualTo(MAIN_URL + "/login/" + REALM + "/callback");

            // 4a. A forged callback is refused and spends nothing of the door's sign-in: in the browser on its way it is
            //     read where that began, in any other here; it opens a session at neither.
            String forged = "/login/" + REALM + "/callback?rlid=forged&code=forged";
            String sentBack = main(forged, mainBrowser);
            String refusal = ProxyTestSupport.headerValue(sentBack, "Location");
            assertThat(refusal).as("step 4a: a forged callback goes back to the address, without a code")
                .startsWith("http://" + ROWAN + "/login/" + REALM + "/arrive?refused=");
            assertThat(cookieOf(sentBack)).as("step 4a: no session cookie on the main address").isNull();
            assertThat(atDoor(port, ROWAN, pathOf(refusal), doorBrowser)).as("step 4a: where it is refused")
                .startsWith("HTTP/1.1 401");
            assertThat(main(forged, null)).as("step 4a: a browser on no trip").startsWith("HTTP/1.1 401");

            // 4. The callback signs nobody in on the main address and sends the browser to the address with a code.
            String called = main(pathOf(realm.signIn(ProxyTestSupport.headerValue(relayed, "Location"), person)),
                mainBrowser);
            assertThat(called).as("step 4: on to the address").matches("(?s)HTTP/1.1 30\\d.*");
            String arrival = ProxyTestSupport.headerValue(called, "Location");
            assertThat(arrival).as("step 4: its arrival, carrying the code")
                .startsWith("http://" + ROWAN + "/login/" + REALM + "/arrive?code=");
            assertThat(cookieOf(called)).as("step 4: no session cookie on the main address").isNull();
            assertThat(ProxyTestSupport.headerValue(main("/manage/apps", mainBrowser), "Location"))
                .as("step 4: where nobody is signed in").contains("/login");
            String code = arrival.substring(arrival.indexOf("code=") + 5);
            String arrive = pathOf(arrival);

            // 5. The code opens nothing at another project's address, nor on the main address: a failed sign-in.
            assertThat(ProxyTestSupport.rawRequest(port, LARK, arrive, "Accept: text/html"))
                .as("step 5: at Lark's address").startsWith("HTTP/1.1 401");
            assertThat(main(arrive, mainBrowser)).as("step 5: on the main address").startsWith("HTTP/1.1 401");

            // 6. Nor in another browser it is handed to (login CSRF), even one with a sign-in of its own under way.
            assertThat(ProxyTestSupport.rawRequest(port, ROWAN, arrive, "Accept: text/html"))
                .as("step 6: a browser without the trip").startsWith("HTTP/1.1 401");
            String otherBrowser = cookieOf(ProxyTestSupport.rawRequest(port, ROWAN, start, "Accept: text/html"));
            assertThat(atDoor(port, ROWAN, arrive, otherBrowser)).as("step 6: a browser on its own trip")
                .startsWith("HTTP/1.1 401").contains("not started here");

            // 7. The browser that started opens the address's own session with it, a new one, and lands where it
            //    began: an account that is none of Rowan's people is told so.
            String opened = atDoor(port, ROWAN, arrive, doorBrowser);
            assertThat(opened).as("step 7: signed in").matches("(?s)HTTP/1.1 30\\d.*");
            assertThat(ProxyTestSupport.headerValue(opened, "Location")).as("step 7: back where it began")
                .isEqualTo("/");
            String signedIn = cookieOf(opened);
            assertThat(signedIn).as("step 7: a new session of the address").isNotNull().isNotEqualTo(doorBrowser);
            assertThat(atDoor(port, ROWAN, "/manage/apps", signedIn)).as("step 7: not part of Rowan")
                .startsWith("HTTP/1.1 403").contains("Not part of " + PREFIX + "Rowan");

            // 8. Used once: presented again it is a failed sign-in, whichever session carries it.
            for (String browser : List.of(doorBrowser, signedIn)) {
                assertThat(atDoor(port, ROWAN, arrive, browser)).as("step 8: replayed").startsWith("HTTP/1.1 401");
            }

            // 9. The account reads one sign-in, and neither its history nor any access-log line holds the code.
            Row account = Models.get(UserModel.class).find()
                .where(UserModel.EMAIL.eq(PREFIX + "realm@door.test")).first();
            assertThat(account).as("step 9: the realm's person has an account").isNotNull();
            UUID accountId = account.get(UserModel.ID);
            assertThat(RecordHistory.factKinds(Models.get(UserModel.class), accountId))
                .as("step 9: one sign-in, at the address").containsOnlyOnce(ZenitActivityAction.LOGIN);
            assertThat(String.valueOf(RecordHistory.of(Models.get(UserModel.class), accountId)))
                .as("step 9: no history line holds the code").doesNotContain(code);
            assertThat(Files.readString(accessLog)).as("step 9: the access log names its place only")
                .contains("/arrive?code=<token>").doesNotContain(code);

            // 10. Made one of Rowan's people, the same person signs in there again and finds Rowan's home.
            ProjectPeople.setRole(TenantConduits.operator(), rowan, user(accountId), ProjectRoles.MANAGER, List.of());
            String[] member = tripTo(port, ROWAN, realm, person);
            String home = cookieOf(atDoor(port, ROWAN, member[1], member[0]));
            assertThat(atDoor(port, ROWAN, "/manage/apps", home)).as("step 10: Rowan's home").startsWith("HTTP/1.1 200")
                .contains(PREFIX + "Rowan");

            // 10a. With "Keep me signed in on this device" ticked on the address's own sign-in page, the choice crosses the
            //      main address and the realm in the trip's own state, the realm asked to ask nothing: his session there
            //      is kept, where the one of step 10 is not.
            String signInPage = ProxyTestSupport.rawRequest(port, ROWAN, "/login", "Accept: text/html");
            Matcher ticked = Pattern.compile("href=\"(" + Pattern.quote(start) + "\\?(?:[^\"]*&amp;)?keep=(?!no\\b)[^\"]+)\"")
                .matcher(signInPage);
            assertThat(ticked.find()).as("step 10a: a way in for the ticked box").isTrue();
            String[] keeping = tripTo(port, ROWAN, ticked.group(1).replace("&amp;", "&"), cookieOf(signInPage), realm,
                person);
            assertThat(realm.lastRequest("create_login_session")).as("step 10a: asked once")
                .doesNotContainKey("offer_keep_signed_in");
            String kept = cookieOf(atDoor(port, ROWAN, keeping[1], keeping[0]));
            assertThat(SessionSignIn.isKept(Zenit.getSessionStore().get(SessionToken.of(kept))))
                .as("step 10a: THE ASSERTION -- kept at the address").isTrue();
            assertThat(SessionSignIn.isKept(Zenit.getSessionStore().get(SessionToken.of(home))))
                .as("step 10a: the unticked one is not").isFalse();

            // 11. A code lives seconds: past them it is a failed sign-in.
            String[] late = tripTo(port, ROWAN, realm, person);
            Duration offset = Now.offset();
            try {
                Now.setOffset(offset.plusSeconds(31));
                assertThat(atDoor(port, ROWAN, late[1], late[0])).as("step 11: too late").startsWith("HTTP/1.1 401");
            } finally {
                Now.setOffset(offset);
            }

            // 12. The address the callback sends to is read from data again, never from the request: an address
            //     turned off while its person was at the realm gets no code, and a ticket nobody minted starts no trip.
            String departedAgain = ProxyTestSupport.rawRequest(port, ROWAN, start, "Accept: text/html");
            String relayedAgain = main(pathOf(ProxyTestSupport.headerValue(departedAgain, "Location")), null);
            Row site = ProjectDoors.addressSitesOf(rowan).getFirst();
            site.set(SiteModel.ENABLED, false);
            Models.get(SiteModel.class).save(site);
            try {
                assertThat(main(pathOf(realm.signIn(ProxyTestSupport.headerValue(relayedAgain, "Location"), person)),
                    cookieOf(relayedAgain))).as("step 12: an address that is gone gets no code")
                    .startsWith("HTTP/1.1 401").doesNotContain("/arrive?code=");
            } finally {
                site.set(SiteModel.ENABLED, true);
                Models.get(SiteModel.class).save(site);
            }
            int before = realm.requests().size();
            assertThat(main(start + "?trip=k1.Zm9yZ2Vk.ABCDEFGHIJKLMNOPQRSTUV", null))
                .as("step 12: a forged ticket").startsWith("HTTP/1.1 401");
            assertThat(realm.requests()).as("step 12: asks the realm nothing").hasSize(before);
        } finally {
            IdentityProviderRegistry.unregister(REALM);
            realm.close();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_TO_FILE, previousLogging);
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Logging.ACCESS_PATH, previousLog);
        }
    }

    /**
     * A game server at a project's address, across both features: a Creator makes one from an allowed template with
     * its questions in the template's order, held to the allowance and the one-server memory ceiling, on an allowed
     * host, and it opens on Play; a Helper's rights decide exactly what Play and Players offer there, the operations
     * refusing what is not offered; a stopped server's Files and Play say one state word; and only someone who manages
     * the server arranges its Play cards, the same layout at the main address.
     *
     * AIDEV-NOTE: THE mapping of a Helper's rights to the game parts is the game action's gate: the "Console and
     * power" pick holds the console right, which the game action asks (InstanceOperations.GAME_ACTION), and every
     * game part (the action menus, quick commands, a list's Add) is drawn where that operation is offered; reading
     * who is online asks only that the server be seen. Arranging asks manage (ARRANGE_CARDS), which no Helper holds.
     */
    @Test
    void aGameServerAtTheAddressIsMadeAndPlayedAsFarAsItsPeoplesRightsGo() throws Exception {
        Row quarry = addressed(PREFIX + "Quarry", QUARRY);
        if (proxy != null) {
            proxy.stop();
        }
        proxy = ProxyTestSupport.startProxy();
        int port = ProxyTestSupport.httpPort(proxy);
        Door through = Objects.requireNonNull(Doors.resolve(QUARRY), "the address is Quarry's door");
        UUID creatorId = ApiSupport.user(PREFIX + "quarry-creator@door.test", PREFIX + "Quarry Creator");
        UUID managerId = ApiSupport.user(PREFIX + "quarry-manager@door.test", PREFIX + "Quarry Manager");
        UUID watcherId = ApiSupport.user(PREFIX + "quarry-watcher@door.test", PREFIX + "Quarry Watcher");
        UUID consoleId = ApiSupport.user(PREFIX + "quarry-console@door.test", PREFIX + "Quarry Console");
        ProjectPeople.setRole(TenantConduits.operator(), quarry, user(creatorId), ProjectRoles.CREATOR, List.of());
        ProjectPeople.setRole(TenantConduits.operator(), quarry, user(managerId), ProjectRoles.MANAGER, List.of());
        ProjectPeople.setRole(TenantConduits.operator(), quarry, user(watcherId), ProjectRoles.HELPER,
            List.of(Objects.requireNonNull(ProjectRoles.right("files_read"))));
        ProjectPeople.setRole(TenantConduits.operator(), quarry, user(consoleId), ProjectRoles.HELPER,
            List.of(Objects.requireNonNull(ProjectRoles.right("console_power"))));

        // a. The operator allows Quarry one game template and one host, one server at most 1024 MB. At the address
        //    the Creator's New server asks the template's questions in its order, never the keys' order.
        Row game = template(PREFIX + "quarry-game");
        Map<String, Object> gameSettings = new LinkedHashMap<>(InstanceModel.settingsOf(game));
        gameSettings.put(InstanceKindFields.PLAY_PAGE, true);
        gameSettings.put(GamePackages.SETTING, QUARRY_PACKAGE);
        game.set(InstanceTemplateModel.SETTINGS, gameSettings);
        Models.get(InstanceTemplateModel.class).save(game);
        int gameId = game.get(InstanceTemplateModel.ID);
        question(gameId, "VERSION", StringVariableType.ID.toString(), 0, null);
        question(gameId, "MEMORY_MB", IntegerVariableType.ID.toString(), 1, InstanceTemplateVariableModel.ROLE_MEMORY);
        question(gameId, "EULA", StringVariableType.ID.toString(), 2, null);
        int quarryHost = HostFixtures.admittedDockerHost(PREFIX + "quarry-host", 16384);
        Map<String, Object> allowance = new LinkedHashMap<>();
        allowance.put("templates", List.of(String.valueOf(gameId)));
        allowance.put("hosts", List.of(String.valueOf(quarryHost)));
        allowance.put("max_app_memory_mb", 1024);
        allowance.put("max_memory_mb", 8192);
        OperationPipeline.invoke(OperationRequest.of(ProjectAllowanceParts.SET, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator())
            .subjectKeys(List.of(String.valueOf((Object) quarry.get(ProjectModel.ID))))
            .patch(allowance)).value();
        String creator = sessionFor(creatorId).token();
        String newServer = atDoor(port, QUARRY, "/manage/" + HohenheimSlugs.PUT_ONLINE + "?"
            + HohenheimParams.FROM_TEMPLATE_TEMPLATE.getName() + "=" + gameId, creator);
        assertThat(newServer).as("step a: New server at the address").startsWith("HTTP/1.1 200");
        assertThat(List.of("VERSION", "MEMORY_MB", "EULA")).as("step a: the questions in the template's order")
            .allSatisfy(key -> assertThat(newServer).contains("name=\"variables." + key + "\""))
            .isSortedAccordingTo(Comparator.comparingInt(key -> newServer.indexOf("name=\"variables." + key + "\"")));
        AccessContext creatorDoor = doorOf(creatorId, quarry, through);
        Violations tooMuch = (Violations) catchThrowable(() -> new InstanceTemplates().createFromTemplate(game,
            PREFIX + "quarry-too-much", null, Map.of("VERSION", "1.21", "MEMORY_MB", "2048", "EULA", "true"),
            creatorDoor));
        assertThat(keyOf(tooMuch)).as("step a: beyond what one server may take, at the question")
            .isEqualTo("app_memory_ceiling");
        // The operator's own host pick prices the answered memory too: a host without room for it is refused there.
        // 2048 MB measured books 1280 MB after the default 768 MB host reserve.
        int smallHost = HostFixtures.admittedDockerHost(PREFIX + "quarry-small", 2048);
        assertThat(InstanceTemplates.hostRefusal(game, smallHost, OwnerBudget.INSTANCES.bucketOf(
                HohenheimAccess.packSubjects(Projects.ownerSubjectsOf(quarry))), 4096, null, null))
            .as("step a: a host without room for the answered memory is refused at the pick").isNotNull();
        // It judges the app the create would make (2026-11-30: a create naming a 512 MB reservation was priced at
        // its template's maximum): the host books the reservation named beside that maximum.
        assertThat(InstanceTemplates.hostRefusal(game, smallHost, OwnerBudget.INSTANCES.bucketOf(
                HohenheimAccess.packSubjects(Projects.ownerSubjectsOf(quarry))), 4096, 512, null))
            .as("step a: with a reservation it has room for, it is not").isNull();
        assertThat(InstanceTemplates.hostRefusal(game, quarryHost, OwnerBudget.INSTANCES.bucketOf(
                HohenheimAccess.packSubjects(Projects.ownerSubjectsOf(quarry))), 512, null, null))
            .as("step a: one with room is not").isNull();
        int made = new InstanceTemplates().createFromTemplate(game, PREFIX + "quarry-server", null,
            Map.of("VERSION", "1.21", "MEMORY_MB", "512", "EULA", "true"), creatorDoor);
        Row madeRow = Objects.requireNonNull(Models.get(InstanceModel.class).findById(made));
        assertThat((Object) madeRow.get(InstanceModel.HOST_ID)).as("step a: on the allowed host").isEqualTo(quarryHost);
        assertThat(Projects.projectOf(InstanceModel.MODEL_ID, made)).as("step a: Quarry's")
            .extracting(row -> (Object) row.get(ProjectModel.ID)).isEqualTo(quarry.get(ProjectModel.ID));
        assertThat(InstanceModel.settingsOf(madeRow).get(InstanceKindFields.MEMORY_LIMIT_MB))
            .as("step a: with the answered memory").isEqualTo(512);
        String opened = atDoor(port, QUARRY, CmsRoutes.open(HohenheimSlugs.MANAGE, HohenheimSlugs.INSTANCES, made)
            .toUrl(), creator);
        assertThat(ProxyTestSupport.headerValue(opened, "Location")).as("step a: it opens on Play")
            .contains("/manage/" + HohenheimSlugs.INSTANCES + "/" + made + "/page/" + HohenheimSlugs.Tab.PLAY);

        // b. A server of Quarry that answers: what Play and Players offer follows the Helper's rights, exactly.
        // The workloads' daemon is the hermetic fake: Play's console and the Files tab's sibling reach it.
        FakeDockerDaemon daemon = new FakeDockerDaemon();
        daemon.install();
        daemon.installContainerKind();
        try (FakeMinecraftServer server = FakeMinecraftServer.start(0, 20).withRcon("rcon-g2-secret")) {
            server.playing("skerit", "Woutie_");
            server.answer("banlist players", "There are 0 ban(s):");
            server.answer("whitelist list", "There are 1 whitelisted player(s): LotteBuilds");
            int appId = GameAppRows.packagedApp(PREFIX + "quarry-live", gameId, null, server,
                "RCON_PASSWORD");
            Projects.adoptRecord(quarry, InstanceModel.MODEL_ID, appId);
            Row app = Objects.requireNonNull(Models.get(InstanceModel.class).findById(appId));
            List<InstanceFigures.Figure> figures = new CopyOnWriteArrayList<>();
            Map<Integer, InstanceFigures.Subscription> watching = InstanceFigures.subscribe(List.of(app), figures::add,
                id -> { }, true);
            try {
                Poll.until("step b: the server told its lists", Duration.ofSeconds(15), () -> figures.stream()
                    .anyMatch(figure -> figure.facts().containsKey("whitelisted")));
                String play = "/manage/" + HohenheimSlugs.INSTANCES + "/" + appId + "/page/" + HohenheimSlugs.Tab.PLAY;
                String players = "/manage/" + HohenheimSlugs.INSTANCES + "/" + appId + "/page/"
                    + HohenheimSlugs.Tab.PLAYERS;
                String watcher = sessionFor(watcherId).token();
                String watcherPlay = atDoor(port, QUARRY, play, watcher);
                assertThat(watcherPlay).as("step b: a Helper without the console right sees Play")
                    .startsWith("HTTP/1.1 200").contains("data-play-package").contains("data-game-player=\"skerit\"");
                // A player's menu is drawn only where the game action is offered (InstancePlayPage.packageCards
                // and GameListParts.rowsOf leave it out; hh-game-card.hwk and cell/game-player-menu.hwk draw none
                // for a null menu): its opener is sent with the page, so its absence is read there.
                String opener = "aria-label=\"What to do with skerit\"";
                assertThat(watcherPlay).as("step b: with no action menu, no quick command, no console line")
                    .doesNotContain(opener).doesNotContain("data-game-action=").doesNotContain("data-game-command=")
                    .doesNotContain("data-console-command");
                String watcherPlayers = atDoor(port, QUARRY, players, watcher);
                assertThat(watcherPlayers).as("step b: and who is online, by the view right alone")
                    .startsWith("HTTP/1.1 200").contains("data-game-row=\"skerit\"")
                    .contains("data-game-row=\"LotteBuilds\"");
                assertThat(watcherPlayers).as("step b: no whitelist Add, no row menu, no row's lone cross")
                    .doesNotContain("data-game-list-add").doesNotContain(opener).doesNotContain("data-game-action=");
                AccessContext watcherDoor = doorOf(watcherId, quarry, through);
                assertThat(OperationPipeline.offer(InstanceOperations.GAME_ACTION, watcherDoor, app))
                    .as("step b: the game action is not offered to him")
                    .isNotInstanceOf(OperationPipeline.Offer.Available.class);
                assertThat(catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                        InstanceOperations.GAME_ACTION, CmsPlacementSurface.ADMIN_ACTION).caller(watcherDoor)
                    .subjects(List.of(app)).form(Map.of(InstanceOperations.GAME_ACTION_NAME.getName(), "kick",
                        InstanceOperations.GAME_ACTION_PLAYER.getName(), "Woutie_"))).value()))
                    .as("step b: and refused when called directly").isInstanceOf(DomainRefusal.class);
                String console = sessionFor(consoleId).token();
                String consolePlay = atDoor(port, QUARRY, play, console);
                assertThat(consolePlay).as("step b: with the console right: the menus, the quick command, the console")
                    .contains(opener).contains("data-game-command=\"say\"").contains("data-console-command");
                assertThat(atDoor(port, QUARRY, players, console))
                    .as("step b: and the whitelist's Add, a whitelist row's cross, an online row's menu")
                    .contains("data-game-list-add=\"whitelist\"").contains("data-game-action=\"whitelist_remove\"")
                    .contains(opener);
                inBrowser(port, QUARRY, console, DESK, (shown, width) -> {
                    shown.navigate(url(port, QUARRY, play));
                    settled(shown);
                    shown.locator("button[" + opener + "]").first().click();
                    shown.waitForSelector("form.hh-game-action[data-game-action=\"kick\"]");
                    assertThat(List.<Object>copyOf((List<?>) shown.locator("form.hh-game-action:has([name=player])")
                            .evaluateAll("forms => forms.map(f => f.dataset.gameAction + '=' + f.player.value)")))
                        .as("step b: THE ASSERTION, skerit's menu opened offers him Kick").contains("kick=skerit");
                });
                AccessContext consoleDoor = doorOf(consoleId, quarry, through);
                assertThat(OperationPipeline.offer(InstanceOperations.GAME_ACTION, consoleDoor, app))
                    .as("step b: the game action is offered to him").isInstanceOf(OperationPipeline.Offer.Available.class);

                // d. Arranging: never a Helper's, whatever his rights; the Manager arranges at the address, and the
                //    layout is the server's, the same at the main address.
                assertThat(consolePlay).as("step d: no arranging for a Helper").doesNotContain("data-play-arrange");
                assertThat(OperationPipeline.offer(InstanceOperations.ARRANGE_CARDS, consoleDoor, app))
                    .as("step d: nor its operation").isNotInstanceOf(OperationPipeline.Offer.Available.class);
                String manager = sessionFor(managerId).token();
                assertThat(atDoor(port, QUARRY, play, manager)).as("step d: the Manager's way into arranging")
                    .contains("data-play-arrange");
                OperationPipeline.invoke(OperationRequest.of(InstanceOperations.ARRANGE_CARDS,
                        CmsPlacementSurface.ADMIN_ACTION).caller(doorOf(managerId, quarry, through))
                    .subjects(List.of(app)).form(Map.of("order", List.of("World", "Players")))).value();
                for (String page : List.of(atDoor(port, QUARRY, play, manager), httpGet(play, manager).body())) {
                    Matcher first = Pattern.compile("data-game-card=\"([^\"]+)\"").matcher(
                        page.substring(Math.max(0, page.indexOf("data-play-package"))));
                    assertThat(first.find() ? first.group(1).strip() : "").as("step d: World first, at both addresses")
                        .isEqualTo("World");
                }
                // The pages as drawn (hohenheim.screens): Play, arranging, Players, Startup and the address's Home
                // with this running server beside the stopped one made in step a.
                String startup = "/manage/" + HohenheimSlugs.INSTANCES + "/" + appId + "/page/"
                    + HohenheimSlugs.Tab.STARTUP;
                screens(port, QUARRY, play, manager, "play-running");
                screens(port, QUARRY, play + "?" + InstancePlayPage.ARRANGE_PARAM + "=1", manager, "play-arrange");
                screens(port, QUARRY, players, manager, "players");
                screens(port, QUARRY, startup, manager, "startup");
                screens(port, QUARRY, "/manage/" + HohenheimSlugs.APPS, manager, "home-running-and-stopped");
                screens(null, "", "/admin/" + HohenheimSlugs.INSTANCE_TEMPLATES + "/" + gameId + "/page/"
                    + HohenheimSlugs.Tab.GAME_PAGE, sessionToken, "template-game-page");
            } finally {
                watching.values().forEach(InstanceFigures.Subscription::close);
            }

            // c. Stopped: the Files tab (its sibling works while the server is down) and Play say one state word.
            GameAppRows.running(appId, InstanceModel.STATUS_STOPPED);
            String manager = sessionFor(managerId).token();
            String stoppedPlay = atDoor(port, QUARRY, "/manage/" + HohenheimSlugs.INSTANCES + "/" + appId
                + "/page/" + HohenheimSlugs.Tab.PLAY, manager);
            String stoppedFiles = atDoor(port, QUARRY, "/manage/" + HohenheimSlugs.INSTANCES + "/" + appId
                + "/page/" + HohenheimSlugs.Tab.FILES, manager);
            assertThat(stoppedFiles).as("step c: the Files tab answers while stopped").startsWith("HTTP/1.1 200");
            assertThat(stateWord(stoppedFiles)).as("step c: Files and Play say one state word")
                .isNotEmpty().isEqualTo(stateWord(stoppedPlay));
            assertThat(stoppedPlay).as("step c: Play quiet, naming no player").startsWith("HTTP/1.1 200")
                .doesNotContain("data-game-player=");
            screens(port, QUARRY, "/manage/" + HohenheimSlugs.INSTANCES + "/" + appId + "/page/"
                + HohenheimSlugs.Tab.PLAY, manager, "play-stopped");
        } finally {
            FakeDockerDaemon.restore();
            daemon.close();
        }
    }

    /**
     * What a project's people write and make reaches nothing beyond the project: a package's parent is one its writer
     * may read, and a missing and an unreadable one answer alike; a Creator keeps the kind its template made; a
     * create a role authorizes is placed nowhere outside its project, and at the project's address it is the
     * project's, never the person's.
     */
    @Test
    void aProjectsPeopleReachNothingBeyondTheirProject() throws Exception {
        Row vault = addressed(PREFIX + "Vault", "vault.door.test");
        UUID creatorId = ApiSupport.user(PREFIX + "vault-creator@door.test", PREFIX + "Vault Creator");
        ProjectPeople.setRole(TenantConduits.operator(), vault, user(creatorId), ProjectRoles.CREATOR, List.of());
        AccessContext creator = mainOf(creatorId);
        int app = ApiSupport.instance(PREFIX + "vault-app");
        Projects.adoptRecord(vault, InstanceModel.MODEL_ID, app);
        Row open = template(PREFIX + "vault-open");
        Map<String, Object> openSettings = new LinkedHashMap<>(InstanceModel.settingsOf(open));
        openSettings.put(GamePackages.SETTING, GameTemplateSeeder.MINECRAFT_PACKAGE);
        open.set(InstanceTemplateModel.SETTINGS, openSettings);
        Models.get(InstanceTemplateModel.class).save(open);
        Row hidden = template(PREFIX + "vault-hidden");
        hidden.set(InstanceTemplateModel.APPROVED_AT, null);
        hidden.set(InstanceTemplateModel.SETTINGS, openSettings);
        Models.get(InstanceTemplateModel.class).save(hidden);

        // 1. A Creator writes no package at all, whatever it builds on (an app's package is a member of its settings
        //    frozen to every tenant, templates are the operator's): a template he may not read, one nobody has and
        //    one he may read are refused alike, so no code is probed.
        Map<String, String> refusals = new LinkedHashMap<>();
        refusals.put("hidden", ownPackageAs(creator, app, Objects.requireNonNull(RecordCodes.codeUnjudged(
            InstanceTemplateModel.MODEL_ID, String.valueOf((Object) hidden.get(InstanceTemplateModel.ID))))));
        refusals.put("missing", ownPackageAs(creator, app, "TP999999"));
        refusals.put("open", ownPackageAs(creator, app, Objects.requireNonNull(RecordCodes.codeUnjudged(
            InstanceTemplateModel.MODEL_ID, String.valueOf((Object) open.get(InstanceTemplateModel.ID))))));
        assertThat(refusals).as("step 1: THE ASSERTION -- an unreadable parent, a missing and a readable one alike")
            .containsEntry("hidden", "tenant_field_frozen").containsEntry("missing", "tenant_field_frozen")
            .containsEntry("open", "tenant_field_frozen");
        // The merge is the server's: the operator's own write of the hidden parent stands for every reader after.
        assertThat(ownPackageAs(TenantConduits.operator(), app, Objects.requireNonNull(RecordCodes.codeUnjudged(
                InstanceTemplateModel.MODEL_ID, String.valueOf((Object) hidden.get(InstanceTemplateModel.ID))))))
            .as("step 1: the operator names any template").isNull();
        assertThat(GamePackages.of(Objects.requireNonNull(Models.get(InstanceModel.class).findById(app))))
            .as("step 1: and the app draws it, whoever reads it").isNotNull();

        // 2. A Creator keeps the kind its app was made with: no other kind is offered him, and a save changing it is
        //    refused; the operator changes it as before.
        Row stored = Objects.requireNonNull(Models.get(InstanceModel.class).findById(app));
        assertThat(ExecutionIdentity.supply(ExecutionIdentity.caller(creator, CallerChannel.of(creator)),
                () -> InstanceKinds.kindChangesOf(stored)))
            .as("step 2: only its own kind for the Creator").containsExactly("hohenheim:docker_container");
        assertThat(InstanceKinds.kindChangesOf(stored)).as("step 2: more for the operator").hasSizeGreaterThan(1);
        String otherKind = InstanceKinds.kindChangesOf(stored).stream()
            .filter(kind -> !"hohenheim:docker_container".equals(kind)).findFirst().orElseThrow();
        Throwable changed = ExecutionIdentity.supply(ExecutionIdentity.caller(creator, CallerChannel.of(creator)),
            () -> catchThrowable(() -> {
                Row changing = Objects.requireNonNull(Models.get(InstanceModel.class).findById(app));
                changing.set(InstanceModel.KIND, otherKind);
                Models.get(InstanceModel.class).save(changing);
            }));
        assertThat(changed).as("step 2: THE ASSERTION -- his save changing it is refused").isInstanceOf(
            Violations.class);
        assertThat((Object) Objects.requireNonNull(Models.get(InstanceModel.class).findById(app))
            .get(InstanceModel.KIND)).as("step 2: the kind stays").isEqualTo("hohenheim:docker_container");

        // 3. A create his role authorizes outside any project is placed nowhere: outside the project he has none.
        HostFixtures.admittedDockerHost(PREFIX + "vault-anywhere", 16384);
        Throwable placed = catchThrowable(() -> InstancePlacement.forActor(creator, null,
            InstancePlacement.Workload.of(InstanceKinds.getHandler("hohenheim:docker_container"),
                Map.of("image", "alpine"))));
        assertThat(placed).as("step 3: THE ASSERTION -- no host outside his project").isInstanceOf(Violations.class);

        // 4. At the project's address, a create naming no project is the project's: its owner is the project's
        //    group, never the person, and the one gate takes it into the project.
        Door through = Objects.requireNonNull(Doors.resolve("vault.door.test"), "the address is Vault's door");
        AccessContext atDoor = doorOf(creatorId, vault, through);
        assertThat(Projects.intoDoor(null, null, atDoor)).as("step 4: a create there goes into Vault")
            .isEqualTo(vault.get(ProjectModel.ID));
        assertThat(HohenheimAccess.creationOwnerSubjects(atDoor)).as("step 4: owned by Vault, never by the person")
            .isEqualTo(Projects.ownerSubjectsOf(vault));
    }

    /**
     * A project's people make databases on what the operator lets the project use, and see nothing else (board FO135
     * Project-May-Use, New-Database, Databases, Database-Servers): a database server for everyone or one project's
     * own, where a kind's new databases go, and a server of a database's own only where the project allows one.
     */
    @Test
    void aProjectsPeopleMakeDatabasesOnlyOnWhatItMayUse() throws Exception {
        // The databases made by tool provision in the background: the fake daemon stands in for Docker on every host
        // reached through this machine's socket, and the fake storage for their hosts' volume roots, so none touches
        // a real one.
        new FakeDockerDaemon().install();
        FakeHostVolumes.install();
        try {
            makeDatabasesOnlyOnWhatItMayUse();
        } finally {
            // The background provisioning settles on the fakes before they go, never on the real ones.
            DatabaseService.awaitProvisioningIdle(Duration.ofSeconds(30));
            FakeDockerDaemon.restore();
            FakeHostVolumes.uninstall();
        }
    }

    private void makeDatabasesOnlyOnWhatItMayUse() throws Exception {
        Row mine = addressed(PREFIX + "Mine", MINE);
        Row rival = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Rival"));
        if (proxy != null) {
            proxy.stop();
        }
        proxy = ProxyTestSupport.startProxy();
        int port = ProxyTestSupport.httpPort(proxy);
        Door through = Objects.requireNonNull(Doors.resolve(MINE), "the address is Mine's door");
        UUID creatorId = ApiSupport.user(PREFIX + "mine-creator@door.test", PREFIX + "Mine Creator");
        ProjectPeople.setRole(TenantConduits.operator(), mine, user(creatorId), ProjectRoles.CREATOR, List.of());
        AccessContext creatorDoor = doorOf(creatorId, mine, through);
        String creatorSession = sessionFor(creatorId).token();
        int host = HostFixtures.admittedDockerHost(PREFIX + "mine-db-host", 16384);
        // Its database servers and databases keep their data in Hohenheim folders: the host holds a volume quota.
        HostFixtures.giveVolumeQuota(host);
        Row general = databaseServer(PREFIX + "mysql-general", "mysql", host);
        Row second = databaseServer(PREFIX + "mysql-second", "mysql", host);
        Row postgres = databaseServer(PREFIX + "postgres-general", "postgres", host);
        Row rivals = databaseServer(PREFIX + "mysql-rival", "mysql", host);
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint,
            TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
        McpHttpSession creatorTools = McpCalls.presetSession(mcp, endpoint, creatorId, PREFIX + "Mine Creator");
        String mineCode = codeOf(ProjectModel.MODEL_ID, mine.get(ProjectModel.ID));
        String newDatabase = "/manage/" + HohenheimSlugs.DATABASES + "/new";

        // 1. The operator makes one server Rival's own by tool; the servers list says who may use each.
        McpHttpSession.Answer reserved = admin.call("database_server_set", Map.of("code", serverCode(rivals),
            "for_everyone", false, "only_for", codeOf(ProjectModel.MODEL_ID, rival.get(ProjectModel.ID)),
            "request", UUID.randomUUID().toString()));
        assertThat(reserved.error()).as("step 1: " + reserved.text()).isFalse();
        Row rivalsOwner = ProjectAllowances.ownersOf(List.of(stored(rivals))).get(rivals.get(DatabaseEngineModel.ID));
        assertThat(rivalsOwner).as("step 1: it belongs to Rival").isNotNull();
        assertThat((Object) rivalsOwner.get(ProjectModel.ID)).as("step 1: Rival").isEqualTo(rival.get(ProjectModel.ID));
        String serversList = adminGet("/admin/" + HohenheimSlugs.DATABASE_ENGINES).body();
        assertThat(serversList).as("step 1: the list says who may use each, in its new words")
            .contains("Who may use it").contains("Only for " + PREFIX + "Rival").contains("Everyone may use it")
            .contains("Database servers")
            .as("step 1: its lead says what is true now, the Databases card's very words")
            .contains("A host may run several of one kind, each for everyone or for one project.")
            .doesNotContain("when the first database needs it");
        assertThat(trailOf(serversList)).as("step 1: THE ASSERTION -- it heads with Databases / Database servers")
            .contains("href=\"/admin/" + HohenheimSlugs.DATABASES + "\"").contains(">Databases<")
            .contains(">Database servers<");
        assertThat(adminGet("/admin/" + HohenheimSlugs.DATABASE_ENGINES + "/new").body())
            .as("step 1: its help names where the project is picked, never a project beside it (S1.21)")
            .contains("the project you pick under Only for").doesNotContain("the project named beside it");

        // 2. Mine allows no database: nothing is offered at its address, and the gate and the tool refuse.
        assertThat(TenantDatabases.canAllocate(creatorDoor)).as("step 2: no New database").isFalse();
        assertThat(atDoor(port, MINE, "/manage/" + HohenheimSlugs.DATABASES, creatorSession))
            .as("step 2: no way to one on the address").doesNotContain(newDatabase);
        assertThat(keyOf(catchThrowable(() -> TenantDatabases.allocate(creatorDoor,
                new TenantDatabases.Request(PREFIX + "none", "mysql", null, false, null, null, null)))))
            .as("step 2: THE ASSERTION -- a forged post at the address").isEqualTo("databases_not_allowed");
        assertThat(creatorTools.call("database_set", Map.of("name", PREFIX + "by-tool", "engine", "mysql",
                "project", mineCode, "request", UUID.randomUUID().toString())).error())
            .as("step 2: and by tool naming Mine").isTrue();

        // 3. One MySQL server allowed: the kind says where it goes, no server is asked, PostgreSQL is not offered, and
        //    Rival's server is no choice on Mine's tab nor by tool.
        McpHttpSession.Answer one = admin.call("project_allowance_set", Map.of("code", mineCode,
            "database_servers_mysql", List.of(serverCode(general)), "request", UUID.randomUUID().toString()));
        assertThat(one.error()).as("step 3: " + one.text()).isFalse();
        assertThat(ProjectAllowances.of(mine).databases()).as("step 3: stored as Mine's grants")
            .isEqualTo(new ProjectAllowances.Databases(Set.of(id(general)), Set.of(), false));
        assertThat(TenantDatabases.canAllocate(doorOf(creatorId, mine, through))).as("step 3: New database").isTrue();
        assertThat(place(creatorDoor, mine, "mysql", null, false)).as("step 3: a MySQL database goes on it")
            .isEqualTo(new ProjectAllowances.DatabasePlace(id(general), false));
        assertThat(keyOf(catchThrowable(() -> place(creatorDoor, mine, "postgres", null, false))))
            .as("step 3: no PostgreSQL").isEqualTo("database_kind_not_allowed");
        String oneForm = atDoor(port, MINE, newDatabase, creatorSession);
        assertThat(oneForm).as("step 3: the form says where it goes and asks no server").startsWith("HTTP/1.1 200")
            .contains("It goes on " + PREFIX + "mysql-general").doesNotContain("name=\"database_server\"")
            .as("step 3: THE ASSERTION -- its one kind is said as a line, never one stretched segment")
            .contains("data-sole-choice=\"mysql\"").doesNotContain("<pl-toggle-group name=\"engine\"")
            .doesNotContain("name=\"placement\"").doesNotContain(PREFIX + "mysql-rival")
            .as("step 3: in the board's words: New database, Kind, created by Create database")
            .contains("<title>New database").contains("Cannot be changed afterwards.").contains("Create database")
            .contains("Letters, digits, dots, dashes and underscores.")
            .as("step 3: and no operator's words").doesNotContain("container and volume")
            .doesNotContain("engine container").doesNotContain("tmpfs").doesNotContain("this host shares");
        assertThat(ProjectAllowances.offeredTo(mine)).as("step 3: THE ASSERTION -- Rival's server is no choice of Mine")
            .extracting(row -> String.valueOf((Object) row.get(DatabaseEngineModel.NAME)))
            .contains(PREFIX + "mysql-general", PREFIX + "postgres-general").doesNotContain(PREFIX + "mysql-rival");
        String oneTab = adminGet("/admin/projects/" + mine.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.USE)
            .body();
        assertThat(oneTab).as("step 3: nor on its tab").contains(PREFIX + "mysql-general")
            .contains("May make databases")
            .doesNotContain(PREFIX + "mysql-rival")
            .as("step 3: per kind its servers as a checklist, each saying whose it is under its name")
            .contains("class=\"zf-array-checklist\"").contains("Everyone may use it")
            .as("step 3: THE ASSERTION -- one MySQL server ticked is no question: where new ones go is said by its"
                + " name, never an empty column nor a lone pick (board FO135, S2.1, S5.1)")
            .containsPattern("data-conditional-entry=\"database_default_mysql\"(?![^>]*hidden)[^>]*>")
            .containsPattern("data-sole-choice=\"" + id(general) + "\"[^>]*>(\\s*<[^>]*>)*\\s*"
                + Pattern.quote(PREFIX + "mysql-general"))
            .doesNotContain("<pl-select name=\"database_default_mysql\"")
            .as("step 3: switched off, what was chosen stays, said of nothing below it (S2.15)")
            .contains("what you chose for it stays").doesNotContain("what you chose below stays");
        assertThat(admin.call("read", Map.of("codes", List.of(mineCode))).text())
            .as("step 3: THE ASSERTION -- read says where new ones go as the panel does, and why (S2.10)")
            .contains("new databases go to: " + PREFIX + "mysql-general (MySQL, the only one)");
        assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "database_servers_mysql",
                List.of(serverCode(general), serverCode(rivals)), "request", UUID.randomUUID().toString())).error())
            .as("step 3: nor by tool").isTrue();
        assertThat(ProjectAllowances.of(mine).databases().servers()).as("step 3: nothing changed")
            .containsExactly(id(general));
        // The one server is no question by tool either: its code names the server Mine may use, which a call need not
        // name and is refused by name for naming. Nor is where it lives, which Mine does not let its people choose: a
        // server of its own asked anyway is refused by name, never made on the shared one unsaid.
        McpHttpSession.Answer named = creatorTools.call("database_set", Map.of("name", PREFIX + "named", "engine",
            "mysql", "project", mineCode, DatabaseRecordWrites.ENGINE, serverCode(general),
            "request", UUID.randomUUID().toString()));
        assertThat(named.error()).as("step 3: " + named.text()).isTrue();
        assertThat(named.text()).as("step 3: the one server is no choice its form asks")
            .contains(DatabaseRecordWrites.ENGINE + " cannot be set here").doesNotContain("Nothing here is named");
        McpHttpSession.Answer own = creatorTools.call("database_set", Map.of("name", PREFIX + "named", "engine",
            "mysql", "project", mineCode, "placement", DatabaseModel.PLACEMENT_DEDICATED,
            "request", UUID.randomUUID().toString()));
        assertThat(own.error()).as("step 3: " + own.text()).isTrue();
        assertThat(own.text()).as("step 3: THE ASSERTION -- a choice Mine's form never asks is refused by name")
            .contains("placement cannot be set here");
        assertThat(Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.contains(PREFIX + "named"))
            .count()).as("step 3: nothing was made").isZero();
        screens(port, MINE, newDatabase, creatorSession, "db5-new-database-one");

        // 4. Two MySQL servers, the second the default: the pick opens there, the other may be picked, Rival's is
        //    unknown on the form and by tool. Made Mine's own, the second is the default without being picked.
        McpHttpSession.Answer two = admin.call("project_allowance_set", Map.of("code", mineCode,
            "database_servers_mysql", List.of(serverCode(general), serverCode(second)),
            "database_servers_postgres", List.of(serverCode(postgres)),
            "database_default_mysql", serverCode(second), "request", UUID.randomUUID().toString()));
        assertThat(two.error()).as("step 4: " + two.text()).isFalse();
        assertThat(place(creatorDoor, mine, "mysql", null, false)).as("step 4: THE ASSERTION -- the default")
            .isEqualTo(new ProjectAllowances.DatabasePlace(id(second), false));
        assertThat(place(creatorDoor, mine, "mysql", id(general), false)).as("step 4: or the one picked")
            .isEqualTo(new ProjectAllowances.DatabasePlace(id(general), false));
        assertThat(keyOf(catchThrowable(() -> place(creatorDoor, mine, "mysql", id(rivals), false))))
            .as("step 4: Rival's, picked by a forged post, is unknown").isEqualTo("database_server_unknown");
        String twoForm = atDoor(port, MINE, newDatabase, creatorSession);
        assertThat(twoForm).as("step 4: the form asks which of the two").contains("name=\"database_server\"")
            .contains(PREFIX + "mysql-second").contains(PREFIX + "mysql-general")
            .doesNotContain(PREFIX + "mysql-rival");
        Matcher serverPick = Pattern.compile("<pl-select\\s+name=\"database_server\"[^>]*>").matcher(twoForm);
        assertThat(serverPick.find()).as("step 4: the pick is drawn").isTrue();
        assertThat(serverPick.group()).as("step 4: THE ASSERTION -- a pick always holding a value has no clear (x)")
            .doesNotContainPattern("\\bclearable(?!=\"false\")");
        assertThat(twoForm).as("step 4: THE ASSERTION -- one Create database, at the foot; none in the heading")
            .doesNotContain("<cms-record-save").contains("data-cms-form-save");
        // The one argument naming a database's server for every caller, the administrator's as a project's people's.
        McpHttpSession.Answer rivalByTool = creatorTools.call("database_set", Map.of("name", PREFIX + "on-rival",
            "engine", "mysql", "project", mineCode, DatabaseRecordWrites.ENGINE, serverCode(rivals),
            "request", UUID.randomUUID().toString()));
        assertThat(rivalByTool.error()).as("step 4: nor by tool, " + rivalByTool.text()).isTrue();
        assertThat(rivalByTool.text()).as("step 4: Rival's is no record its people can name")
            .contains("Nothing here is named " + serverCode(rivals));
        assertThat(Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.contains(PREFIX + "on-rival"))
            .count()).as("step 4: nothing was made").isZero();
        // Its people learn by tool which servers Mine may use, by name and kind, and which takes new ones of its kind;
        // never Rival's, never the host any runs on. One of them named is where the database goes.
        McpHttpSession.Answer listed = creatorTools.call("list", Map.of("kind", "database_server"));
        assertThat(listed.error()).as("step 4: " + listed.text()).isFalse();
        assertThat(listed.text()).as("step 4: THE ASSERTION -- the servers Mine may use, listed by tool")
            .contains(serverCode(general), serverCode(second), serverCode(postgres))
            .contains(PREFIX + "mysql-general", PREFIX + "mysql-second", PREFIX + "postgres-general")
            .doesNotContain(serverCode(rivals)).doesNotContain(PREFIX + "mysql-rival");
        String secondRead = creatorTools.call("read", Map.of("codes", List.of(serverCode(second)))).text();
        assertThat(secondRead).as("step 4: its read names its kind and the project it is the default of")
            .contains(PREFIX + "mysql-second").containsPattern("(?m)^engine\\b")
            .containsPattern("(?m)^default_for\\b[^\\n]*" + Pattern.quote(PREFIX + "Mine"))
            .as("step 4: and never its host").doesNotContain(PREFIX + "mine-db-host");
        assertThat(creatorTools.call("read", Map.of("codes", List.of(serverCode(general)))).text())
            .as("step 4: the other is no default").doesNotContain("default_for");
        McpHttpSession.Answer onGeneral = creatorTools.call("database_set", Map.of("name", PREFIX + "on-general",
            "engine", "mysql", "project", mineCode, DatabaseRecordWrites.ENGINE, serverCode(general),
            "request", UUID.randomUUID().toString()));
        assertThat(onGeneral.error()).as("step 4: " + onGeneral.text()).isFalse();
        Row onGeneralRow = Models.get(DatabaseModel.class).find()
            .where(DatabaseModel.NAME.contains(PREFIX + "on-general")).first();
        assertThat(onGeneralRow).as("step 4: made").isNotNull();
        assertThat((Object) onGeneralRow.get(DatabaseModel.ENGINE_ID)).as("step 4: on the server named, not the default")
            .isEqualTo(id(general));
        assertThat(Projects.projectOf(DatabaseModel.MODEL_ID, String.valueOf((Object) onGeneralRow.get(
            DatabaseModel.ID)))).as("step 4: Mine's").extracting(row -> (Object) row.get(ProjectModel.ID))
            .isEqualTo(mine.get(ProjectModel.ID));
        // Read and listed by the name Mine's person gave, never the stored one Mine's prefix leads; Mine is a fact of
        // its own beside it for the operator, and implied at Mine's own address.
        String onGeneralCode = codeOf(DatabaseModel.MODEL_ID, onGeneralRow.get(DatabaseModel.ID));
        String onGeneralStored = onGeneralRow.get(DatabaseModel.NAME);
        assertThat(onGeneralStored).as("step 4: stored under Mine's prefix").isNotEqualTo(PREFIX + "on-general")
            .endsWith("-" + PREFIX + "on-general");
        assertThat(creatorTools.call("read", Map.of("codes", List.of(onGeneralCode))).text())
            .as("step 4: THE ASSERTION -- its person reads it by the name given").contains(PREFIX + "on-general")
            .doesNotContain(onGeneralStored);
        assertThat(admin.call("read", Map.of("codes", List.of(onGeneralCode))).text())
            .as("step 4: the operator reads Mine beside it by code and name")
            .containsPattern("(?m)^project\\b[^\\n]*: " + mineCode + "\\b[^\\n]*" + Pattern.quote(PREFIX + "Mine"))
            .contains(PREFIX + "on-general").doesNotContain(onGeneralStored);
        String onGeneralKey = String.valueOf((Object) onGeneralRow.get(DatabaseModel.ID));
        String operatorList = adminGet("/admin/" + HohenheimSlugs.DATABASES + "?filter.name=" + PREFIX + "on-general")
            .body();
        assertThat(operatorList).as("step 4: the operator's list names it as given, Mine in its Project column")
            .contains("data-cms-floor=\"" + PREFIX + "on-general\"")
            .doesNotContain("data-cms-floor=\"" + onGeneralStored + "\"").contains(">Project<")
            .contains(">" + PREFIX + "Mine</a>");
        assertThat(adminGet("/admin/" + HohenheimSlugs.DATABASES + "/" + onGeneralKey + "/page/overview").body())
            .as("step 4: its page is titled as given and says Mine; the connection keeps the stored identifier")
            .containsPattern("<title>[^<]*" + Pattern.quote(PREFIX + "on-general"))
            .doesNotContainPattern("<title>[^<]*" + Pattern.quote(onGeneralStored))
            .contains(PREFIX + "Mine").contains((String) onGeneralRow.get(DatabaseModel.DB_NAME));
        assertThat(RecordReadLines.listed(DatabaseModel.MODEL_ID, List.of(onGeneralKey), TenantConduits.operator())
            .getOrDefault(onGeneralKey, List.of())).extracting(RecordReadLines.Line::name)
            .as("step 4: away from it the project is a line of its own").contains("project");
        assertThat(RecordReadLines.listed(DatabaseModel.MODEL_ID, List.of(onGeneralKey), creatorDoor)
            .getOrDefault(onGeneralKey, List.of())).extracting(RecordReadLines.Line::name)
            .as("step 4: at Mine's own address its project is implied").doesNotContain("project");
        HardDeletes.row(Models.get(DatabaseModel.class), onGeneralRow);
        assertThat(admin.call("read", Map.of("codes", List.of(mineCode))).text())
            .as("step 4: read of the project says where its databases go").contains(PREFIX + "mysql-second");
        assertThat(twoForm).as("step 4: the pick says where new ones go, the kind no longer does")
            .contains("New databases go to " + PREFIX + "mysql-second unless you pick another.");
        assertThat(adminGet("/admin/projects/" + mine.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.USE)
                .body())
            .as("step 4: THE ASSERTION -- the tab asks where new ones go of a kind with two ticked, the default picked;"
                + " one ticked says its one server (S2.1, S5.1)")
            .containsPattern("data-conditional-entry=\"database_default_mysql\"(?![^>]*hidden)[^>]*>")
            .contains("<pl-select name=\"database_default_mysql\"")
            .containsPattern("data-sole-choice=\"" + id(postgres) + "\"[^>]*>(\\s*<[^>]*>)*\\s*"
                + Pattern.quote(PREFIX + "postgres-general"))
            .doesNotContain("<pl-select name=\"database_default_postgres\"");
        screens(port, MINE, newDatabase, creatorSession, "db5-new-database-two");
        screens(null, "", "/admin/projects/" + mine.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.USE,
            sessionToken, "db5-project-may-use");
        screens(null, "", "/admin/" + HohenheimSlugs.DATABASE_ENGINES, sessionToken, "db5-database-servers");
        screens(null, "", "/admin/" + HohenheimSlugs.DATABASE_ENGINES + "/new", sessionToken,
            "db5-new-database-server");
        // No default chosen is its fallback picked (the first): the pick opens on it, and a default equal to where
        // new ones go anyway is stored as none (ProjectAllowanceParts.set).
        assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "database_default_mysql",
            serverCode(general), "request", UUID.randomUUID().toString())).error()).as("step 4: no default chosen")
            .isFalse();
        assertThat(ProjectAllowances.of(mine).databases().defaults()).as("step 4: none stored").isEmpty();
        assertThat(admin.call("database_server_set", Map.of("code", serverCode(second), "for_everyone", false,
            "only_for", mineCode, "request", UUID.randomUUID().toString())).error()).as("step 4: second is Mine's")
            .isFalse();
        assertThat(place(creatorDoor, mine, "mysql", null, false)).as("step 4: Mine's own is its default")
            .isEqualTo(new ProjectAllowances.DatabasePlace(id(second), false));
        assertThat(ProjectAllowances.offeredTo(rival)).as("step 4: and Rival no longer sees it")
            .extracting(row -> String.valueOf((Object) row.get(DatabaseEngineModel.NAME)))
            .doesNotContain(PREFIX + "mysql-second").contains(PREFIX + "mysql-rival");
        // Unticking Mine's own server by tool is refused in words and keeps it Mine's, allowed and its default (S2.2:
        // it used to wipe its Only for; then it was kept unsaid); the tab ticks it, "Only for" Mine under it, as the
        // board draws it, and read names it as Mine's own.
        McpHttpSession.Answer untick = admin.call("project_allowance_set", Map.of("code", mineCode,
            "database_servers_mysql", List.of(serverCode(general)), "request", UUID.randomUUID().toString()));
        assertThat(untick.error()).as("step 4: " + untick.text()).isTrue();
        assertThat(untick.text()).as("step 4: THE ASSERTION -- refused in words, never quietly kept")
            .contains(PREFIX + "mysql-second is only for " + PREFIX + "Mine and stays allowed to it");
        assertThat(ProjectAllowances.ownersOf(List.of(stored(second))).get(id(second)))
            .as("step 4: THE ASSERTION -- second stays Mine's own").isNotNull()
            .extracting(row -> (Object) row.get(ProjectModel.ID)).isEqualTo(mine.get(ProjectModel.ID));
        assertThat(ProjectAllowances.of(mine).databases().servers()).as("step 4: and allowed to Mine")
            .contains(id(second), id(general));
        String ownTab = adminGet("/admin/projects/" + mine.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.USE)
            .body();
        assertThat(ownTab).as("step 4: the tab ticks Mine's own, Only for Mine under it (board FO135)")
            .containsPattern("data-value=\"" + id(second) + "\"[^>]*>\\s*<pl-checkbox\\s[^>]*\\bchecked\\b[^>]*"
                + "name=\"database_servers_mysql\"")
            .contains("Only for " + PREFIX + "Mine")
            .as("step 4: THE ASSERTION -- its own beside another ticked asks where new ones go, the own picked (S3.1)")
            .containsPattern("data-conditional-entry=\"database_default_mysql\"(?![^>]*hidden)[^>]*>");
        assertThat(admin.call("read", Map.of("codes", List.of(mineCode))).text())
            .as("step 4: read says its new MySQL databases go to Mine's own")
            .contains(PREFIX + "mysql-second (MySQL, the project's own)");
        // Another allowed server may be where new ones go, its own beside it: honoured, and said alike by the tool's
        // read and the create (S3.2: it answered ok and kept the own one unsaid).
        McpHttpSession.Answer chosen = admin.call("project_allowance_set", Map.of("code", mineCode,
            "database_default_mysql", serverCode(general), "request", UUID.randomUUID().toString()));
        assertThat(chosen.error()).as("step 4: " + chosen.text()).isFalse();
        assertThat(admin.call("read", Map.of("codes", List.of(mineCode))).text())
            .as("step 4: THE ASSERTION -- the chosen default, as read says it")
            .contains(PREFIX + "mysql-general (MySQL, chosen)");
        assertThat(place(creatorDoor, mine, "mysql", null, false)).as("step 4: THE ASSERTION -- and the create")
            .isEqualTo(new ProjectAllowances.DatabasePlace(id(general), false));
        assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "database_default_mysql",
            serverCode(second), "request", UUID.randomUUID().toString())).error())
            .as("step 4: back to Mine's own, which needs no choice").isFalse();
        assertThat(ProjectAllowances.of(mine).databases().defaults()).as("step 4: none stored again").isEmpty();
        McpHttpSession.Answer onlyOne = admin.call("project_allowance_set", Map.of("code", mineCode,
            "database_default_postgres", serverCode(postgres), "request", UUID.randomUUID().toString()));
        assertThat(onlyOne.error()).as("step 4: THE ASSERTION -- the one server named where it is all there is says"
            + " what the tab says, " + onlyOne.text()).isFalse();
        assertThat(ProjectAllowances.of(mine).databases().defaults()).as("step 4: and is stored as no choice made")
            .isEmpty();
        // 4b. By tool (S4.7): a chosen default is taken back by null or "", which says where new ones go now (Mine's
        //     own again). A list leaving out Mine's own, an empty one too, is refused in words: a call does what it says
        //     or is refused, and Mine's own held alone is named as itself.
        for (Object cleared : Arrays.asList(null, "")) {
            assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "database_default_mysql",
                serverCode(general), "request", UUID.randomUUID().toString())).error())
                .as("step 4b: general chosen").isFalse();
            Map<String, Object> clear = new LinkedHashMap<>();
            clear.put("code", mineCode);
            clear.put("database_default_mysql", cleared);
            clear.put("request", UUID.randomUUID().toString());
            McpHttpSession.Answer back = admin.call("project_allowance_set", clear);
            assertThat(back.error()).as("step 4b: THE ASSERTION -- " + cleared + " takes it back, " + back.text())
                .isFalse();
            assertThat(back.text()).as("step 4b: and says where new ones go now")
                .contains(PREFIX + "mysql-second (MySQL, the project's own)");
            assertThat(ProjectAllowances.of(mine).databases().defaults()).as("step 4b: none stored").isEmpty();
        }
        McpHttpSession.Answer noOther = admin.call("project_allowance_set", Map.of("code", mineCode,
            "database_servers_mysql", List.of(), "request", UUID.randomUUID().toString()));
        assertThat(noOther.error()).as("step 4b: THE ASSERTION -- [] leaves Mine's own out, " + noOther.text())
            .isTrue();
        assertThat(noOther.text()).as("step 4b: refused in the held option's words")
            .contains(PREFIX + "mysql-second is only for " + PREFIX + "Mine and stays allowed to it");
        McpHttpSession.Answer ownAlone = admin.call("project_allowance_set", Map.of("code", mineCode,
            "database_servers_mysql", List.of(serverCode(second)), "request", UUID.randomUUID().toString()));
        assertThat(ownAlone.error()).as("step 4b: Mine's own named alone, " + ownAlone.text()).isFalse();
        assertThat(ProjectAllowances.of(mine).databases().servers()).as("step 4b: Mine's own alone of MySQL")
            .contains(id(second)).doesNotContain(id(general));
        assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "database_servers_mysql",
            List.of(serverCode(general), serverCode(second)), "request", UUID.randomUUID().toString())).error())
            .as("step 4b: general allowed again").isFalse();
        // 4c. A default Mine is not offered is refused naming what it is offered, each server by its code and name,
        //     Mine's own among them (S4.7: "must be one of: 6", an internal number, Mine's own left out).
        McpHttpSession.Answer notOffered = admin.call("project_allowance_set", Map.of("code", mineCode,
            "database_default_mysql", serverCode(rivals), "request", UUID.randomUUID().toString()));
        assertThat(notOffered.error()).as("step 4c: " + notOffered.text()).isTrue();
        assertThat(notOffered.text()).as("step 4c: THE ASSERTION -- by code and name, Mine's own too")
            .contains("must be one of: " + serverCode(general) + " (" + PREFIX + "mysql-general), "
                + serverCode(second) + " (" + PREFIX + "mysql-second) (got: " + serverCode(rivals) + ")");
        assertThat(ProjectAllowances.of(mine).databases().defaults()).as("step 4c: nothing stored").isEmpty();
        // 4d. A server LIST naming one Mine is not offered is refused the same way, the item by its place in the list
        //     (S5.5: "database_servers_mysql.1: Choose one of the offered options", no server named).
        McpHttpSession.Answer listRefused = admin.call("project_allowance_set", Map.of("code", mineCode,
            "database_servers_mysql", List.of(serverCode(second), serverCode(rivals)),
            "request", UUID.randomUUID().toString()));
        assertThat(listRefused.error()).as("step 4d: " + listRefused.text()).isTrue();
        assertThat(listRefused.text()).as("step 4d: THE ASSERTION -- the list's item by code and name too")
            .contains("Parameter 'database_servers_mysql.1' must be one of: " + serverCode(general) + " (" + PREFIX
                + "mysql-general), " + serverCode(second) + " (" + PREFIX + "mysql-second) (got: "
                + serverCode(rivals) + ")");
        assertThat(ProjectAllowances.of(mine).databases().servers()).as("step 4d: nothing changed")
            .contains(id(general), id(second));

        // 5. A server of a database's own only where Mine allows one: refused and not shown, then offered with the
        //    memory it takes of Mine's.
        assertThat(keyOf(catchThrowable(() -> place(creatorDoor, mine, "redis", null, true))))
            .as("step 5: no server of its own").isEqualTo("database_own_server_not_allowed");
        assertThat(atDoor(port, MINE, newDatabase, creatorSession)).as("step 5: nor its question")
            .doesNotContain("name=\"placement\"").doesNotContain("Redis");
        assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "own_database_servers", true,
            "request", UUID.randomUUID().toString())).error()).as("step 5: allowed").isFalse();
        assertThat(place(creatorDoor, mine, "redis", null, true)).as("step 5: THE ASSERTION -- now its own")
            .isEqualTo(new ProjectAllowances.DatabasePlace(null, true));
        assertThat(place(creatorDoor, mine, "redis", null, null))
                .as("step 5: a kind on no shared server, asked nothing,"
                + " gets its own").isEqualTo(new ProjectAllowances.DatabasePlace(null, true));
        assertThat(keyOf(catchThrowable(() -> place(creatorDoor, mine, "redis", null, false))))
            .as("step 5: asked beside others it is refused, never quietly given its own")
            .isEqualTo("database_kind_lives_alone");
        assertThat(keyOf(catchThrowable(() -> place(creatorDoor, mine, DatabaseModel.ENGINE_MONGO, null, true))))
            .as("step 5: a kind with no allowed server is no kind of Mine's, its own server or not")
            .isEqualTo("database_kind_not_allowed");
        assertThat(atDoor(port, MINE, newDatabase, creatorSession)).as("step 5: where it lives is asked")
            .contains("name=\"placement\"").contains("On a server of its own").contains("Redis")
            .doesNotContain("MongoDB")
            .as("step 5: opened on MySQL, whose two servers are the pick's to name: no server in its words")
            .contains("On a shared database server")
            .as("step 5: no help of its own, never the kind's sentence twice")
            .doesNotContain("engine container")
            .as("step 5: its memory says the project's and what a blank gives (board FO135 New-Database-Own)")
            .contains("Left blank, it gets what its kind needs.");
        // A server named for a Redis database is refused by name, never left out unsaid: beside Redis the form holds
        // where it lives on a server of its own (the shared choice is MySQL's), where no server is picked.
        McpHttpSession.Answer otherKind = creatorTools.call("database_set", Map.of("name", PREFIX + "own-redis",
            "engine", "redis", "project", mineCode, DatabaseRecordWrites.ENGINE, serverCode(general),
            "request", UUID.randomUUID().toString()));
        assertThat(otherKind.error()).as("step 5: " + otherKind.text()).isTrue();
        assertThat(otherKind.text()).as("step 5: naming the argument and the choice it needs")
            .contains(DatabaseRecordWrites.ENGINE + " applies only when placement is shared");
        // A database on a server of its own is placed where Mine's new things run: refused in words while Mine allows
        // no host, on the one it allows once it does.
        McpHttpSession.Answer homeless = creatorTools.call("database_set", Map.of("name", PREFIX + "own-redis",
            "engine", "redis", "project", mineCode, "request", UUID.randomUUID().toString()));
        assertThat(homeless.error()).as("step 5: " + homeless.text()).isTrue();
        assertThat(homeless.text()).as("step 5: THE ASSERTION -- in words, naming Mine")
            .contains(PREFIX + "Mine has no host its new things may run on");
        assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "hosts",
            List.of(codeOf(HostModel.MODEL_ID, host)), "request", UUID.randomUUID().toString())).error())
            .as("step 5: a host allowed").isFalse();
        McpHttpSession.Answer placed = creatorTools.call("database_set", Map.of("name", PREFIX + "own-redis",
            "engine", "redis", "project", mineCode, "request", UUID.randomUUID().toString()));
        assertThat(placed.error()).as("step 5: " + placed.text()).isFalse();
        Row ownRedis = Objects.requireNonNull(Models.get(DatabaseModel.class).find()
            .where(DatabaseModel.NAME.contains(PREFIX + "own-redis")).first(), "step 5: made");
        assertThat((Object) ownRedis.get(DatabaseModel.HOST_ID)).as("step 5: THE ASSERTION -- on Mine's host")
            .isEqualTo(host);
        assertThat((Object) ownRedis.get(DatabaseModel.PLACEMENT)).as("step 5: on a server of its own")
            .isEqualTo(DatabaseModel.PLACEMENT_DEDICATED);
        Row ownEngine = DatabaseInstances.owned(ownRedis.get(DatabaseModel.ID));
        assertThat(ownEngine).as("step 5: its own server, reserved there").isNotNull();
        assertThat((Object) ownEngine.get(InstanceModel.HOST_ID)).as("step 5: on Mine's host too").isEqualTo(host);
        // A generated row goes only in its owner's scope, with what it holds, as its owner's own teardown removes it;
        // first the provisioning of its server settles, so no job of it writes what the teardown removes.
        assertThat(DatabaseService.awaitProvisioningIdle(Duration.ofSeconds(60)))
            .as("step 5: the provisioning of its own server settled").isTrue();
        OwnedInstances.inScopeUnchecked(DatabaseInstances.SOURCE, DatabaseModel.MODEL_ID,
            ownRedis.get(DatabaseModel.ID), () -> {
                HardDeletes.where(Models.get(InstanceVariableModel.class),
                    InstanceVariableModel.INSTANCE_ID.eq(ownEngine.get(InstanceModel.ID)));
                HardDeletes.where(Models.get(InstanceVolumeModel.class),
                    InstanceVolumeModel.INSTANCE_ID.eq(ownEngine.get(InstanceModel.ID)));
                HardDeletes.row(Models.get(InstanceModel.class), ownEngine);
            });
        HardDeletes.row(Models.get(DatabaseModel.class), ownRedis);
        // 5b. In a browser, at each width, the operator's New database asks what a project derives only while no project
        //     is chosen: Mine chosen takes the database name, password and backups away, the Backups heading with them
        //     (no heading stands over nothing), its host and kind stay.
        String backups = "pl-card.zf-form-section[data-section='backups']";
        String operatorNew = "/admin/" + HohenheimSlugs.DATABASES + "/new";
        List<String> derived = List.of("db_name", "password", "backup_target_id");
        Row mineMysql = ProjectAllowances.offerOf(mine).defaultOf("mysql");
        assertThat(mineMysql).as("step 5b: Mine has a MySQL server its new ones go to").isNotNull();
        inBrowser(null, "", sessionToken, (shown, width) -> {
            shown.navigate(url(null, "", operatorNew));
            settled(shown);
            for (String entry : derived) {
                assertThat(shown.locator("fieldset[data-conditional-entry='" + entry + "']").isVisible())
                    .as("step 5b: no project asks " + entry + ", " + width).isTrue();
            }
            assertThat(shown.locator(backups).isVisible()).as("step 5b: no project, the Backups section, " + width)
                .isTrue();
            shot(shown, "db7-operator-new-database");
            shown.locator("pl-field[data-path='project'] .pl-select-field").click();
            shown.locator("he-bottom .pl-select-popup[data-open] [role='option'][data-value='"
                + mine.get(ProjectModel.ID) + "']").click();
            shown.waitForCondition(() -> shown.locator("he-bottom .pl-select-popup[data-open]").count() == 0);
            waitForReactiveIdle(shown, "step 5b: Mine chosen");
            for (String entry : derived) {
                assertThat(shown.locator("fieldset[data-conditional-entry='" + entry + "']").isVisible())
                    .as("step 5b: THE ASSERTION -- Mine chosen derives " + entry + ", " + width).isFalse();
            }
            assertThat(shown.locator(backups).isVisible())
                .as("step 5b: THE ASSERTION -- no Backups heading over nothing, " + width).isFalse();
            assertThat(shown.locator("pl-field[data-path='server_id']").isVisible())
                .as("step 5b: the host stays the operator's to name, " + width).isTrue();
            assertThat(shown.locator("pl-toggle-group[name='engine'] pl-toggle-group-item[data-value='postgres']")
                .isVisible()).as("step 5b: the kind as the project's form draws it, " + width).isTrue();
            // The pick is the one change: what it switches off is nobody's edit ("8 unsaved changes" before).
            assertThat(shown.locator("[data-cms-unsaved-count]").getAttribute("data-cms-unsaved-count"))
                .as("step 5b: THE ASSERTION -- one unsaved change, the project, " + width).isEqualTo("1");
            shot(shown, "db7-operator-new-database-project");
            // The kind picked beside Mine, the server pick opens on Mine's default of it (S1 9): where a blank pick
            // puts the database anyway (ProjectAllowances.databasePlace), now shown.
            shown.locator("pl-toggle-group[name='engine'] pl-toggle-group-item[data-value='mysql']").click();
            waitForReactiveIdle(shown, "step 5b: MySQL picked");
            assertThat(String.valueOf(shown.evaluate("() => new FormData(document.querySelector("
                + "\"pl-field[data-path='engine_id']\").closest('form')).get('engine_id')")))
                .as("step 5b: THE ASSERTION -- the pick opens on Mine's default MySQL server, " + width)
                .isEqualTo(String.valueOf((Object) mineMysql.get(DatabaseEngineModel.ID)));
            shot(shown, "db7-operator-new-database-default-server");
        });
        Row kept = Models.get(DatabaseModel.class).createEmptyRow();
        Map.<String, Object>of(DatabaseModel.NAME.getName(), PREFIX + "mine_site", DatabaseModel.ENGINE.getName(),
            "mysql", DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_SHARED, DatabaseModel.HOST_ID.getName(),
            host, DatabaseModel.ENGINE_ID.getName(), id(general), DatabaseModel.DB_NAME.getName(), "minesite",
            DatabaseModel.DB_USER.getName(), "minesite", DatabaseModel.DB_PASSWORD.getName(), "mine-site-secret-password",
            DatabaseModel.STATUS.getName(), DatabaseModel.STATUS_ACTIVE).forEach(kept::set);
        Models.get(DatabaseModel.class).save(kept);
        Projects.adoptRecord(mine, DatabaseModel.MODEL_ID, kept.get(DatabaseModel.ID));
        assertThat(atDoor(port, MINE, "/manage/" + HohenheimSlugs.DATABASES + "/" + kept.get(DatabaseModel.ID),
                creatorSession))
            .as("step 5c: at the address a database's own page never asks where it lives")
            .startsWith("HTTP/1.1 200").doesNotContain("name=\"database_server\"")
            .doesNotContain("unless you pick another")
            .as("step 5c: THE ASSERTION -- it says where it really lives, its own MySQL server, as a fact")
            .contains("On " + PREFIX + "mysql-general").doesNotContain("On " + PREFIX + "postgres-general")
            .as("step 5c: THE ASSERTION -- its read-only page shows no form help (S2.13)")
            .doesNotContain("Letters, digits, dots, dashes and underscores.");
        screens(port, MINE, "/manage/" + HohenheimSlugs.DATABASES + "/" + kept.get(DatabaseModel.ID), creatorSession,
            "f2-database-at-address");
        screens(null, "", "/admin/" + HohenheimSlugs.DATABASES, sessionToken, "f2-databases-list");
        screens(null, "", "/admin/projects/" + mine.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.USE,
            sessionToken, "f2-may-use");
        // 5c. Its edit page, made for Mine, still says how to connect: the database name and user stand, since only a
        //     create asks for a project.
        String keptEdit = "/admin/" + HohenheimSlugs.DATABASES + "/" + kept.get(DatabaseModel.ID);
        inBrowser(null, "", sessionToken, (shown, width) -> {
            shown.navigate(url(null, "", keptEdit));
            settled(shown);
            for (String fact : List.of(DatabaseModel.DB_NAME.getName(), DatabaseModel.DB_USER.getName())) {
                assertThat(shown.locator("pl-field[data-path='" + fact + "']").isVisible())
                    .as("step 5c: a project's database still says " + fact + ", " + width).isTrue();
            }
            shot(shown, "db7-operator-edit-project-database");
        });
        screens(port, MINE, newDatabase, creatorSession, "db5-new-database-own");
        screens(port, MINE, "/manage/" + HohenheimSlugs.DATABASES, creatorSession, "db5-databases");
        screens(port, MINE, "/manage/" + HohenheimSlugs.APPS, creatorSession, "db5-home");
        // 5d. On a phone the list's rows stand as cards under the search box, edge to edge with it, and each card keeps
        //     its kept action, Download backup, a button on it (a card has no column a button could cover); the
        //     compact menu folds it no more.
        inBrowser(port, MINE, creatorSession, new int[] {390}, (shown, width) -> {
            shown.navigate(url(port, MINE, "/manage/" + HohenheimSlugs.DATABASES));
            settled(shown);
            shown.waitForCondition(() -> shown.locator(".cms-table-scroll[data-pl-fit-stack]").count() > 0);
            Locator row = shown.locator(".cms-resource-list-table pl-table-row[data-row-key]").first();
            assertThat(row.locator(".cms-row-action-lane pl-button").first().isVisible())
                .as("step 5d: THE ASSERTION -- Download backup stays a button on the card").isTrue();
            assertThat(row.locator(".cms-row-action-compact pl-button").first().isVisible())
                .as("step 5d: and no compact menu folds it").isFalse();
            double search = shown.locator(".cms-list-card-search").first().boundingBox().x;
            assertThat(row.boundingBox().x).as("step 5d: the card lines up with the search box")
                .isCloseTo(search, Offset.offset(1.0));
        });

        // 6. In a browser, at each width, the New database form follows its choices as they change: a server of its
        //    own takes the server pick away, PostgreSQL lives on its one server by name, Redis on a server of its own
        //    alone; on Mine's tab the kinds stand under the card's heads, and a second MySQL server ticked asks where
        //    new ones go.
        String pick = "fieldset[data-conditional-entry='database_server']";
        String wheres = "pl-choice-group[name='placement'] pl-choice-card";
        String kinds = "pl-toggle-group[name='engine'] pl-toggle-group-item";
        inBrowser(port, MINE, creatorSession, (shown, width) -> {
            shown.navigate(url(port, MINE, newDatabase));
            settled(shown);
            assertThat(shown.locator(pick).isVisible()).as("step 6: MySQL's two servers are the pick's, " + width)
                .isTrue();
            assertThat(shown.locator(kinds + "[data-value='postgres'] button").getAttribute("aria-label"))
                .as("step 6: THE ASSERTION -- each kind's segment is named by its kind, " + width)
                .isEqualTo("PostgreSQL");
            shown.click(wheres + "[data-value='" + DatabaseModel.PLACEMENT_DEDICATED + "'] button");
            waitForReactiveIdle(shown, "step 6: a server of its own");
            assertThat(shown.locator(pick).isVisible())
                .as("step 6: THE ASSERTION -- a server of its own holds no server pick, " + width).isFalse();
            shot(shown, "db5-new-database-own-chosen");
            shown.click(kinds + "[data-value='postgres'] button");
            waitForReactiveIdle(shown, "step 6: PostgreSQL");
            assertThat(shown.locator(wheres).allInnerTexts()).as("step 6: where it lives names its one server")
                .anySatisfy(text -> assertThat(text).contains("On " + PREFIX + "postgres-general"))
                .anySatisfy(text -> assertThat(text).contains("On a server of its own"));
            shot(shown, "db5-new-database-postgres");
            shown.click(kinds + "[data-value='redis'] button");
            waitForReactiveIdle(shown, "step 6: Redis");
            List<String> redis = shown.locator(wheres).allInnerTexts();
            assertThat(redis).as("step 6: Redis lives on a server of its own alone").hasSize(1);
            assertThat(redis.get(0)).as("step 6: its own server").contains("On a server of its own");
            assertThat(shown.content()).as("step 6: THE ASSERTION -- said once, by where it lives (S2.12)")
                .doesNotContain("It gets a server of its own");
            shot(shown, "db5-new-database-redis");
        });
        // A third MySQL server for everyone beside the general one, Mine's own second ticked beside them as a box.
        Row third = databaseServer(PREFIX + "mysql-third", "mysql", host);
        assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "database_servers_mysql",
            List.of(serverCode(general), serverCode(second), serverCode(third)),
            "request", UUID.randomUUID().toString())).error())
            .as("step 6: two MySQL servers for everyone beside Mine's own").isFalse();
        String defaultPick = "fieldset[data-conditional-entry='database_default_mysql']";
        String mysqlServers = "pl-fieldset[data-path='database_servers_mysql']";
        String thirdBox = mysqlServers + " pl-field[data-value='" + id(third) + "'] pl-checkbox";
        String generalBox = mysqlServers + " pl-field[data-value='" + id(general) + "'] pl-checkbox";
        inBrowser(null, "", sessionToken, (shown, width) -> {
            shown.navigate(url(null, "", "/admin/projects/" + mine.get(ProjectModel.ID) + "/page/"
                + HohenheimSlugs.Tab.USE));
            settled(shown);
            assertThat(shown.locator(".zf-row-title").allInnerTexts()).as("step 6: each kind heads its line")
                .contains("MySQL", "PostgreSQL");
            Locator heads = shown.locator("pl-field-row[heads] > div");
            assertThat(heads.allTextContents()).as("step 6: the heads, drawn once over the kinds")
                .containsExactly("Kind", "Database servers " + PREFIX + "Mine may use", "New databases go to");
            assertThat(heads.first().isVisible()).as("step 6: shown side by side alone, " + width)
                .isEqualTo(width > 390);
            assertThat(shown.locator(mysqlServers + " pl-field[data-value='" + id(second) + "'] pl-checkbox[checked]")
                .count()).as("step 6: Mine's own server ticked among them (board FO135), " + width).isEqualTo(1);
            assertThat(shown.locator(defaultPick).isVisible()).as("step 6: three MySQL servers ticked ask where")
                .isTrue();
            assertThat(shown.locator(defaultPick + " .pl-select-clear").count())
                .as("step 6: THE ASSERTION -- where new ones go is never cleared, no x, " + width).isZero();
            // Each box pressed is said ticked or not before what it asks follows: a lost press is named where it
            // happens. What it asks follows at the settle: a box announces its change once the cascade that ticked it
            // went idle and the form hands its values on behind a timer, both pending fills (run 558 read the pick at
            // idle 13 ms before it hid).
            String ticked = mysqlServers + " pl-checkbox[checked]";
            shown.click(thirdBox);
            waitForReactiveIdle(shown, "step 6: two MySQL servers");
            assertThat(shown.locator(thirdBox + "[checked]").count()).as("step 6: the third box unticked, " + width)
                .isZero();
            assertThat(shown.locator(ticked).count()).as("step 6: its own and the general one ticked, " + width)
                .isEqualTo(2);
            assertThat(shown.locator(defaultPick).isVisible())
                .as("step 6: THE ASSERTION -- its own beside one other still asks where (S3.1), " + width).isTrue();
            shown.click(generalBox);
            waitForReactiveIdle(shown, "step 6: Mine's own alone");
            assertThat(shown.locator(generalBox + "[checked]").count())
                .as("step 6: the general box unticked, " + width).isZero();
            assertThat(shown.locator(ticked).count()).as("step 6: its own alone ticked, " + width).isEqualTo(1);
            assertThat(shown.locator(defaultPick + " pl-select").count())
                .as("step 6: THE ASSERTION -- one ticked asks nothing, nothing to pick (S2.1), " + width).isZero();
            assertThat(shown.locator(defaultPick + " [data-sole-choice]").allInnerTexts())
                .as("step 6: THE ASSERTION -- and says where new ones go by its name, never an empty column (S5.1), "
                    + width).containsExactly(PREFIX + "mysql-second");
            shot(shown, "db5-may-use-one");
            shown.click(thirdBox);
            shown.click(generalBox);
            waitForReactiveIdle(shown, "step 6: three MySQL servers");
            assertThat(shown.locator(ticked).count()).as("step 6: the third and the general box ticked again, "
                + width).isEqualTo(3);
            assertThat(shown.locator(defaultPick).isVisible())
                .as("step 6: THE ASSERTION -- a second ticked asks where new ones go, " + width).isTrue();
            shot(shown, "db5-may-use-two");
            // Mine's own is held (S4.1): ticked and unchangeable, "Only for" Mine under it; pressing its box changes
            // nothing, it is posted whatever its box says, where new ones go stays asked, and the tab saves with it.
            String ownBox = mysqlServers + " pl-field[data-value='" + id(second) + "'][data-held] pl-checkbox";
            assertThat(shown.locator(ownBox + "[checked][disabled]").count())
                .as("step 6: THE ASSERTION -- Mine's own ticked and unchangeable, " + width).isEqualTo(1);
            shown.locator(ownBox).click(new Locator.ClickOptions().setForce(true));
            waitForReactiveIdle(shown, "step 6: Mine's own pressed");
            assertThat(shown.locator(ownBox + "[checked]").count()).as("step 6: still ticked, " + width).isEqualTo(1);
            assertThat(String.valueOf(shown.evaluate("() => new FormData(document.querySelector(\"" + mysqlServers
                + "\").closest('form')).getAll('database_servers_mysql').join(',')")))
                .as("step 6: it is posted, " + width).contains(String.valueOf(id(second)));
            assertThat(shown.locator(defaultPick).isVisible())
                .as("step 6: THE ASSERTION -- where new ones go stays asked, " + width).isTrue();
            shot(shown, "f20-may-use-own-held");
            // The quota stands as the card's one row, each cap's field beside the next (board FO135 Project-May-Use).
            if (width == 1440) {
                double memoryTop = shown.locator("pl-field[data-path='max_memory_mb']").boundingBox().y;
                for (String cap : List.of("max_disk_gb", "max_apps", "max_sites")) {
                    assertThat(shown.locator("pl-field[data-path='" + cap + "']").boundingBox().y)
                        .as("step 6: THE ASSERTION -- " + cap + " in the quota's one row").isCloseTo(memoryTop,
                            Offset.offset(1.0));
                }
            }
            // The page's Save stands in its heading beside the unsaved count while the tab is changed, and saves it.
            shown.locator("pl-field[data-path='max_disk_gb'] input:not([type='hidden'])").first()
                .fill(width == 1440 ? "500" : "600");
            waitForReactiveIdle(shown, "step 6: a disk quota typed");
            shot(shown, "f32-may-use-unsaved");
            Response saved = shown.waitForResponse(response -> response.url().contains("project_allowance_set")
                    && "POST".equals(response.request().method()),
                () -> shown.locator("[data-cms-record-save]").first().click());
            assertThat(saved.status()).as("step 6: THE ASSERTION -- the heading's Save saves the tab, Mine's own kept, "
                + width).isLessThan(400);
            assertThat(ProjectAllowances.of(mine).databases().servers()).as("step 6: all three kept, " + width)
                .contains(id(general), id(second), id(third));
        });
        // A refused save of the tab comes back to the tab, the field's error at its field, never a bare invoke page
        // (S2.1): a server no choice of Mine's, as a forged post names it.
        String useTab = adminGet("/admin/projects/" + mine.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.USE)
            .body();
        Matcher target = Pattern.compile("action=\"([^\"]*project_allowance_set[^\"]*)\"").matcher(useTab);
        assertThat(target.find()).as("step 6: the tab's form posts to the invoke route").isTrue();
        // Only the tab form's own hidden fields travel, as a browser posts that one form, with its Databases switch on
        // as it stands (the switch's hidden blank goes only while it is off); the MySQL servers it holds ticked are
        // replaced by the forged one, so the post names that server alone.
        String form = useTab.substring(useTab.lastIndexOf("<form", target.start()),
            useTab.indexOf("</form>", target.end()));
        StringBuilder posted = new StringBuilder("databases=true&database_servers_mysql=999999");
        Matcher hidden = Pattern.compile("<input type=\"hidden\" name=\"([^\"]+)\" value=\"([^\"]*)\"").matcher(form);
        while (hidden.find()) {
            if (List.of("databases", "database_servers_mysql").contains(hidden.group(1))) continue;
            posted.append('&').append(hidden.group(1)).append('=')
                .append(URLEncoder.encode(hidden.group(2).replace("&amp;", "&"),
                    StandardCharsets.UTF_8));
        }
        HttpResponse<String> refusedSave = adminPostForm(target.group(1).replace("&amp;", "&"), posted.toString());
        assertThat(refusedSave.statusCode()).as("step 6: the forged save is refused, not sent on to "
            + refusedSave.headers().firstValue("location").orElse("nowhere") + "; posted "
            + posted.toString().replaceAll("=[^&]*", "")).isEqualTo(422);
        assertThat(refusedSave.body()).as("step 6: THE ASSERTION -- drawn again on the tab, under the project's head")
            .contains("data-cms-page-action-form").contains(PREFIX + "Mine").contains("Address and look")
            .contains("Choose one of the offered options");
        assertThat(refusedSave.headers().firstValue(NavigationTransport.LOCATION_HEADER).orElse(""))
            .as("step 6: THE ASSERTION -- and its address is the tab's, never the invoke route")
            .endsWith("/admin/projects/" + mine.get(ProjectModel.ID) + "/page/" + HohenheimSlugs.Tab.USE)
            .doesNotContain("invoke");

        // 7. A New database form opened while Mine allows databases, and Mine switched off before it is sent: the
        //    submit is refused in Mine's own words, never a bare "not allowed", and nothing is made.
        ProjectAllowances.Databases allowed = ProjectAllowances.of(mine).databases();
        assertThat(allowed.mayMake()).as("step 7: Mine allows databases").isTrue();
        String refusedWords = PREFIX + "Mine does not let its people make databases.";
        inBrowser(port, MINE, creatorSession, (shown, width) -> {
            shown.navigate(url(port, MINE, newDatabase));
            settled(shown);
            shown.locator("pl-field[data-path='name'] input:not([type='hidden'])").first()
                .fill(PREFIX + "stale" + width);
            assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "databases", false,
                "request", UUID.randomUUID().toString())).error()).as("step 7: switched off, " + width).isFalse();
            shown.locator("[data-cms-form-save]").first().click();
            shown.waitForCondition(() -> shown.locator("body").innerText().contains(refusedWords));
            shot(shown, "f5-stale-form-refused");
            assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "databases", true,
                "request", UUID.randomUUID().toString())).error()).as("step 7: on for the next width").isFalse();
        });
        assertThat(Models.get(DatabaseModel.class).find().where(DatabaseModel.NAME.contains(PREFIX + "stale"))
            .count()).as("step 7: THE ASSERTION -- refused in words, nothing was made").isZero();

        // 7b. Switched off, Mine's people make no database, at the address nor by tool, and everything Mine allowed is
        //     kept for when it is on again (B7: off used to wipe the ticked servers, the defaults and the own servers).
        assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "databases", false,
            "request", UUID.randomUUID().toString())).error()).as("step 7b: switched off").isFalse();
        assertThat(ProjectAllowances.of(mine).databases()).as("step 7b: THE ASSERTION -- off keeps every other choice")
            .isEqualTo(new ProjectAllowances.Databases(allowed.servers(), allowed.defaults(), allowed.ownServers(),
                false));
        assertThat(TenantDatabases.canAllocate(doorOf(creatorId, mine, through))).as("step 7b: no New database")
            .isFalse();
        assertThat(keyOf(catchThrowable(() -> TenantDatabases.allocate(doorOf(creatorId, mine, through),
                new TenantDatabases.Request(PREFIX + "off", "mysql", null, false, null, null, null)))))
            .as("step 7b: nor by tool").isEqualTo("databases_not_allowed");
        assertThat(admin.call("read", Map.of("codes", List.of(mineCode))).text())
            .as("step 7b: its read says it is off").containsPattern("(?m)^may make databases\\b[^\\n]*\\bno\\b");

        // 8. Its people still see the databases made for it: on Home, which the rail now holds, not a Databases row.
        AccessContext off = doorOf(creatorId, mine, through);
        Panel manage = Objects.requireNonNull(PanelRegistry.getBySlug(HohenheimSlugs.MANAGE), "the manage panel");
        assertThat(Objects.requireNonNull(manage.entryBySlug(HohenheimSlugs.DATABASES)).hasInScopeRecords(off))
            .as("step 8: no Databases row in the rail").isFalse();
        assertThat(Objects.requireNonNull(manage.entryBySlug(HohenheimSlugs.APPS)).hasInScopeRecords(off))
            .as("step 8: THE ASSERTION -- Home is in the rail, though Mine allows no template").isTrue();
        assertThat(atDoor(port, MINE, "/manage/" + HohenheimSlugs.APPS, creatorSession))
            .as("step 8: Home lists the database, opening its page").contains(PREFIX + "mine_site")
            .contains("/manage/" + HohenheimSlugs.DATABASES + "/" + kept.get(DatabaseModel.ID))
            .as("step 8: THE ASSERTION -- its name is the link").containsPattern("<a [^>]*/manage/"
                + HohenheimSlugs.DATABASES + "/" + kept.get(DatabaseModel.ID) + "[/\"][^>]*>\\s*"
                + Pattern.quote(PREFIX + "mine_site") + "\\s*</a>")
            .as("step 8: a link of its own, drawn as a link: not the row's").doesNotContainPattern("/manage/"
                + HohenheimSlugs.DATABASES + "/" + kept.get(DatabaseModel.ID) + "\"[^>]*data-row-link")
            .as("step 8: used by nothing, it says so, as the Databases list does").contains("No app")
            .as("step 8: THE ASSERTION -- nothing it may put online is offered, not even in words")
            .doesNotContain("Put something online");
        screens(port, MINE, "/manage/" + HohenheimSlugs.APPS, creatorSession, "db5-home-no-databases");
        // The rail offers no Databases row here, so its list does not open by its address either (S3.6: one gate for
        // the row and the page); Home lists the databases with their Used by, as above.
        assertThat(atDoor(port, MINE, "/manage/" + HohenheimSlugs.DATABASES, creatorSession))
            .as("step 8: THE ASSERTION -- no Databases list by its address while the rail offers none (S3.6)")
            .startsWith("HTTP/1.1 404");

        // 9. Switched on again, Mine's people make databases where they did, nothing chosen again.
        assertThat(admin.call("project_allowance_set", Map.of("code", mineCode, "databases", true,
            "request", UUID.randomUUID().toString())).error()).as("step 9: switched on").isFalse();
        assertThat(ProjectAllowances.of(mine).databases()).as("step 9: THE ASSERTION -- as it was before step 7")
            .isEqualTo(allowed);
        assertThat(TenantDatabases.canAllocate(doorOf(creatorId, mine, through))).as("step 9: New database again")
            .isTrue();
        HardDeletes.row(Models.get(DatabaseModel.class), kept);
    }

    /**
     * A service account holds a role in one project as a person does (Gobelijn, 2026-12-16: the Ampcove install's
     * account had to be an administrator of the whole server): the operator gives it one by tool, it is shown as a
     * service account, its key reads exactly what a person's key with that role reads, it does the install's work in
     * its project and is refused, in words naming who may, what is the server's manager's; taken out or switched off,
     * its access ends at once.
     */
    @Test
    void aServiceAccountHoldsARoleInOneProjectAndReadsWhatAPersonWithItReads() throws Exception {
        new FakeDockerDaemon().install();
        FakeHostVolumes.install();
        try {
            serviceAccountInOneProject();
        } finally {
            DatabaseService.awaitProvisioningIdle(Duration.ofSeconds(30));
            FakeDockerDaemon.restore();
            FakeHostVolumes.uninstall();
        }
    }

    private void serviceAccountInOneProject() throws Exception {
        String serviceName = PREFIX + "Ampcove install";
        Row ampcove = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Ampcove"));
        Row elsewhere = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Elsewhere"));
        String ampcoveCode = codeOf(ProjectModel.MODEL_ID, ampcove.get(ProjectModel.ID));
        String elsewhereCode = codeOf(ProjectModel.MODEL_ID, elsewhere.get(ProjectModel.ID));
        int ampcoveApp = ApiSupport.instance(PREFIX + "ampcove-app");
        int elsewhereApp = ApiSupport.instance(PREFIX + "elsewhere-app");
        Projects.adoptRecord(ampcove, InstanceModel.MODEL_ID, ampcoveApp);
        Projects.adoptRecord(elsewhere, InstanceModel.MODEL_ID, elsewhereApp);
        String ampcoveAppCode = codeOf(InstanceModel.MODEL_ID, ampcoveApp);
        String elsewhereAppCode = codeOf(InstanceModel.MODEL_ID, elsewhereApp);
        int ampcoveDatabase = projectDatabase(PREFIX + "ampcove_dumped", ampcove);
        projectDatabase(PREFIX + "elsewhere_db", elsewhere);
        int host = HostFixtures.admittedDockerHost(PREFIX + "ampcove-host", 16384);
        HostFixtures.giveVolumeQuota(host);
        Row postgres = databaseServer(PREFIX + "ampcove-postgres", "postgres", host);
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        assertThat(admin.call("project_allowance_set", Map.of("code", ampcoveCode, "database_servers_postgres",
            List.of(serverCode(postgres)), "request", UUID.randomUUID().toString())).error())
            .as("step 0: Ampcove may make databases on its server").isFalse();
        // Gobelijn's shape: the offline command's service, seated as an administrator, its key "*,cap:*,mcp:hohenheim";
        // a person of the same role, and one of no role, hold keys of the same scopes.
        List<String> scopes = List.of("*", "cap:*", McpScopes.server(HohenheimMcpModule.SERVER_NAME));
        UUID serviceId = Accounts.createService(serviceName);
        AdministratorRole.ROLE.seat(serviceId);
        String serviceKey = ApiKeyService.issueToService(serviceId, serviceName, scopes, null).plaintext();
        McpHttpSession service = McpHttpSession.open(endpoint, McpCalls.bearer(serviceKey));
        UUID personId = ApiSupport.user(PREFIX + "ampcove-creator@door.test", PREFIX + "Ampcove Creator");
        ProjectPeople.setRole(TenantConduits.operator(), ampcove, user(personId), ProjectRoles.CREATOR, List.of());
        McpHttpSession person = McpHttpSession.open(endpoint, McpCalls.bearer(ApiKeyService.create(personId,
            PREFIX + "creator-key", scopes, null).plaintext()));
        UUID strangerId = ApiSupport.user(PREFIX + "ampcove-stranger@door.test", PREFIX + "Ampcove Stranger");
        McpHttpSession stranger = McpHttpSession.open(endpoint, McpCalls.bearer(ApiKeyService.create(strangerId,
            PREFIX + "stranger-key", scopes, null).plaintext()));
        UUID managerId = ApiSupport.user(PREFIX + "ampcove-manager@door.test", PREFIX + "Ampcove Manager");
        ProjectPeople.setRole(TenantConduits.operator(), ampcove, user(managerId), ProjectRoles.MANAGER, List.of());
        McpHttpSession manager = McpCalls.presetSession(mcp, endpoint, managerId, PREFIX + "Ampcove Manager");

        // 1. As an administrator the service reads every project's app; a Manager of Ampcove gives it no role, and a
        //    set naming both an address and a service, or a service no account is, is refused.
        assertThat(service.call("list", Map.of("kind", "app")).text()).as("step 1: the administrator's reach")
            .contains(PREFIX + "ampcove-app").contains(PREFIX + "elsewhere-app");
        McpHttpSession.Answer byManager = manager.call("project_person_set", Map.of("project", ampcoveCode,
            "service", serviceName, "role", ProjectRoles.CREATOR.key(), "request", UUID.randomUUID().toString()));
        assertThat(byManager.error()).as("step 1: a Manager gives a service account no role: " + byManager.text())
            .isTrue();
        assertThat(ProjectPeople.personOf(ampcove, user(serviceId))).as("step 1: it holds none").isNull();
        for (Map<String, Object> wrong : List.of(
                Map.<String, Object>of("email", PREFIX + "ampcove-stranger@door.test", "service", serviceName),
                Map.<String, Object>of("service", PREFIX + "No such tool"))) {
            Map<String, Object> call = new LinkedHashMap<>(wrong);
            call.putAll(Map.of("project", ampcoveCode, "role", ProjectRoles.CREATOR.key(),
                "request", UUID.randomUUID().toString()));
            assertThat(admin.call("project_person_set", call).error()).as("step 1: refused: " + wrong).isTrue();
        }

        // 2. THE CALLS: the operator gives it Creator in Ampcove by its name and takes its administrator seat away by
        //    its code, the People list's row action on it (or on a host: --unseat-administrator --name "Ampcove
        //    install"). The answer, the project's read and its People tab say it is a service account, made on the
        //    server, never a person.
        McpHttpSession.Answer given = admin.call("project_person_set", Map.of("project", ampcoveCode,
            "service", serviceName, "role", ProjectRoles.CREATOR.key(), "request", UUID.randomUUID().toString()));
        assertThat(given.error()).as("step 2: " + given.text()).isFalse();
        assertThat(given.text()).as("step 2: the answer names it as a service account")
            .contains(serviceName + ", a service account, is in the project as Creator");
        assertThat(adminGet("/admin/users?text=" + URLEncoder.encode(serviceName, StandardCharsets.UTF_8)).body())
            .as("step 2: the People list offers its seat's removal on its row")
            .contains("/admin/users/invoke/zenit.unseat_administrator?ids=" + serviceId);
        McpHttpSession.Answer unseated = admin.call("person_reset", Map.of("code",
            codeOf(UserModel.MODEL_ID, serviceId), "what", "administrator"));
        assertThat(unseated.text()).as("step 2: THE ASSERTION -- its seat taken away")
            .startsWith("Taken out of the Administrator role");
        assertThat(AdministratorRole.ROLE.seatedAmong(List.of(serviceId))).as("step 2: no seat left").isEmpty();
        assertThat(Objects.requireNonNull(ProjectPeople.personOf(ampcove, user(serviceId))).role())
            .as("step 2: Creator of Ampcove").isEqualTo(ProjectRoles.CREATOR);
        assertThat(admin.call("read", Map.of("codes", List.of(ampcoveCode))).text())
            .as("step 2: THE ASSERTION -- the project's read says it as a service account")
            .contains(serviceName + " (service account): Creator");
        String peopleTab = adminGet("/admin/projects/" + ampcove.get(ProjectModel.ID) + "/page/"
            + HohenheimSlugs.Tab.MEMBERS).body();
        assertThat(peopleTab).as("step 2: People shows it marked, with who made it, never as a person")
            .contains(serviceName).contains("Service account").contains("Made with a command on the server")
            .doesNotContain("Not a person");

        // 3. Every read answers it exactly what it answers a person who is Creator of Ampcove: its lists, a record of
        //    its project and one of another, their history and an app's log; nothing of Elsewhere is named.
        Map<String, Map<String, Object>> reads = new LinkedHashMap<>();
        reads.put("list apps", Map.of("kind", "app"));
        reads.put("list apps found by name", Map.of("kind", "app", "search", PREFIX + "elsewhere"));
        reads.put("list databases", Map.of("kind", "database"));
        reads.put("list projects", Map.of("kind", "project"));
        reads.put("list servers", Map.of("kind", "server"));
        reads.put("list database servers", Map.of("kind", "database_server"));
        reads.put("list accounts", Map.of("kind", "user"));
        reads.put("read its app", Map.of("codes", List.of(ampcoveAppCode)));
        reads.put("read another project's app", Map.of("codes", List.of(elsewhereAppCode)));
        reads.put("history of its app", Map.of("code", ampcoveAppCode));
        reads.put("history of another project's app", Map.of("code", elsewhereAppCode));
        reads.put("log of another project's app", Map.of("code", elsewhereAppCode));
        Map<String, String> unlike = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> read : reads.entrySet()) {
            String tool = read.getKey().startsWith("list") ? "list" : read.getKey().startsWith("read") ? "read"
                : read.getKey().startsWith("history") ? "history" : "logs";
            McpHttpSession.Answer answered = service.call(tool, read.getValue());
            String asService = answered.text();
            // A read of its own project's app answers, so the comparison is no two equal refusals.
            if (read.getKey().endsWith("its app")) {
                assertThat(answered.error()).as("step 3: " + read.getKey() + " answers: " + asService).isFalse();
            }
            String asPerson = person.call(tool, read.getValue()).text();
            if (!asService.equals(asPerson)) {
                unlike.put(read.getKey(), "service: " + asService + "\nperson: " + asPerson);
            }
            assertThat(asService).as("step 3: " + read.getKey() + " names nothing of Elsewhere")
                .doesNotContain(PREFIX + "elsewhere");
        }
        assertThat(unlike).as("step 3: THE ASSERTION -- every read answers it as it answers the person").isEmpty();
        assertThat(service.call("list", Map.of("kind", "app")).text()).as("step 3: its project's app")
            .contains(PREFIX + "ampcove-app");

        // 4. The install's calls: inside Ampcove it makes a database on the server Ampcove may use and a schedule of
        //    its app (run as itself); what is the server's manager's (an address, an
        //    app without a template, a folder, a database's dump, a database server) is refused naming who may;
        //    nothing of Elsewhere is its.
        Map<String, McpHttpSession.Answer> walk = new LinkedHashMap<>();
        walk.put("database_set: a database in Ampcove", service.call("database_set", Map.of("name",
            PREFIX + "ampcove_db", "engine", "postgres", "project", ampcoveCode, "request", uuid())));
        walk.put("schedule_set: a schedule of its app", service.call("schedule_set", Map.of("app", ampcoveAppCode,
            "name", PREFIX + "ampcove-nightly", "cron", "0 4 * * *", "steps", List.of(Map.of("action", "stop")),
            "request", uuid())));
        walk.put("address_app_set: an address of its app", service.call("address_app_set", Map.of("name",
            PREFIX + "ampcove-site", "app", ampcoveAppCode, "request", uuid())));
        walk.put("app_application_set: an app built from its repository", service.call("app_application_set",
            Map.of("name", PREFIX + "ampcove-built", "project", ampcoveCode, "repository_url",
                "https://example.invalid/ampcove.git", "request", uuid())));
        walk.put("volume_set: a folder of its app", service.call("volume_set", Map.of("owner", ampcoveAppCode,
            "name", "analysis", "container_path", "/data/analysis", "request", uuid())));
        walk.put("back_up: a dump of its database", service.call("back_up", Map.of("code",
            codeOf(DatabaseModel.MODEL_ID, ampcoveDatabase), "request", uuid())));
        walk.put("database_server_set: a database server", service.call("database_server_set", Map.of("name",
            PREFIX + "ampcove-own-pg", "engine", "postgres", "request", uuid())));
        walk.put("schedule_set: on another project's app", service.call("schedule_set", Map.of("app",
            elsewhereAppCode, "cron", "0 4 * * *", "steps", List.of(Map.of("action", "stop")), "request", uuid())));
        walk.put("database_set: a database in another project", service.call("database_set", Map.of("name",
            PREFIX + "elsewhere_new", "engine", "postgres", "project", elsewhereCode, "request", uuid())));
        Map<String, String> outcomes = new LinkedHashMap<>();
        StringBuilder said = new StringBuilder();
        walk.forEach((call, answer) -> {
            outcomes.put(call, answer.error() ? "refused" : "done");
            said.append('\n').append(call).append(": ").append(answer.text());
        });
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("database_set: a database in Ampcove", "done");
        expected.put("schedule_set: a schedule of its app", "done");
        expected.put("address_app_set: an address of its app", "refused");
        expected.put("app_application_set: an app built from its repository", "refused");
        expected.put("volume_set: a folder of its app", "refused");
        expected.put("back_up: a dump of its database", "refused");
        expected.put("database_server_set: a database server", "refused");
        expected.put("schedule_set: on another project's app", "refused");
        expected.put("database_set: a database in another project", "refused");
        assertThat(outcomes).as("step 4: THE ASSERTION -- what it may do in Ampcove, and nothing more" + said)
            .isEqualTo(expected);
        List<String> unnamed = new ArrayList<>();
        for (String managers : List.of("address_app_set: an address of its app",
                "app_application_set: an app built from its repository", "volume_set: a folder of its app",
                "back_up: a dump of its database", "database_server_set: a database server")) {
            if (!walk.get(managers).text().contains("administrator")) {
                unnamed.add(managers + ": " + walk.get(managers).text());
            }
        }
        assertThat(unnamed).as("step 4: THE ASSERTION -- the manager's work is refused naming who may").isEmpty();
        Row schedule = Objects.requireNonNull(Models.get(RecordScheduleModel.class).find().noCache()
            .where(RecordScheduleModel.NAME.eq(PREFIX + "ampcove-nightly")).first(), "step 4: its schedule");
        assertThat((Object) schedule.get(RecordScheduleModel.RUN_AS)).as("step 4: its schedule runs as itself")
            .isEqualTo(serviceId);
        // Stored under its owner's prefix (run 116: "o94766cc2-door-ampcove_db"), so found by what it contains.
        Row database = Objects.requireNonNull(Models.get(DatabaseModel.class).find()
            .where(DatabaseModel.NAME.contains(PREFIX + "ampcove_db")).first(), "step 4: its database");
        assertThat(Projects.projectOf(DatabaseModel.MODEL_ID, database.get(DatabaseModel.ID)))
            .as("step 4: the database is Ampcove's").extracting(row -> (Object) row.get(ProjectModel.ID))
            .isEqualTo(ampcove.get(ProjectModel.ID));

        // 5. Taken out of Ampcove by its name, it reads what an account of no role reads and changes nothing there at
        //    once; its schedule stays, running as it, so its next run finds it may no longer do the work.
        McpHttpSession.Answer out = admin.call("project_person_set", Map.of("project", ampcoveCode,
            "service", serviceName, "remove", true, "request", uuid()));
        assertThat(out.error()).as("step 5: " + out.text()).isFalse();
        assertThat(service.call("list", Map.of("kind", "app")).text())
            .as("step 5: THE ASSERTION -- it reads what an account of no role reads")
            .isEqualTo(stranger.call("list", Map.of("kind", "app")).text()).doesNotContain(PREFIX + "ampcove-app");
        assertThat(service.call("schedule_set", Map.of("app", ampcoveAppCode, "cron", "0 5 * * *",
            "steps", List.of(Map.of("action", "stop")), "request", uuid())).error())
            .as("step 5: and changes nothing there").isTrue();
        assertThat((Object) Objects.requireNonNull(Models.get(RecordScheduleModel.class).findById(
            schedule.get(RecordScheduleModel.ID))).get(RecordScheduleModel.RUN_AS))
            .as("step 5: its schedule stays, running as it").isEqualTo(serviceId);

        // 6. Switched off, its key signs nothing in.
        Accounts.disable(Objects.requireNonNull(Models.get(UserModel.class).find().noCache()
            .where(UserModel.ID.eq(serviceId)).first()));
        assertThat(ApiKeyService.authenticate(serviceKey)).as("step 6: THE ASSERTION -- its key signs nothing in")
            .isNull();
    }

    @Test
    void anExistingAppItsDatabaseAndAddressJoinAProjectByToolAndLeaveIt() throws Exception {
        new FakeDockerDaemon().install();
        FakeHostVolumes.install();
        try {
            existingThingsJoinAProject();
        } finally {
            DatabaseService.awaitProvisioningIdle(Duration.ofSeconds(30));
            FakeDockerDaemon.restore();
            FakeHostVolumes.uninstall();
        }
    }

    /**
     * Gobelijn's AP26, DB1 and S16 (2026-12-17): made before any project, put into one by the record's own _set tools
     * through the write its Access tab makes, then taken out again.
     */
    private void existingThingsJoinAProject() throws Exception {
        Row joined = Models.get(ProjectModel.class).findById(ApiSupport.project(PREFIX + "Joined"));
        String joinedCode = codeOf(ProjectModel.MODEL_ID, joined.get(ProjectModel.ID));
        int app = ApiSupport.instance(PREFIX + "joined-app");
        int held = ApiSupport.instance(PREFIX + "held-app");
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.of(app, held)))
            .assign(InstanceModel.HOST_ID, HostModel.localHostId()).updateAll();
        int database = database(PREFIX + "joined_db");
        int site = ProxyTestSupport.setupInstanceSite(PREFIX + "joined-site", PREFIX + "joined-site", app)
            .get(SiteModel.ID);
        Row environment = Models.get(EnvironmentModel.class).createEmptyRow();
        environment.set(EnvironmentModel.PROJECT_ID, joined.get(ProjectModel.ID));
        environment.set(EnvironmentModel.NAME, PREFIX + "joined-production");
        Models.get(EnvironmentModel.class).save(environment);
        String appCode = codeOf(InstanceModel.MODEL_ID, app);
        String heldCode = codeOf(InstanceModel.MODEL_ID, held);
        String databaseCode = codeOf(DatabaseModel.MODEL_ID, database);
        String siteCode = codeOf(SiteModel.MODEL_ID, site);
        String environmentCode = codeOf(EnvironmentModel.MODEL_ID, environment.get(EnvironmentModel.ID));
        URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
        McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
        McpHttpSession admin = McpCalls.presetSession(mcp, endpoint, TenantConduits.operatorUser().get(UserModel.ID),
            "Test Admin");
        List<String> scopes = List.of("*", "cap:*", McpScopes.server(HohenheimMcpModule.SERVER_NAME));
        String serviceName = PREFIX + "Joined install";
        UUID serviceId = Accounts.createService(serviceName);
        McpHttpSession service = McpHttpSession.open(endpoint, McpCalls.bearer(ApiKeyService.issueToService(serviceId,
            serviceName, scopes, null).plaintext()));
        assertThat(admin.call("project_person_set", Map.of("project", joinedCode, "service", serviceName,
            "role", ProjectRoles.CREATOR.key(), "request", uuid())).error()).as("step 0: Creator of Joined").isFalse();
        UUID keeperId = ApiSupport.user(PREFIX + "joined-keeper@door.test", PREFIX + "Joined Keeper");
        ProjectPeople.setRole(TenantConduits.operator(), joined, user(keeperId), ProjectRoles.CREATOR, List.of());
        RecordGrants.grant(GrantSubjectType.USER, keeperId, InstanceModel.MODEL_ID, held,
            HohenheimCapabilities.MANAGE, true);
        McpHttpSession keeper = McpHttpSession.open(endpoint, McpCalls.bearer(ApiKeyService.create(keeperId,
            PREFIX + "keeper-key", scopes, null).plaintext()));

        // 1. Nothing is in a project: the service reads none of the three.
        assertThat(service.call("read", Map.of("codes", List.of(appCode))).error())
            .as("step 1: the app is no thing of Joined yet").isTrue();

        // 2. Who may not is refused in words, nothing moved: the person who manages an app and creates in Joined is no
        //    administrator, and the administrator moving that app beside its manager would share it, not move it, so
        //    he is told whom to take away first.
        McpHttpSession.Answer byKeeper = keeper.call("app_docker_container_set", Map.of("code", heldCode,
            "project", joinedCode, "request", uuid()));
        assertThat(byKeeper.text()).as("step 2: THE ASSERTION, its manager is no administrator")
            .contains("Only an administrator can change this setting");
        McpHttpSession.Answer beside = admin.call("app_docker_container_set", Map.of("code", heldCode,
            "project", joinedCode, "request", uuid()));
        assertThat(beside.text()).as("step 2: THE ASSERTION, a move beside its manager is refused naming him")
            .contains(heldCode + " is managed by " + PREFIX + "Joined Keeper")
            .contains("share_set remove=true");
        assertThat(Projects.projectOf(InstanceModel.MODEL_ID, held)).as("step 2: nothing moved").isNull();

        // 3. THE CALLS: the administrator puts the app into Joined and its production environment, its database and
        //    its address beside it; each answer says what holds now and what only at the next deploy.
        McpHttpSession.Answer movedApp = admin.call("app_docker_container_set", Map.of("code", appCode,
            "project", joinedCode, "environment", environmentCode, "request", uuid()));
        assertThat(movedApp.error()).as("step 3: the app: " + movedApp.text()).isFalse();
        assertThat(movedApp.text()).as("step 3: THE ASSERTION, the app's answer")
            .contains(appCode + " is in project " + PREFIX + "Joined, in environment " + PREFIX
                + "joined-production: its people reach it now")
            .contains("the environment's variables reach it at its next deploy. Nothing was restarted");
        McpHttpSession.Answer movedDatabase = admin.call("database_set", Map.of("code", databaseCode,
            "project", joinedCode, "request", uuid()));
        assertThat(movedDatabase.text()).as("step 3: the database")
            .contains(databaseCode + " is in project " + PREFIX + "Joined");
        McpHttpSession.Answer movedSite = admin.call("address_app_set", Map.of("code", siteCode,
            "project", joinedCode, "request", uuid()));
        assertThat(movedSite.text()).as("step 3: the address")
            .contains(siteCode + " is in project " + PREFIX + "Joined");
        String joinedId = String.valueOf((Object) joined.get(ProjectModel.ID));
        assertThat(List.of(projectIdOf(InstanceModel.MODEL_ID, app), projectIdOf(DatabaseModel.MODEL_ID, database),
                projectIdOf(SiteModel.MODEL_ID, site), String.valueOf((Object) Models.get(InstanceModel.class)
                    .findById(app).get(InstanceModel.ENVIRONMENT_ID))))
            .as("step 3: THE ASSERTION, all three are Joined's, the app in its environment")
            .containsExactly(joinedId, joinedId, joinedId,
                String.valueOf((Object) environment.get(EnvironmentModel.ID)));

        // 4. The service, Creator of Joined, reads the app and the database and may deploy the app; the address, whose
        //    only rights are manage and view, is read by Joined's Managers alone; another app it reaches not.
        for (String code : List.of(appCode, databaseCode)) {
            McpHttpSession.Answer read = service.call("read", Map.of("codes", List.of(code)));
            assertThat(read.error()).as("step 4: THE ASSERTION, it reads " + code + ": " + read.text()).isFalse();
        }
        UUID managerId = ApiSupport.user(PREFIX + "joined-manager@door.test", PREFIX + "Joined Manager");
        ProjectPeople.setRole(TenantConduits.operator(), joined, user(managerId), ProjectRoles.MANAGER, List.of());
        McpHttpSession manager = McpCalls.presetSession(mcp, endpoint, managerId, PREFIX + "Joined Manager");
        assertThat(List.of(service.call("read", Map.of("codes", List.of(siteCode))).error(),
                manager.call("read", Map.of("codes", List.of(siteCode))).error()))
            .as("step 4: THE ASSERTION, the address is a Manager's to read, not a Creator's")
            .containsExactly(true, false);
        assertThat(service.call("describe", Map.of("code", appCode)).text()).as("step 4: it may deploy the app")
            .contains("deploy");
        assertThat(service.call("read", Map.of("codes", List.of(heldCode))).error())
            .as("step 4: THE ASSERTION, nothing else").isTrue();

        // 5. Taken out: an app in an environment of its project is refused until the call takes it out of that too;
        //    then the three are in no project and the service reaches none of them.
        Map<String, Object> out = new LinkedHashMap<>(Map.of("code", appCode, "request", uuid()));
        out.put("project", null);
        assertThat(admin.call("app_docker_container_set", out).text()).as("step 5: its environment first")
            .contains(appCode + " sits in environment " + PREFIX + "joined-production of its project");
        out.put("environment", null);
        out.put("request", uuid());
        McpHttpSession.Answer outApp = admin.call("app_docker_container_set", out);
        assertThat(outApp.text()).as("step 5: THE ASSERTION, the app is in no project")
            .contains(appCode + " is in no project");
        for (Map.Entry<String, String> other : Map.of("database_set", databaseCode, "address_app_set", siteCode)
                .entrySet()) {
            Map<String, Object> call = new LinkedHashMap<>(Map.of("code", other.getValue(), "request", uuid()));
            call.put("project", null);
            assertThat(admin.call(other.getKey(), call).text()).as("step 5: " + other.getKey())
                .contains(other.getValue() + " is in no project");
        }
        assertThat(Arrays.asList(projectIdOf(InstanceModel.MODEL_ID, app),
                projectIdOf(DatabaseModel.MODEL_ID, database), projectIdOf(SiteModel.MODEL_ID, site)))
            .as("step 5: none is Joined's").containsOnlyNulls();
        for (String code : List.of(appCode, databaseCode)) {
            assertThat(service.call("read", Map.of("codes", List.of(code))).error())
                .as("step 5: THE ASSERTION, the service no longer reads " + code).isTrue();
        }
        assertThat(manager.call("read", Map.of("codes", List.of(siteCode))).error())
            .as("step 5: THE ASSERTION, nor the Manager the address").isTrue();
    }

    /** @return the id of the project owning the record, as text; null for none */
    private static @Nullable String projectIdOf(Identifier model, Object id) {
        Row project = Projects.projectOf(model, id);
        return project == null ? null : String.valueOf((Object) project.get(ProjectModel.ID));
    }

    /** @return a database of the project's, its container never run */
    private static int projectDatabase(String name, Row project) {
        int database = database(name);
        Projects.adoptRecord(project, DatabaseModel.MODEL_ID, database);
        return database;
    }

    /** @return a database of the operator's, its container never run */
    private static int database(String name) {
        Row database = Models.get(DatabaseModel.class).createEmptyRow();
        Map.<String, Object>of(DatabaseModel.NAME.getName(), name, DatabaseModel.ENGINE.getName(), "mysql",
            DatabaseModel.PLACEMENT.getName(), DatabaseModel.PLACEMENT_DEDICATED, DatabaseModel.HOST_ID.getName(),
            HostModel.localHostId(), DatabaseModel.DB_NAME.getName(), name, DatabaseModel.DB_USER.getName(), name,
            DatabaseModel.DB_PASSWORD.getName(), "a-database-password-long-enough", DatabaseModel.STATUS.getName(),
            DatabaseModel.STATUS_ACTIVE).forEach(database::set);
        Models.get(DatabaseModel.class).save(database);
        return database.get(DatabaseModel.ID);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    /** @return where the funnel puts a database the caller makes into the project (TenantDatabases.allocate's rule) */
    private static ProjectAllowances.DatabasePlace place(AccessContext caller, Row project, String kind,
                                                         Integer server, Boolean own) {
        return ProjectAllowances.databasePlace(caller, project, kind, server, own, TenantDatabases.DATABASES_CREATE);
    }

    /** @return a database server for everyone on the host, as the operator's list holds one, its container never run */
    private static Row databaseServer(String name, String kind, int host) {
        Row row = Models.get(DatabaseEngineModel.class).createEmptyRow();
        row.set(DatabaseEngineModel.NAME, name);
        row.set(DatabaseEngineModel.ENGINE, kind);
        row.set(DatabaseEngineModel.HOST_ID, host);
        row.set(DatabaseEngineModel.ROOT_USER, "root");
        row.set(DatabaseEngineModel.ROOT_PASSWORD, "a-root-password-long-enough");
        row.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
        Models.get(DatabaseEngineModel.class).save(row);
        return row;
    }

    private static int id(Row server) {
        return server.get(DatabaseEngineModel.ID);
    }

    private static Row stored(Row server) {
        return Objects.requireNonNull(Models.get(DatabaseEngineModel.class).findById(id(server)));
    }

    private static String serverCode(Row server) {
        return codeOf(DatabaseEngineModel.MODEL_ID, id(server));
    }

    private static String codeOf(Identifier model, Object id) {
        return Objects.requireNonNull(RecordCodes.codeUnjudged(model, String.valueOf(id)));
    }

    /** @return the key of the refusal of the app's own package building on {@code parent}, written as the caller */
    private static String ownPackageAs(AccessContext caller, int app, String parent) {
        Throwable refused = ExecutionIdentity.supply(ExecutionIdentity.caller(caller, CallerChannel.of(caller)),
            () -> catchThrowable(() -> {
                Row row = Objects.requireNonNull(Models.get(InstanceModel.class).findById(app));
                Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(row));
                settings.put(GamePackages.SETTING, "{\"v\": 1, \"name\": \"Vault\", \"extends\": \"" + parent + "\"}");
                row.set(InstanceModel.SETTINGS, settings);
                Models.get(InstanceModel.class).save(row);
            }));
        return refused == null ? null : keyOf(refused);
    }

    /** The package of the address's game: Minecraft's, with a quick command that asks a text. */
    private static final String QUARRY_PACKAGE = GameTemplateSeeder.MINECRAFT_PACKAGE
        .replace("\"actions\": {", "\"actions\": {\n    \"say\": {\"label\": \"Say\", \"send\": \"say {text}\","
            + " \"inputs\": {\"text\": {\"label\": \"Message\"}}},")
        .replace("\"cards\": [", "\"commands\": [\"say\"],\n  \"cards\": [");

    /** Declares one question of the template at its place. */
    private static void question(int templateId, String key, String type, int position, String role) {
        Row question = Models.get(InstanceTemplateVariableModel.class).createEmptyRow();
        question.set(InstanceTemplateVariableModel.TEMPLATE_ID, templateId);
        question.set(InstanceTemplateVariableModel.KEY, key);
        question.set(InstanceTemplateVariableModel.LABEL, key.toLowerCase(Locale.ROOT));
        question.set(InstanceTemplateVariableModel.TYPE, type);
        question.set(InstanceTemplateVariableModel.REQUIRED, false);
        question.set(InstanceTemplateVariableModel.POSITION, position);
        question.set(InstanceTemplateVariableModel.ROLE, role);
        Models.get(InstanceTemplateVariableModel.class).save(question);
    }

    /** @return the state word beside a record page's title, its markup stripped */
    private static String stateWord(String page) {
        Matcher state = Pattern.compile("(?s)data-cms-record-state>(.*?)</span>").matcher(page);
        return state.find() ? state.group(1).replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").strip() : "";
    }

    /** @return a project with the address {@code host}, given by the operator */
    private static Row addressed(String name, String host) {
        Row project = Models.get(ProjectModel.class).findById(ApiSupport.project(name));
        OperationPipeline.invoke(OperationRequest.of(ProjectAddressParts.ADD, ZenitPlacementSurface.HTTP_API)
            .caller(TenantConduits.operator())
            .subjects(List.of(project))
            .form(Map.of("hostname", host))).value();
        return project;
    }

    /**
     * A provider's sign-in at {@code host} up to its arrival.
     *
     * @return the browser's session at the address and the path of the arrival the main address sent it to
     */
    private String[] tripTo(int port, String host, FakeProteus realm, FakeProteus.Person person) throws Exception {
        return tripTo(port, host, "/login/" + REALM + "/start", null, realm, person);
    }

    /** {@link #tripTo(int, String, FakeProteus, FakeProteus.Person)} from a link of a page {@code session} was shown. */
    private String[] tripTo(int port, String host, String start, String session, FakeProteus realm,
                            FakeProteus.Person person) throws Exception {
        String departed = session == null ? ProxyTestSupport.rawRequest(port, host, start, "Accept: text/html")
            : atDoor(port, host, start, session);
        String relayed = main(pathOf(ProxyTestSupport.headerValue(departed, "Location")), null);
        String called = main(pathOf(realm.signIn(ProxyTestSupport.headerValue(relayed, "Location"), person)),
            cookieOf(relayed));
        String minted = cookieOf(departed);
        return new String[] {minted == null ? session : minted,
            pathOf(ProxyTestSupport.headerValue(called, "Location"))};
    }

    /** @return the raw answer of a GET on the main address, in the browser holding {@code session} (null: none) */
    private static String main(String path, String session) throws Exception {
        return session == null ? ProxyTestSupport.rawRequest(APP.port(), MAIN_HOST, path, "Accept: text/html")
            : ProxyTestSupport.rawRequest(APP.port(), MAIN_HOST, path, "Accept: text/html",
                "Cookie: " + sessionCookieHeader(session));
    }

    /** @return the raw answer of a GET through an address, in the browser holding {@code session} */
    private static String atDoor(int port, String host, String path, String session) throws Exception {
        return ProxyTestSupport.rawRequest(port, host, path, "Accept: text/html",
            "Cookie: " + sessionCookieHeader(session));
    }

    /** @return the session a raw answer sets, null when it sets none */
    private static String cookieOf(String response) {
        for (String line : response.split("\r?\n")) {
            if (line.isEmpty()) {
                break;
            }
            String prefix = "set-cookie: " + SessionCookies.name() + "=";
            if (line.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT))) {
                String value = line.substring(prefix.length()).split(";", 2)[0];
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    /** @return the path and query of an absolute URL */
    private static String pathOf(String url) {
        URI uri = URI.create(url);
        return uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }

    /** @return an exact name on a site, unsaved */
    private static Row domainOn(Model domains, int siteId, String hostname) {
        Row row = domains.createEmptyRow();
        row.set(SiteDomainModel.SITE_ID, siteId);
        row.set(SiteDomainModel.HOSTNAME, hostname);
        row.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        return row;
    }

    /** @return the key of a refusal's first violation */
    private static String keyOf(Throwable refused) {
        assertThat(refused).as("refused").isInstanceOf(Violations.class);
        Microcopy said = ((Violations) refused).all().getFirst().message();
        // zenit-auth words every sharing refusal as "refused", its reason the copy's target.
        return "refused".equals(said.key()) ? String.valueOf(said.filters().get("target")) : said.key();
    }

    /** @return the names of the templates the reader's catalog lists */
    private static List<String> templateNames(AccessContext reader) {
        List<String> names = new ArrayList<>();
        Criteria scope = TenantScopes.INSTANCE_TEMPLATES.criteria(reader);
        for (Row row : (scope == null ? Models.get(InstanceTemplateModel.class).find()
                : Models.get(InstanceTemplateModel.class).find().where(scope)).all()) {
            names.add(String.valueOf((Object) row.get(InstanceTemplateModel.NAME)));
        }
        return names;
    }

    /** @return a new approved Docker template */
    private static Row template(String name) {
        Row row = Models.get(InstanceTemplateModel.class).createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        row.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(
            Map.of("image", "alpine", "tag", "latest", "command", "sleep 300")));
        row.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
        row.set(InstanceTemplateModel.APPROVED_BY_USER_ID, TenantConduits.operatorUser().get(UserModel.ID));
        Models.get(InstanceTemplateModel.class).save(row);
        return row;
    }

    /** @return what the people set answers the caller */
    private static Microcopy setPersonSaid(AccessContext caller, Map<String, Object> form) {
        return (Microcopy) OperationPipeline.invoke(OperationRequest.of(ProjectMembershipParts.SET,
            ZenitPlacementSurface.HTTP_API).caller(caller).form(form)).value();
    }

    /** Runs the people set as the caller, through the operation every surface and tool runs. */
    private static void setPerson(AccessContext caller, Map<String, Object> form) {
        OperationPipeline.invoke(OperationRequest.of(ProjectMembershipParts.SET, ZenitPlacementSurface.HTTP_API)
            .caller(caller)
            .form(form)).value();
    }

    /** @return how many statements named each table first, the shape of a list's reads */
    private static Map<String, Integer> tablesOf(DatasourceProbe.Statements statements) {
        Map<String, Integer> tables = new TreeMap<>();
        Pattern from = Pattern.compile("(?i)\\b(?:FROM|INTO|UPDATE)\\s+\"?([A-Za-z0-9_]+)");
        for (String sql : statements.executed()) {
            Matcher table = from.matcher(sql);
            tables.merge(table.find() ? table.group(1) : sql.split("\\s+")[0], 1, Integer::sum);
        }
        return tables;
    }

    private static SubjectTag user(UUID id) {
        return new SubjectTag(GrantSubjectType.USER, id);
    }

    /** @return the account on the main address */
    private static AccessContext mainOf(UUID accountId) {
        return AccessContext.of(TenantConduits.stubFor(new UserPrincipal(accountId, PREFIX + accountId)));
    }

    /** @return the account as it signs in at the project's address */
    private static AccessContext doorOf(UUID accountId, Row project, Door through) {
        Conduit conduit = TenantConduits.stubFor(GroupDoors.principal(new UserPrincipal(accountId,
            PREFIX + accountId), project.get(ProjectModel.GROUP_ID)));
        conduit.setAttribute(ConduitAttributes.DOOR, through);
        return AccessContext.of(conduit);
    }

    /** @return the role the account holds in the project, as its People list reads it; none while only invited */
    private static ProjectRoles.Role roleIn(Row project, UUID accountId) {
        for (ProjectPeople.Person person : ProjectPeople.peopleOf(List.of(project)).getFirst()) {
            if (person.subject().equals(user(accountId)) && !person.invited()) {
                return person.role();
            }
        }
        return null;
    }

    /** @return the response head of a socket's upgrade of {@code path} through the project's address, on the panel */
    private static String upgradeThroughDoor(String path, Map<String, String> headers) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", APP.port())) {
            socket.setSoTimeout(10_000);
            return RawWebSocketUpgrade.exchange(socket, RawWebSocketUpgrade.request("GET", path, DOOR, headers));
        }
    }

    /** @return the slugs the panel's sidebar lists for the reader, in order */
    private static List<String> railOf(Panel panel, AccessContext reader) {
        List<String> slugs = new ArrayList<>();
        for (PanelNav.Section section : PanelNav.sections(panel, reader)) {
            for (PanelEntry entry : section.entries()) {
                slugs.add(entry.slug());
            }
        }
        return slugs;
    }

    /** @return the reads of addresses (site domains) by a second run of the read */
    private static int addressReads(DatasourceProbe probe, Runnable read) {
        probe.warmedRoundTrips(read);
        return probe.queriesAgainst(SiteDomainModel.MODEL_ID);
    }

    /** @return the raw answer of a browser's GET through the project's address, signed in with the session */
    private static String door(int port, String path, String session) throws Exception {
        return ProxyTestSupport.rawRequest(port, DOOR, path, "Cookie: " + sessionCookieHeader(session),
            "Accept: text/html");
    }

    /**
     * @return the newest activity headings of the project's acts holding the fact, oldest first, each asserted marked
     *         as its fact kind marks it (one icon per act)
     */
    private static List<String> actLines(Row project, HohenheimActivityAction kind, int count) {
        List<HistoryEntry> acts = RecordHistory.withFact(Models.get(ProjectModel.class), project.get(ProjectModel.ID),
            kind);
        assertThat(acts).as("the project's acts of " + kind).hasSizeGreaterThanOrEqualTo(count);
        List<String> lines = new ArrayList<>();
        for (HistoryEntry act : acts.subList(acts.size() - count, acts.size())) {
            assertThat(HistoryText.mark(act).icon().name()).as("marked as its act: " + kind)
                .isEqualTo(kind.icon().name());
            lines.add(HistoryText.heading(act, RecordHistory.reader()).text());
        }
        return lines;
    }

    /** @return a static site the project owns */
    private static int site(Row project, String name) {
        Row site = ProxyTestSupport.setupSite("hohenheim:static", name, name, new LinkedHashMap<>());
        int id = site.get(SiteModel.ID);
        Projects.adoptRecord(project, SiteModel.MODEL_ID, id);
        return id;
    }

    /** @return the same-origin paths a page's markup loads: its scripts, stylesheets and icons */
    private static List<String> sameOriginLoads(String page) {
        List<String> loads = new ArrayList<>();
        Matcher found = Pattern.compile("<(?:script|link)\\b[^>]*\\b(?:src|href)=\"(/[^/\"][^\"]*)\"").matcher(page);
        while (found.find()) {
            loads.add(found.group(1).replace("&amp;", "&"));
        }
        assertThat(loads).as("the page loads something").isNotEmpty();
        return loads;
    }

    /**
     * Screenshots of one page at a project's address, at 1440x900 and 390 wide, into {@code build/screens/}: only
     * when the run declares {@code hohenheim.screens}, so a design pass can look at the pages the journey draws.
     *
     * @param port the proxy's port, null for the main address itself
     */
    private void screens(@Nullable Integer port, String host, String path, String session, String name)
            throws Exception {
        if (System.getProperty("hohenheim.screens") == null) {
            return;
        }
        inBrowser(port, host, session, (shown, width) -> {
            shown.navigate(url(port, host, path));
            settled(shown);
            shot(shown, name);
        });
    }

    /**
     * Walks steps signed in with the session at a desk's 1440x900 and a phone's 390 wide, each width in a browser
     * context of its own laid out from the start at that width, as a phone would load it.
     *
     * AIDEV-NOTE: the browser reaches the address through the hermetic proxy as its HTTP proxy, so the request carries
     * the address as its Host, as a real one would; the session is the address's own cookie. This class is served
     * without the suite's browser, so it launches one of its own, once: each width of a walk is a context of it, with
     * its proxy and cookie (a launch per walk cost the class about half a second each, eleven times). A form keeps its
     * reader's unsent typing in the browser it was typed in (zenit-forms' FormDrafts), so two widths sharing a context
     * would open the second form as the first left it. A failed step leaves its context open for the failure capture
     * ({@link FailureCaptureExtension#closeAfterTest}), which shot nothing while the walk's own close came first (run
     * 556: "no open page"); a width that passed closes it before the next one.
     *
     * @param port the proxy's port, null for the main address itself
     */
    private void inBrowser(@Nullable Integer port, String host, String session, PageSteps steps) throws Exception {
        inBrowser(port, host, session, DESK_AND_PHONE, steps);
    }

    /**
     * {@link #inBrowser(Integer, String, String, PageSteps)} at the given widths: a width is walked only by the steps
     * whose outcome its layout decides.
     */
    private void inBrowser(@Nullable Integer port, String host, String session, int[] widths, PageSteps steps)
        throws Exception {
        if (browser == null) {
            playwright = Playwright.create();
            browser = PlaywrightEngine.declared().launch(playwright);
        }
        Browser.NewContextOptions options = new Browser.NewContextOptions();
        if (port != null) options.setProxy(new Proxy("http://127.0.0.1:" + port));
        for (int width : widths) {
            BrowserContext context = closeAfterTest(Objects.requireNonNull(browser).newContext(
                options.setViewportSize(width, width == 390 ? 844 : 900)));
            context.addCookies(List.of(new Cookie(SessionCookies.name(), session).setDomain(port == null
                ? URI.create(baseUrl()).getHost() : host).setPath("/")));
            steps.walk(context.newPage(), width);
            context.close();
        }
    }

    /** @return the page's URL at the address, or on the main address itself without a proxy port */
    private String url(@Nullable Integer port, String host, String path) {
        return port == null ? baseUrl() + path : "http://" + host + path;
    }

    /** Waits for the loaded page's fonts and for Hawkeye to settle, so what is asserted or shot is what it draws. */
    private void settled(Page shown) {
        shown.waitForLoadState(LoadState.LOAD);
        shown.waitForFunction("() => document.fonts.status === 'loaded'");
        waitForReactiveIdle(shown, "the page settles");
    }

    /**
     * The first list's layout as its stack measures it, for a run's log: its area and register, the table laid out
     * whole with every share whole ("whole", each head's width), then squeezed to nothing ("least", each column's least
     * width and the words of the cell that holds it there), its register put back after, in one task.
     */
    private static final String PEOPLE_LIST_LAYOUT = "() => { const s = document.querySelector('.cms-table-scroll');"
        + " const v = s.querySelector('.viewport'); const t = s.querySelector('.cms-resource-list-table');"
        + " const stack = s.getAttribute('data-pl-fit-stack'); const share = s.getAttribute('data-pl-fit-share');"
        + " const said = 'area=' + v.clientWidth + ' stack=' + stack + ' compact='"
        + " + s.getAttribute('data-pl-fit-compact') + ' share=' + share;"
        + " s.removeAttribute('data-pl-fit-stack'); s.setAttribute('data-pl-fit-share', '1');"
        + " s.style.setProperty('--pl-fit-share', '1');"
        + " const heads = () => [...t.querySelectorAll('pl-table-header pl-table-head')]"
        + ".map(h => (h.dataset.column || 'lane') + '=' + Math.round(h.getBoundingClientRect().width)).join(' ');"
        + " const whole = 'whole=' + v.scrollWidth + ' ' + heads();"
        + " t.style.inlineSize = '0px'; t.style.minInlineSize = '0px';"
        + " const widest = {}; for (const row of t.querySelectorAll('pl-table-body pl-table-row')) {"
        + " [...row.children].forEach((c, i) => { const w = c.getBoundingClientRect().width;"
        + " const key = c.dataset.column || ('#' + i); if (!widest[key] || widest[key].w < c.scrollWidth) {"
        + " widest[key] = { w: c.scrollWidth, words: c.textContent.trim().replace(/\\s+/g, ' ').slice(0, 60) }; } }); }"
        + " const least = 'least=' + t.getBoundingClientRect().width + ' ' + heads() + ' cells '"
        + " + Object.entries(widest).map(([k, c]) => k + '=' + c.w + ' \"' + c.words + '\"').join(' ');"
        + " t.style.inlineSize = ''; t.style.minInlineSize = '';"
        + " if (stack != null) { s.setAttribute('data-pl-fit-stack', stack); }"
        + " if (share != null) { s.setAttribute('data-pl-fit-share', share); s.style.setProperty('--pl-fit-share', share); }"
        + " else { s.removeAttribute('data-pl-fit-share'); s.style.removeProperty('--pl-fit-share'); }"
        + " return said + ' | ' + whole + ' | ' + least; }";

    /** A full-page screenshot as the page stands, at its width, into {@code build/screens/} under hohenheim.screens. */
    private static void shot(Page shown, String name) throws Exception {
        if (System.getProperty("hohenheim.screens") == null) {
            return;
        }
        Path dir = Path.of("build", "screens");
        Files.createDirectories(dir);
        shown.screenshot(new Page.ScreenshotOptions()
            .setPath(dir.resolve(name + "-" + shown.viewportSize().width + ".png")).setFullPage(true));
    }

    /** Steps walked on one page of a browser of its own, at its width. */
    @FunctionalInterface
    private interface PageSteps {
        void walk(Page shown, int width) throws Exception;
    }
}
