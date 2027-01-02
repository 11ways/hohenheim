package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.HohenheimHostWiring;
import be.elevenways.hohenheim.server.HohenheimRecordSources;
import be.elevenways.hohenheim.server.cms.*;
import be.elevenways.hohenheim.server.devtunnel.DevNamespaceOperations;
import be.elevenways.hohenheim.server.devtunnel.DevNamespaces;
import be.elevenways.hohenheim.server.dns.DynamicDnsClient;
import be.elevenways.hohenheim.server.instance.SystemVariables;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.hohenheim.server.notification.InboxRecordReaders;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpListTool;
import be.elevenways.zenit.ai.server.mcp.host.McpRecordTools;
import be.elevenways.zenit.ai.server.mcp.host.McpResponse;
import be.elevenways.zenit.ai.server.mcp.host.McpText;
import be.elevenways.zenit.ai.server.mcp.host.McpToolCollection;
import be.elevenways.zenit.ai.server.mcp.host.McpToolContext;
import be.elevenways.zenit.ai.server.mcp.host.McpToolSet;
import be.elevenways.zenit.ai.server.mcp.host.UploadTools;
import be.elevenways.zenit.auth.model.ShareLinkModel;
import be.elevenways.zenit.auth.server.mcp.AccountTools;
import be.elevenways.zenit.auth.server.mcp.AuthMcp;
import be.elevenways.zenit.auth.server.mcp.AuthTools;
import be.elevenways.zenit.common.ZenitModule;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.zenit.common.orm.code.RecordCodeKinds;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.orm.SystemTaskHistoryModel;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.common.task.record.RecordScheduleRunModel;
import be.elevenways.zenit.delivery.server.DeliveryModel;
import be.elevenways.zenit.delivery.server.ways.MailWayModel;
import be.elevenways.zenit.notifications.server.NotificationInboxModel;
import be.elevenways.zenit.server.operation.OperationRunOperations;
import be.elevenways.zenit.server.operation.OperationRuns;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Hohenheim's one assistant connection, {@code /zn/mcp/hohenheim}: its record sources listed by the one {@code list}
 * tool, its operations placed under the names their verbs and nouns derive (a background one answering its run's
 * code, followed with {@code run_read}), and zenit-auth's account tools, admitted by a key with the scope
 * {@code mcp:hohenheim}, which the API keys page offers as the "Hohenheim assistant" preset.
 *
 * AIDEV-NOTE: nothing here names a tool, a permission or a scope: the names derive from each operation's verb and noun
 * (McpToolSet), every call is the operation's own gate and authorizer, and the preset is zenit-ai's. An operation or
 * source missing from these lists is a gap HohenheimMcpTest pins; one an assistant must never get declares why on
 * itself (notForAssistants), not here. zenit-auth's tools are this server's own collection, not an included server:
 * its lists join {@code list}, and no {@code /zn/mcp/auth} route is registered beside this one.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class HohenheimMcpModule implements ZenitModule {

    /** The server's name: its route is {@code /zn/mcp/hohenheim}, and a key admits it with {@code mcp:hohenheim}. */
    public static final String SERVER_NAME = "hohenheim";

    /** The tools {@link #install()} built, for the coverage check. */
    private static volatile @Nullable McpToolSet tools;

    /** The hand-declared tools {@link #install()} built, for the coverage check. */
    private static volatile @Nullable HohenheimTools declared;

    /** The own-account tools {@link #install()} mounted, for the coverage check. */
    private static volatile @Nullable AccountTools accountTools;
    private static volatile @Nullable McpToolCollection spamLists;

    /**
     * The models whose sources the server lists, in the order its tools are offered. Deploys and builds are not among
     * them: app_deploy_list lists an app's history, both merged, newest first (KeptFromAssistants.DEPLOY_HISTORY).
     * Variables carry no code: they are listed by their app ({@code list kind=variable of=AP12}), read by whoever may
     * view it, as their declared visibility says (HohenheimGrantPolicy). Deliveries and inbox items are zenit-delivery's
     * and zenit-notifications' own sources: the delivery log's readers, and each reader's own inbox.
     */
    private static final List<Identifier> LISTED = List.of(SiteModel.MODEL_ID, SiteDomainModel.MODEL_ID,
        ProtectedPathModel.MODEL_ID, SiteRedirectModel.MODEL_ID, AccessListModel.MODEL_ID, AccessRuleModel.MODEL_ID,
        CertificateModel.MODEL_ID, InstanceModel.MODEL_ID, InstanceTemplateModel.MODEL_ID,
        InstanceDeviceModel.MODEL_ID, InstanceVolumeModel.MODEL_ID, InstanceDatabaseModel.MODEL_ID,
        InstanceVariableModel.MODEL_ID, InstanceBackupModel.MODEL_ID, InstanceSnapshotModel.MODEL_ID,
        PreviewDeploymentModel.MODEL_ID, ProjectModel.MODEL_ID, DatabaseModel.MODEL_ID, DatabaseEngineModel.MODEL_ID,
        DatabaseDumpModel.MODEL_ID, SiteFileBackupModel.MODEL_ID, GitProviderModel.MODEL_ID, HostModel.MODEL_ID, RuntimeImageModel.MODEL_ID,
        BackupTargetModel.MODEL_ID, SystemUserModel.MODEL_ID, StackModel.MODEL_ID, DnsZoneModel.MODEL_ID,
        DnsPeerModel.MODEL_ID, StackServiceModel.MODEL_ID, EnvironmentModel.MODEL_ID, GameDomainModel.MODEL_ID,
        GameProxyBackendModel.MODEL_ID, InstanceFileModel.MODEL_ID, InstanceTemplateFileModel.MODEL_ID,
        StackFileModel.MODEL_ID,
        RecordScheduleModel.MODEL_ID, RecordScheduleRunModel.MODEL_ID, SiteAuthProviderModel.MODEL_ID,
        SystemTaskHistoryModel.MODEL_ID, DeliveryModel.MODEL_ID, NotificationInboxModel.MODEL_ID,
        ShareLinkModel.MODEL_ID, WatchedThingModel.MODEL_ID, SiteOutageModel.MODEL_ID, NetworkModel.MODEL_ID,
        NetworkMemberModel.MODEL_ID, SharedFolderModel.MODEL_ID, SharedFolderUseModel.MODEL_ID,
        NfsOpeningModel.MODEL_ID,
        SandboxModel.MODEL_ID, LocalNetworkModel.MODEL_ID, NetworkNameModel.MODEL_ID,
        DynamicDnsNameModel.MODEL_ID, DiskPoolModel.MODEL_ID, NotificationChannelModel.MODEL_ID,
        MailWayModel.MODEL_ID, SshSignInModel.MODEL_ID, SshProgramModel.MODEL_ID);

    @Override
    public @NonNull Set<String> initializesAfter() {
        // The sources exist once these ran: the common registrations, then the server-side overrides and admin ones.
        return Set.of(HohenheimRecordSources.class.getName(), HohenheimHostWiring.class.getName());
    }

    @Override
    public void init() {
        // The spam service's codes are read from it before the tools that name them are built.
        SpamRecordCodes.declare();
        install();
        fillCodes();
    }

    /**
     * Gives every record of a Hohenheim model written before its model declared its code kind its code; idempotent.
     *
     * AIDEV-NOTE: the kinds are read from RecordCodeKinds, the one vocabulary of them, so a model that declares a code
     * is filled without being named here.
     */
    public static void fillCodes() {
        for (Identifier model : RecordCodeKinds.models()) {
            if (!HohenheimIds.PRODUCT.namespace().equals(model.getNamespace())) continue;
            Model bound = Models.get(model);
            if (bound != null && RecordCodeKinds.of(model) instanceof RecordCodeBehaviour.Allocated kind) {
                kind.fillMissing(bound);
            }
        }
    }

    /** @return Hohenheim's own derived tools, null before {@link #install()}: what its coverage is judged against */
    public static @Nullable McpToolSet tools() {
        return tools;
    }

    /** @return Hohenheim's hand-declared tools, null before {@link #install()} */
    public static @Nullable HohenheimTools declared() {
        return declared;
    }

    /** @return zenit-auth's own-account tools {@link #install()} mounted, null before it */
    public static @Nullable AccountTools accountTools() {
        return accountTools;
    }

    /** @return the spam service's list tools {@link #install()} gave the list tool, null before it */
    public static @Nullable McpToolCollection spamLists() {
        return spamLists;
    }

    /** The caller's live dev names, one line each (name, public origin, since when, from where), under the cap. */
    private static @NonNull McpResponse devNames(@NonNull McpToolContext context,
                                                 DevNamespaces.@Nullable LiveNames live) {
        McpText text = context.text();
        DevNamespaces.LiveNames names = Objects.requireNonNull(live, "a read answers the names");
        McpResponse response = McpResponse.create().line(text.words(HohenheimMicrocopy.DEV_SESSIONS
            .of("dev_live_count").withArg("live", names.names().size()).withArg("cap", names.cap())
            .withArg("wildcard", names.namespace() == null ? "" : names.namespace().wildcard())));
        for (DevNamespaces.LiveName name : names.names()) {
            response.line(text.words(HohenheimMicrocopy.DEV_SESSIONS.of("dev_live_name").withArg("name", name.name())
                .withArg("url", name.origin()).withArg("since", name.since()).withArg("from", name.from())));
        }
        return response;
    }

    /** Registers the server once per process; a second call changes nothing. */
    public static synchronized void install() {
        if (McpHostServers.get(SERVER_NAME) != null) return;
        List<RecordSource<?>> sources = new ArrayList<>();
        Map<Identifier, RecordSource<?>> ownLists = ownLists();
        for (Identifier model : LISTED) {
            // A source a role leaves out (backup targets without the instance role) is no tool there. A kind listed
            // by what a reader may use (the database servers) is listed by its reference policy.
            RecordSource<?> source = declaredForAssistants(model);
            if (source == null) source = RecordSourceRegistry.INSTANCE.referencePolicyFor(model);
            if (source == null) source = ownLists.get(model);
            if (source == null) continue;
            sources.add(source);
            // An inbox item about a record of this kind is shown to, and marked read by, whoever may read the record.
            InboxRecordReaders.declare(model, source);
        }
        // The caller's own runs (list kind=run), the runs its tools started; read one with run_read.
        sources.add(OperationRuns.started());
        // AIDEV-NOTE: an operation a hand-declared tool routes (HohenheimTools) is placed there and never here, so
        // each is reached by exactly one tool and argument value (HohenheimMcpTest pins it).
        // A create from a template is hand-declared (HohenheimTools): its server and project go by the argument names
        // every creating tool uses.
        // A guest's name server set to its server's address on its local network (board FO162): its network by code.
        List<Operation<?, ?, ?>> placed = new ArrayList<>(List.of(SiteOperations.CLONE,
            LocalNetworkParts.SET_NAME_SERVER));
        // Every tool of the server names its record by code, as the hand-declared ones do (SPEC-RULES "Parameters").
        McpToolSet.Builder set = McpToolSet.builder().namesRecordsByCode()
            .lists(sources.toArray(new RecordSource<?>[0]))
            .places(placed.toArray(new Operation<?, ?, ?>[0]))
            // The caller's own dev namespace (docs/dev-tunnel.md): the same operations the REST API runs.
            .answersInWords(DevNamespaceOperations.ENSURE)
            .answersWith(DevNamespaceOperations.NAMES, HohenheimMcpModule::devNames)
            .answersInWords(DevNamespaceOperations.RELEASE)
            .answersInWords(DevNamespaceOperations.CHANGE_HANDLE);
        tools = set.build();
        HohenheimTools hand = HohenheimTools.build();
        declared = hand;
        AuthTools people = AuthTools.build();
        AccountTools account = AccountTools.build();
        accountTools = account;
        HohenheimSpamListTools spam = new HohenheimSpamListTools();
        spamLists = spam;
        // zenit-auth's permissions are a kind of the one list (list kind=permission), as the spam service's are.
        McpHostServers.register(McpHostServer.builder(SERVER_NAME)
            .collections(McpRecordTools.byCode(), McpListTool.over(tools, AuthMcp.tools(), people,
                    spam), hand, account, new UploadTools())
            .describes()
            .codeExamples(code(SiteModel.MODEL_ID, 14), code(InstanceModel.MODEL_ID, 33),
                code(DnsZoneModel.MODEL_ID, 7))
            // The opening words of the spec (scratch render.py HEAD); zenit-ai says what version and request do.
            .instructions(codes(),
                "A SERVER is a machine apps run on; a HOHENHEIM is one installation of this program. An ADDRESS is"
                    + " what visitors reach (a site), at one or more HOSTNAMES; a DOMAIN is a DNS zone.",
                "A _set tool that takes code creates a record when code is left out and changes only what you send"
                    + " when it is given. For app variables use list kind=variable of=AP33 and variable_set owner=AP33"
                    + " with set or secret (arrays of {key,value}), generate or unset (arrays of keys).",
                "read names each setting a _set tool takes by that tool's argument, its label in brackets, so a"
                    + " value read can be sent back as it is.",
                "Creating an app does not deploy it: call deploy code=AP33; roll_back returns to a kept release."
                    + " Follow a run with "
                    + OperationRunOperations.READ.assistantName() + "; describe with a code says what you can do to"
                    + " that record now, each as the exact tool call.",
                "To create a signed path or replace its secret, use a local account that manages the address on"
                    + " the installation holding it. Rotate with protected_path_set signed_link_secret=replace;"
                    + " never share the secret. For an existing signed path, a manager can also sign through the"
                    + " master with address_link_make protected_path=<code> path=/beta/file.",
                "Deleted apps and addresses go to trash. Administrators can use app_restore (stopped, deploy again)"
                    + " and address_restore. On a trashed record delete permanent=true is irreversible; app backups stay.",
                "Administrators link Hohenheims in Servers on both sides. Only a master administrator can act"
                    + " through a link, within the key's scopes. Use one installation's codes per ordinary call;"
                    + " the linked server must support that tool.")
            .build());
    }

    /** @return the code the model's kind spells for a number, as the instructions give an example of */
    private static @NonNull String code(@NonNull Identifier model, long number) {
        return ((RecordCodeBehaviour.Allocated) Objects.requireNonNull(RecordCodeKinds.of(model))).spell(number);
    }

    /**
     * The list of each kind whose model declares no source of its own (a panel's derived one reads it, which no
     * programmatic caller reads), registered under its own id so no panel or picker changes: the operator's, or for an
     * app's variables everyone's who may view the app.
     *
     * AIDEV-NOTE: a model that declares its own source later is listed by that one (install prefers it); this one then
     * goes.
     *
     * @return per model, its registered list
     */
    private static @NonNull Map<Identifier, RecordSource<?>> ownLists() {
        Map<Identifier, RecordSource.Builder<?>> made = new LinkedHashMap<>();
        // A backup's and a dump's size is told by its read (a backup's duration needs a stamp of its start and end).
        made.put(InstanceBackupModel.MODEL_ID, RecordSource.of(InstanceBackupModel.REF).project(
            InstanceBackupModel.STATUS, InstanceBackupModel.CREATED_AT, InstanceBackupModel.INSTANCE_ID,
            InstanceBackupModel.SIZE_BYTES));
        // A release's copy names the release it was made before; it goes after ReleaseCopies.keptFor or past
        // ReleaseCopies.keptNewest.
        made.put(InstanceSnapshotModel.MODEL_ID, RecordSource.of(InstanceSnapshotModel.REF).project(
            InstanceSnapshotModel.NOTE, InstanceSnapshotModel.STATUS, InstanceSnapshotModel.CREATED_AT,
            InstanceSnapshotModel.INSTANCE_ID, InstanceSnapshotModel.BEFORE_RELEASE,
            InstanceSnapshotModel.RELEASE_OPERATION_ID));
        made.put(DatabaseDumpModel.MODEL_ID, RecordSource.of(DatabaseDumpModel.REF).project(DatabaseDumpModel.STATUS,
            DatabaseDumpModel.CREATED_AT, DatabaseDumpModel.DATABASE_ID, DatabaseDumpModel.SIZE_BYTES));
        made.put(SiteFileBackupModel.MODEL_ID, RecordSource.of(SiteFileBackupModel.REF).project(
            SiteFileBackupModel.STATUS, SiteFileBackupModel.CREATED_AT, SiteFileBackupModel.SITE_ID,
            SiteFileBackupModel.SIZE_BYTES, SiteFileBackupModel.SENT_BYTES));
        made.put(StackModel.MODEL_ID, RecordSource.of(StackModel.REF).search(StackModel.NAME));
        made.put(StackServiceModel.MODEL_ID, RecordSource.of(StackServiceModel.REF).project(StackServiceModel.NAME,
            StackServiceModel.IMAGE, StackServiceModel.ENABLED, StackServiceModel.STACK_ID)
            .search(StackServiceModel.NAME));
        made.put(EnvironmentModel.MODEL_ID, RecordSource.of(EnvironmentModel.REF).project(EnvironmentModel.NAME,
            EnvironmentModel.DESCRIPTION, EnvironmentModel.PROJECT_ID).search(EnvironmentModel.NAME));
        made.put(DnsZoneModel.MODEL_ID, RecordSource.of(DnsZoneModel.REF).search(DnsZoneModel.ORIGIN));
        made.put(DnsPeerModel.MODEL_ID, RecordSource.of(DnsPeerModel.REF).search(DnsPeerModel.NAME));
        made.put(GameDomainModel.MODEL_ID, RecordSource.of(GameDomainModel.REF).project(GameDomainModel.SITE_DOMAIN_ID,
            GameDomainModel.BACKEND_INSTANCE_ID, GameDomainModel.PROXY_INSTANCE_ID, GameDomainModel.FALLBACKS,
            GameDomainModel.ENABLED));
        made.put(GameProxyBackendModel.MODEL_ID, RecordSource.of(GameProxyBackendModel.REF).project(
            GameProxyBackendModel.NAME, GameProxyBackendModel.BACKEND_INSTANCE_ID, GameProxyBackendModel.PORT,
            GameProxyBackendModel.TRIED, GameProxyBackendModel.POSITION, GameProxyBackendModel.PROXY_INSTANCE_ID)
            .search(GameProxyBackendModel.NAME));
        // The networks of one's own, and each one's apps, listed by their network (list kind=network_app of=NW1).
        made.put(NetworkModel.MODEL_ID, RecordSource.of(NetworkModel.REF).project(NetworkModel.NAME,
            NetworkModel.SUBNET, NetworkModel.WAY_OUT, NetworkModel.GATEWAY_INSTANCE_ID, NetworkModel.SERVER_ID)
            .search(NetworkModel.NAME));
        made.put(NetworkMemberModel.MODEL_ID, RecordSource.of(NetworkMemberModel.REF).project(
            NetworkMemberModel.LABEL, NetworkMemberModel.INSTANCE_ID, NetworkMemberModel.ADDRESS,
            NetworkMemberModel.TAKES_WAY_OUT, NetworkMemberModel.NETWORK_ID).search(NetworkMemberModel.LABEL));
        // A server's local network (one per server with a lan_parent), and the names added to it (list kind=
        // local_network_name of=LN1).
        made.put(LocalNetworkModel.MODEL_ID, RecordSource.of(LocalNetworkModel.REF).project(
            LocalNetworkModel.SERVER_ID, LocalNetworkModel.NAMES_ON, LocalNetworkModel.RESOLVERS,
            LocalNetworkModel.RANGE, LocalNetworkModel.ADDRESS, LocalNetworkModel.GATEWAY));
        made.put(NetworkNameModel.MODEL_ID, RecordSource.of(NetworkNameModel.REF).project(NetworkNameModel.NAME,
            NetworkNameModel.ADDRESS, NetworkNameModel.LOCAL_NETWORK_ID, NetworkNameModel.NETWORK_ID)
            .search(NetworkNameModel.NAME));
        made.put(SharedFolderUseModel.MODEL_ID, RecordSource.of(SharedFolderUseModel.REF).project(
            SharedFolderUseModel.FOLDER_ID, SharedFolderUseModel.INSTANCE_ID, SharedFolderUseModel.CONTAINER_PATH,
            SharedFolderUseModel.WRITES, SharedFolderUseModel.TAKEN_AWAY_AT)
            .search(SharedFolderUseModel.CONTAINER_PATH));
        made.put(NfsOpeningModel.MODEL_ID, RecordSource.of(NfsOpeningModel.REF).project(NfsOpeningModel.FOLDER_ID,
            NfsOpeningModel.OPEN_TO, NfsOpeningModel.WRITES).search(NfsOpeningModel.OPEN_TO));
        // A config file's content is encrypted and never projected: a list shows its path and mode, by its owner.
        made.put(InstanceFileModel.MODEL_ID, RecordSource.of(InstanceFileModel.REF).project(
            InstanceFileModel.CONTAINER_PATH, InstanceFileModel.MODE, InstanceFileModel.INSTANCE_ID)
            .search(InstanceFileModel.CONTAINER_PATH));
        made.put(InstanceTemplateFileModel.MODEL_ID, RecordSource.of(InstanceTemplateFileModel.REF).project(
            InstanceTemplateFileModel.CONTAINER_PATH, InstanceTemplateFileModel.MODE,
            InstanceTemplateFileModel.TEMPLATE_ID).search(InstanceTemplateFileModel.CONTAINER_PATH));
        made.put(StackFileModel.MODEL_ID, RecordSource.of(StackFileModel.REF).project(StackFileModel.CONTAINER_PATH,
            StackFileModel.MODE, StackFileModel.STACK_SERVICE_ID).search(StackFileModel.CONTAINER_PATH));
        // A sign-in provider's config holds its secrets and is never projected: a list shows its name and kind.
        made.put(SiteAuthProviderModel.MODEL_ID, RecordSource.of(SiteAuthProviderModel.REF).project(
            SiteAuthProviderModel.NAME, SiteAuthProviderModel.PROVIDER_TYPE, SiteAuthProviderModel.REQUIRED_PERMISSION)
            .search(SiteAuthProviderModel.NAME));
        // Who signed in over SSH, and what was started in each (list kind=ssh_program of=SI12), as its page shows them.
        made.put(SshSignInModel.MODEL_ID, RecordSource.of(SshSignInModel.REF).baseCriteria(SshSignInParts::shownSignIns)
            .project(SshSignInModel.SIGNED_IN_AT, SshSignInModel.ACCOUNT, SshSignInModel.ADDRESS, SshSignInModel.KEY_NAME,
                SshSignInModel.WAY, SshSignInModel.NEWS, SshSignInModel.TIMES, SshSignInModel.ENDED_AT, SshSignInModel.RECORDED,
                SshSignInModel.STARTED, SshSignInModel.FILES, SshSignInModel.FOUND, SshSignInModel.FOUND_KIND,
                SshSignInModel.FOUND_SURE, SshSignInModel.SAID_FINE_AT, SshSignInModel.SERVER_ID)
            .search(SshSignInModel.ACCOUNT, SshSignInModel.ADDRESS, SshSignInModel.KEY_NAME));
        made.put(SshProgramModel.MODEL_ID, RecordSource.of(SshProgramModel.REF).baseCriteria(SshSignInParts::shownPrograms)
            .project(SshProgramModel.FIRST_AT, SshProgramModel.RAN_AS, SshProgramModel.KIND, SshProgramModel.COMMAND,
                SshProgramModel.TIMES, SshProgramModel.LAST_AT, SshProgramModel.FOUND, SshProgramModel.POINTS,
                SshProgramModel.SIGN_IN_ID).search(SshProgramModel.COMMAND));
        // The system task runs, which task_run_end and task_run_pause name by their codes.
        made.put(SystemTaskHistoryModel.MODEL_ID, RecordSource.of(SystemTaskHistoryModel.REF).project(
            SystemTaskHistoryModel.TASK_TYPE, SystemTaskHistoryModel.STATUS, SystemTaskHistoryModel.PROGRESS_MESSAGE,
            SystemTaskHistoryModel.STARTED_AT, SystemTaskHistoryModel.ENDED_AT,
            SystemTaskHistoryModel.STOP_REQUESTED_AT).search(SystemTaskHistoryModel.TASK_TYPE,
            SystemTaskHistoryModel.PROGRESS_MESSAGE));
        // The TV page's links in force, which tv_link_set makes and tv_link_end ends by their codes; never an address.
        made.put(ShareLinkModel.MODEL_ID, TrafficTvLinks.listed());
        // The things watched elsewhere, which watch_set makes and changes by their codes; never the header's value.
        made.put(WatchedThingModel.MODEL_ID, RecordSource.of(WatchedThingModel.REF).project(WatchedThingModel.NAME,
            WatchedThingModel.KIND, WatchedThingModel.ADDRESS, WatchedThingModel.PORT, WatchedThingModel.ENABLED)
            .search(WatchedThingModel.NAME, WatchedThingModel.ADDRESS));
        // The past outages, kept a year, which an assistant pages by the thing or the app they are about (list
        // kind=outage of=W12, of=S3), each in the Uptime tab's words (OutsideReads), the newest first; an open row is
        // the watch's own bookkeeping, never an outage.
        made.put(SiteOutageModel.MODEL_ID, RecordSource.of(SiteOutageModel.REF).assistantNoun("outage")
            .project(SiteOutageModel.DOWN_SINCE, SiteOutageModel.ENDED_AT)
            .baseCriteria(SiteOutageModel.ENDED_AT::isNotNull).orderedDescendingBy(SiteOutageModel.DOWN_SINCE));
        // An app's task sandboxes, which delete SB4 destroys; list kind=sandbox of=AP12 pages one app's.
        made.put(SandboxModel.MODEL_ID, RecordSource.of(SandboxModel.REF).project(SandboxModel.IMAGE,
            SandboxModel.STATE, SandboxModel.MEMORY_MB, SandboxModel.WORK_MB, SandboxModel.LAST_USED_AT,
            SandboxModel.INSTANCE_ID, SandboxModel.SERVER_ID).search(SandboxModel.IMAGE));
        // The names a server keeps pointing at its own address (list kind=dynamic_dns_name of=S1), with how they report
        // and what the last report established; the token stays on the record, never in a list, and an update address
        // holding its token is shown by its host and a shortened tail.
        made.put(DynamicDnsNameModel.MODEL_ID, RecordSource.of(DynamicDnsNameModel.REF).project(
            DynamicDnsNameModel.HOSTNAME, DynamicDnsNameModel.RECORD_TYPE, DynamicDnsNameModel.WAY,
            DynamicDnsNameModel.LAST_ANSWER, DynamicDnsNameModel.ADDRESS, DynamicDnsNameModel.CONFIRMED_AT,
            DynamicDnsNameModel.UNCONFIRMED_SINCE, DynamicDnsNameModel.SERVER_ID).search(DynamicDnsNameModel.HOSTNAME)
            .subtitle((row, chain) -> DynamicDnsClient.shownAddress(row)));
        // A server's disk pools (list kind=disk_pool of=S1), each by its name, type and state; server_read says each
        // one's drives and health, server_pool_set changes it.
        made.put(DiskPoolModel.MODEL_ID, RecordSource.of(DiskPoolModel.REF).project(DiskPoolModel.NAME,
            DiskPoolModel.TYPE, DiskPoolModel.STATE, DiskPoolModel.MOUNT_POINT, DiskPoolModel.SERVER_ID)
            .search(DiskPoolModel.NAME));
        // Where alerts go, which notification_channel_set makes and changes by their codes; never a webhook's address,
        // which is its secret.
        made.put(NotificationChannelModel.MODEL_ID, RecordSource.of(NotificationChannelModel.REF).project(
            NotificationChannelModel.NAME, NotificationChannelModel.KIND, NotificationChannelModel.FORMAT,
            NotificationChannelModel.ADDRESS).search(NotificationChannelModel.NAME));
        // The ways mail leaves by, in the order they are tried, which mail_way_set makes and mail_way_move moves by
        // their codes; never what one signs in with. zenit-delivery's own source keeps them from assistants, as a host
        // without these tools has no use for them.
        made.put(MailWayModel.MODEL_ID, RecordSource.of(MailWayModel.REF).project(MailWayModel.NAME,
            MailWayModel.KIND, MailWayModel.ADDRESS, MailWayModel.PORT).search(MailWayModel.NAME)
            .orderedBy(MailWayModel.POSITION));
        made.forEach((model, builder) -> builder.permission(HohenheimSources.ADMIN_ACCESS));
        // The /manage Provisioning tab's own scope: an app's own variables, for whoever may view the app. A secret's
        // value is never projected (a source refuses it); its kind says it is one. A row Hohenheim wrote itself shows
        // by its name and that fact alone (SystemVariables.PLAIN_VALUE_READ).
        made.put(InstanceVariableModel.MODEL_ID, RecordSource.of(InstanceVariableModel.REF).project(
            InstanceVariableModel.KEY, InstanceVariableModel.KIND, InstanceVariableModel.PLAIN_VALUE,
            InstanceVariableModel.SYSTEM_OWNED, InstanceVariableModel.INSTANCE_ID)
            .fieldAccess(field -> InstanceVariableModel.PLAIN_VALUE.getName().equals(field)
                ? SystemVariables.PLAIN_VALUE_READ : null)
            .search(InstanceVariableModel.KEY).scopedBy(TenantScopes.INSTANCE_VARIABLES));
        // The runs of an app's schedules, for whoever may view the app; its schedules are ManagePanel's own source.
        made.put(RecordScheduleRunModel.MODEL_ID, RecordSource.of(RecordScheduleRunModel.REF).project(
            RecordScheduleRunModel.STATUS, RecordScheduleRunModel.TRIGGER,
            RecordScheduleRunModel.STARTED_AT, RecordScheduleRunModel.ENDED_AT, RecordScheduleRunModel.SCHEDULE_ID)
            .scopedBy(TenantScopes.INSTANCE_SCHEDULE_RUNS));
        Map<Identifier, RecordSource<?>> lists = new LinkedHashMap<>();
        for (Map.Entry<Identifier, RecordSource.Builder<?>> kind : made.entrySet()) {
            Identifier model = kind.getKey();
            RecordSource.Builder<?> builder = kind.getValue();
            if (declaredForAssistants(model) != null) continue;
            Identifier id = HohenheimIds.id(model.getPath() + "_list");
            RecordSource<?> source = RecordSourceRegistry.INSTANCE.declaredFor(id);
            if (source == null) {
                source = builder.id(id).build();
                RecordSourceRegistry.INSTANCE.register(source);
            }
            lists.put(model, source);
        }
        // What a read of a watched thing or an address says of its checks from outside, and its past outages' rows.
        OutsideReads.declare();
        return lists;
    }

    /** @return the source declared under the model's own id, null for none or one kept from assistants */
    private static @Nullable RecordSource<?> declaredForAssistants(@NonNull Identifier model) {
        RecordSource<?> declared = RecordSourceRegistry.INSTANCE.declaredFor(model);
        return declared == null || declared.notForAssistants() != null ? null : declared;
    }

    /**
     * @return the sentence naming every Hohenheim code by its letters and its kind, and a run's, read from the code
     *     kinds themselves
     */
    private static @NonNull String codes() {
        List<String> named = new ArrayList<>();
        List<Identifier> models = new ArrayList<>();
        for (Identifier model : RecordCodeKinds.models()) {
            if (HohenheimIds.PRODUCT.namespace().equals(model.getNamespace())) models.add(model);
        }
        models.add(OperationRunModel.MODEL_ID);
        for (Identifier model : models) {
            if (RecordCodeKinds.of(model) instanceof RecordCodeBehaviour.Allocated kind) {
                named.add(kind.prefix() + " " + AssistantNoun.of(model));
            }
        }
        return "Codes start with their kind's letters: " + String.join(", ", named) + ".";
    }
}
