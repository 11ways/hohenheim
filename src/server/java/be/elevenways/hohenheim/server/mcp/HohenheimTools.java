package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.server.cms.DatabasePower;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.game.GameDomainOperations;
import be.elevenways.hohenheim.instance.InstanceAttachmentOperations;
import be.elevenways.hohenheim.instance.InstanceBackupOperations;
import be.elevenways.hohenheim.instance.InstanceLogOperations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.InstanceScheduleOperations;
import be.elevenways.hohenheim.instance.InstanceSnapshotOperations;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.instance.InstanceVariableOperations;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.preview.PreviewOperations;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.server.cms.AccessListParts;
import be.elevenways.hohenheim.server.cms.AccessRuleParts;
import be.elevenways.hohenheim.server.cms.AddressWrites;
import be.elevenways.hohenheim.server.cms.AppKindWrites;
import be.elevenways.hohenheim.server.cms.AuthProviderParts;
import be.elevenways.hohenheim.server.cms.BackupTargetParts;
import be.elevenways.hohenheim.server.cms.BuildHookParts;
import be.elevenways.hohenheim.server.cms.CertificateOperations;
import be.elevenways.hohenheim.server.cms.CertificateParts;
import be.elevenways.hohenheim.server.cms.DatabaseDumpParts;
import be.elevenways.hohenheim.server.cms.DatabaseParts;
import be.elevenways.hohenheim.server.cms.SiteBackupParts;
import be.elevenways.hohenheim.server.cms.DnsOperations;
import be.elevenways.hohenheim.server.cms.DnsRecordSets;
import be.elevenways.hohenheim.server.cms.DnsZoneWrites;
import be.elevenways.hohenheim.server.cms.DomainParts;
import be.elevenways.hohenheim.server.cms.EnvironmentParts;
import be.elevenways.hohenheim.server.cms.GitConnectionWrites;
import be.elevenways.hohenheim.server.cms.KindSettingsWrites;
import be.elevenways.hohenheim.server.cms.HostParts;
import be.elevenways.hohenheim.server.cms.InstanceTemplateParts;
import be.elevenways.hohenheim.server.cms.NetworkParts;
import be.elevenways.hohenheim.server.cms.NfsOpeningParts;
import be.elevenways.hohenheim.server.cms.SharedFolderParts;
import be.elevenways.hohenheim.server.cms.SharedFolderUseParts;
import be.elevenways.hohenheim.server.cms.MailWayParts;
import be.elevenways.hohenheim.server.cms.NotificationChannelParts;
import be.elevenways.hohenheim.server.cms.ProjectParts;
import be.elevenways.hohenheim.server.cms.ProtectedPathParts;
import be.elevenways.hohenheim.server.cms.ReconcileFindingParts;
import be.elevenways.hohenheim.server.cms.ReleasedClaimParts;
import be.elevenways.hohenheim.server.cms.RuntimeImageParts;
import be.elevenways.hohenheim.server.cms.SiteKindWrites;
import be.elevenways.hohenheim.server.cms.SitePortMoves;
import be.elevenways.hohenheim.server.files.SiteFileMoves;
import be.elevenways.hohenheim.server.cms.SiteRedirectParts;
import be.elevenways.hohenheim.server.cms.SiteRegistrationTokens;
import be.elevenways.hohenheim.server.cms.SiteWrites;
import be.elevenways.hohenheim.server.cms.StackOperations;
import be.elevenways.hohenheim.server.cms.WatchedThingParts;
import be.elevenways.hohenheim.server.sandbox.SandboxParts;
import be.elevenways.hohenheim.server.instance.InstancePurges;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.hohenheim.source.GitProviderOperations;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpToolCollection;
import be.elevenways.zenit.auth.server.mcp.AccountTools;
import be.elevenways.zenit.auth.server.mcp.AuthTools;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.delivery.server.cms.MailWayResource;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.ADDRESS;
import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.DOMAIN;
import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.HOSTNAME;
import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.SERVER;

/**
 * Hohenheim's hand-declared tools: one act over every kind of record it applies to, routed by the code's kind
 * ({@link McpCodeTool}), and each app kind's create-or-change tool, each over the operations the panel runs.
 *
 * AIDEV-NOTE: a tool here names its operations and its words, nothing else: a gate, a check or a writer of its own is
 * the operation's. Every route's operation is placed by no other tool (McpCoverage.placedTwice pins that).
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class HohenheimTools extends McpToolCollection {

    private static final String WITH_DATA = "with_data";
    private static final String FORCE = "force";
    private static final String PERMANENT = "permanent";
    private static final String OLD_VOLUMES = "old_volumes";
    private static final String SITE_FILES = "site_files";
    private static final String DROP = "drop";
    private static final String ACTION = "action";
    private static final String CONSOLE = "console";
    private static final String BACKGROUND = "background";
    private static final String OWNER = "owner";
    private static final String TEMPLATE = "template";

    private HohenheimTools() {
        for (McpHostTool tool : declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimDataTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimHostTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimCatalogTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimAppPartTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimSiteAccessTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimSettingsTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimMoveUndoTaskTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimSetupTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimSpamNotificationTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimTrafficTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimTvLinkTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimSignedLinkTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimDnsMoveTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimFilePasswordTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimAppNetworkTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimRecordActionTools.declared()) this.addTool(tool);
        for (McpHostTool tool : HohenheimVpnTools.declared()) this.addTool(tool);
    }

    /** @return the collection of every hand-declared tool */
    public static @NonNull HohenheimTools build() {
        return new HohenheimTools();
    }

    static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.HOHENHEIM.of(key);
    }

    private static @NonNull List<McpHostTool> declared() {
        McpHostTool logs = McpCodeTool.builder("logs", words("mcp_tool_logs"), McpHostTool.Annotations.ofReadOnly())
            .code(words("mcp_code_logs"))
            .route(InstanceLogOperations.READ_LOG, HohenheimMcpAnswers::log)
            .route(InstanceLogOperations.READ_BUILD_LOG, HohenheimMcpAnswers::log)
            .route(InstanceLogOperations.READ_DEPLOY_LOG, HohenheimMcpAnswers::log)
            .build();
        McpCodeTool.Builder deletes = McpCodeTool.builder("delete", words("mcp_tool_delete"), destroys())
            .code(words("mcp_code_delete"))
            .flag(WITH_DATA, words("mcp_with_data"))
            .flag(FORCE, words("mcp_force"))
            .flag(PERMANENT, words("mcp_permanent"))
            .flag(OLD_VOLUMES, words("mcp_old_volumes"))
            .flag(SITE_FILES, words("mcp_site_files"))
            // An app goes to the trash, with its data or without; one already there is deleted for good, its folders
            // with it and its backups kept (R17 P11).
            .route(InstanceOperations.DELETE, null, WITH_DATA, "false", PERMANENT, "false", OLD_VOLUMES, "false")
            .route(InstanceOperations.DESTROY_WITH_DATA, null, WITH_DATA, "true", PERMANENT, "false", OLD_VOLUMES,
                "false")
            .route(InstancePurges.PURGE, null, WITH_DATA, "false", PERMANENT, "true", OLD_VOLUMES, "false")
            // The old volumes a remake of its container kept (its health names them) go alone, the app staying.
            .route(InstanceOperations.DROP_OLD_VOLUMES, null, WITH_DATA, "false", PERMANENT, "false", OLD_VOLUMES,
                "true")
            .route(InstanceBackupOperations.DELETE_BACKUP, null)
            .route(InstanceSnapshotOperations.DELETE, null)
            .route(InstanceAttachmentOperations.DETACH_DEVICE, null)
            .route(InstanceAttachmentOperations.DELETE_DATABASE_LINK, null)
            .route(VolumeOperations.DESTROY, null)
            .route(GameDomainOperations.DELETE, null)
            .route(PreviewOperations.EXPIRE, HohenheimMcpAnswers::output)
            // A site goes to the trash; one already there is removed for good, as the panel's trash does.
            .route(SiteWrites.DELETE, null, PERMANENT, "false")
            .route(SiteWrites.PURGE, null, PERMANENT, "true")
            .route(AccessRuleParts.DELETE, null)
            .route(BuildHookParts.REVOKE, null)
            .route(DnsOperations.DELETE_ZONE, null)
            .route(DnsOperations.DELETE_PEER, null)
            .route(DatabaseParts.DELETE, null, FORCE, "false")
            .route(DatabaseParts.FORCE_DELETE, null, FORCE, "true")
            .route(DatabaseParts.DELETE_ENGINE, null, FORCE, "false")
            .route(DatabaseParts.FORCE_DELETE_ENGINE, null, FORCE, "true")
            .route(DatabaseDumpParts.DELETE, null)
            .route(SiteBackupParts.DELETE, null)
            .route(BackupTargetParts.DELETE, null)
            .route(StackOperations.DELETE_STACK, null)
            .route(StackOperations.DELETE_SERVICE, null)
            .route(HostParts.DELETE, null, OLD_VOLUMES, "false", SITE_FILES, "false")
            // The old volumes a server's own list keeps (its page names them) go alone, the server staying.
            .route(HostParts.DROP_OLD_VOLUMES, null, OLD_VOLUMES, "true", SITE_FILES, "false")
            // The folders of deleted sites this installation's own server keeps (its page names them) go alone too.
            .route(HostParts.DROP_LEFT_SITE_FILES, null, OLD_VOLUMES, "false", SITE_FILES, "true")
            .route(RuntimeImageParts.DELETE, null)
            .route(ProjectParts.DELETE, null)
            .route(EnvironmentParts.DELETE, null)
            .route(InstanceScheduleOperations.DELETE_SCHEDULE, null)
            .route(ReconcileFindingParts.REMOVE, null)
            .route(ReleasedClaimParts.LIFT, null)
            .route(GitConnectionWrites.DELETE, null)
            .route(CertificateParts.DELETE, null)
            .route(AddressWrites.DELETE, null)
            .route(AccessListParts.DELETE, null)
            .route(ProtectedPathParts.DELETE, null)
            .route(SiteRedirectParts.DELETE, null)
            .route(AuthProviderParts.DELETE, null)
            .route(InstanceTemplateParts.DELETE, null)
            .route(NotificationChannelParts.DELETE, null)
            .route(MailWayParts.DELETE, null)
            .route(WatchedThingParts.DELETE, null)
            .route(NetworkParts.DELETE, null)
            .route(SharedFolderParts.DELETE, null)
            .route(SharedFolderUseParts.DELETE, null)
            .route(NfsOpeningParts.DELETE, null)
            .route(SandboxParts.DESTROY, null);
        // zenit-auth's people and roles are deleted here too, by their own operations, and the caller's own API keys
        // revoked.
        for (Operation<?, ?, ?> operation : AuthTools.DELETES) deletes.route(operation, null);
        AccountTools.routeRevoke(deletes);
        McpHostTool delete = deletes.build();
        McpHostTool deploy = McpCodeTool.builder("deploy", words("mcp_tool_deploy"), writes())
            .code(words("mcp_code_deploy"))
            .route(InstanceOperations.DEPLOY, null)
            .route(StackOperations.DEPLOY, null)
            .build();
        // The release an app keeps is dropped by the same tool that goes back to it: one act on it, two variants.
        McpHostTool rollBack = McpCodeTool.builder("roll_back", words("mcp_tool_roll_back"), destroys())
            .code(words("mcp_code_roll_back"))
            .flag(DROP, words("mcp_drop"))
            .route(InstanceOperations.ROLLBACK, null, DROP, "false")
            .route(InstanceOperations.DROP_KEPT_RELEASE, null, DROP, "true")
            .route(StackOperations.ROLLBACK, null)
            .route(SiteOperations.ROLLBACK_RELEASE, null)
            .build();
        // A trashed site comes back as it was deleted, through the panel trash's own restore; a live one goes back to a
        // saved revision, through its history tab's own restore.
        McpHostTool restore = McpCodeTool.builder("address_restore", words("mcp_tool_site_restore"), writes())
            .code(words("mcp_code_site_restore"))
            .route(SiteWrites.RESTORE, null)
            .routeByState(SiteWrites.RESTORE_REVISION, HohenheimMcpAnswers::changed)
            .build();
        // A trashed app comes back stopped, through the Instances list's Trash's own restore: an app tool, as the
        // address's is an address tool, never the address tool answering for another kind.
        McpHostTool appRestore = McpCodeTool.builder("app_restore", words("mcp_tool_app_restore"), writes())
            .code(words("mcp_code_app_restore"))
            .route(InstancePurges.RESTORE, null)
            .build();
        McpHostTool power = McpCodeTool.builder("power", words("mcp_tool_power"), writes())
            .code(words("mcp_code_power"))
            .choice(ACTION, words("mcp_action"), List.of("start", "stop", "restart"), null)
            // A database server (DE3) and a dedicated database (DB4) are powered as an app is: the engine they own.
            .route(DatabasePower.START_SERVER, HohenheimMcpAnswers::power, ACTION, "start")
            .route(DatabasePower.STOP_SERVER, HohenheimMcpAnswers::power, ACTION, "stop")
            .route(DatabasePower.RESTART_SERVER, HohenheimMcpAnswers::power, ACTION, "restart")
            .route(DatabasePower.START_DATABASE, HohenheimMcpAnswers::power, ACTION, "start")
            .route(DatabasePower.STOP_DATABASE, HohenheimMcpAnswers::power, ACTION, "stop")
            .route(DatabasePower.RESTART_DATABASE, HohenheimMcpAnswers::power, ACTION, "restart")
            .route(InstanceOperations.START, HohenheimMcpAnswers::power, ACTION, "start")
            .route(InstanceOperations.STOP, HohenheimMcpAnswers::power, ACTION, "stop")
            .route(InstanceOperations.RESTART, HohenheimMcpAnswers::power, ACTION, "restart")
            .route(StackOperations.STOP, null, ACTION, "stop")
            // A server (SR3) only restarts, as its page asks it: the apps that stop and the order they come back in.
            .route(HostParts.RESTART_SERVER, HohenheimMcpAnswers::said, ACTION, "restart")
            .build();
        // An app's backup answers its run at once, as a database's does: a whole backup outlasts a tool call (R11 P3).
        McpHostTool backUp = McpCodeTool.builder("back_up", words("mcp_tool_back_up"), writes())
            .code(words("mcp_code_back_up"))
            .route(InstanceOperations.BACK_UP_NOW, null)
            .route(DatabaseParts.BACK_UP_NOW, null)
            .route(SiteBackupParts.BACK_UP_NOW, null)
            .build();
        // A command that outlasts a call runs in the background: its run's code answers at once (an import of hours).
        McpHostTool exec = McpCodeTool.builder("app_exec", words("mcp_tool_app_exec"), writes())
            .code(words("mcp_code_exec"))
            .flag(CONSOLE, words("mcp_console"))
            .flag(BACKGROUND, words("mcp_exec_background"))
            .route(InstanceOperations.EXEC, HohenheimMcpAnswers::exec, CONSOLE, "false", BACKGROUND, "false")
            .route(InstanceOperations.EXEC_IN_BACKGROUND, null, CONSOLE, "false", BACKGROUND, "true")
            .route(InstanceOperations.CONSOLE_COMMAND, HohenheimMcpAnswers::sent, CONSOLE, "true", BACKGROUND, "false")
            .build();
        // A game's actions are its package's data: a read of the app names each with what it asks, and the figures it
        // last read. Some destroy (a ban), so the one tool is marked as destroying.
        McpHostTool game = McpCodeTool.builder("game_command", words("mcp_tool_game_command"), destroys())
            .code(words("mcp_code_game_command"))
            .route(InstanceOperations.GAME_ACTION, HohenheimMcpAnswers::sent)
            .build();
        // The record whose variables are set is their owner: an app's runtime variables, or a template's baseline ones
        // an app made from it starts with (plain values only: a template's secret is a question it asks).
        McpHostTool variables = McpCodeTool.builder("variable_set", words("mcp_tool_variable_set"), writes())
            .subject(OWNER, words("mcp_code_variables"))
            .route(InstanceVariableOperations.SET_VARIABLES, HohenheimMcpAnswers::variableWritten)
            .route(InstanceVariableOperations.SET_TEMPLATE_VARIABLES, HohenheimMcpAnswers::templateVariableWritten)
            .build();
        McpHostTool test = McpCodeTool.builder("test", words("mcp_tool_test"), writes())
            .code(words("mcp_code_test"))
            .route(DomainParts.CHECK_REACH, null)
            .route(DnsOperations.CHECK_HEALTH, HohenheimMcpAnswers::told)
            .route(BackupTargetParts.TEST, HohenheimMcpAnswers::tested)
            .route(HostParts.PROBE, HohenheimMcpAnswers::said)
            .route(NotificationChannelParts.TEST, HohenheimMcpAnswers::delivered)
            .route(MailWayResource.TEST, HohenheimMcpAnswers::delivered)
            .route(GitProviderOperations.TEST_CONNECTION, HohenheimMcpAnswers::connection)
            .route(StackOperations.REFRESH, HohenheimMcpAnswers::output)
            .route(SiteOperations.TEST_APP_ADDRESS, HohenheimMcpAnswers::said)
            .build();
        // DNS records have no code: they are read and set by their domain, each by its name and type.
        McpHostTool recordList = McpCodeTool.builder("dns_record_list", words("mcp_tool_dns_record_list"),
                McpHostTool.Annotations.ofReadOnly())
            .subject(DOMAIN.word(), words("mcp_code_dns_zone_read")).formerArgument(DOMAIN.former(), DOMAIN.word())
            .route(DnsRecordSets.LIST, HohenheimMcpAnswers::records)
            .build();
        McpHostTool recordSet = McpCodeTool.builder("dns_record_set", words("mcp_tool_dns_record_set"), writes())
            .subject(DOMAIN.word(), words("mcp_code_dns_zone_set")).formerArgument(DOMAIN.former(), DOMAIN.word())
            .route(DnsRecordSets.SET, HohenheimMcpAnswers::recordsSet)
            .build();
        // A domain is named by its origin as well as its code, as every tool taking a domain takes it.
        McpHostTool zoneSet = McpCodeTool.builder("domain_set", words("mcp_tool_dns_zone_set"), writes())
            .code(words("mcp_code_dns_zone"))
            .creates(DnsZoneWrites.CREATE, null, DnsZoneModel.ORIGIN.getInputName(), words("dns_zone_thing"))
            .route(DnsZoneWrites.CHANGE, HohenheimMcpAnswers::changed)
            .build();
        // A site's hostname (D4); address_set, its name before "address" named the site, is refused with a pointer.
        McpHostTool hostname = McpCodeTool.builder("hostname_set", words("mcp_tool_address_set"), writes())
            .code(words("mcp_code_address"))
            .formerArgument(ADDRESS.former(), ADDRESS.word())
            .creates(AddressWrites.CREATE, HohenheimMcpAnswers::addressMade,
                List.of(ADDRESS.word(), SiteDomainModel.HOSTNAME.getInputName()),
                words("address_thing"))
            .route(AddressWrites.CHANGE, HohenheimMcpAnswers::changed)
            .build();
        // A new certificate for names, one for a hostname (hostname=D4), or the same one ordered again (code=C8).
        McpHostTool order = McpCodeTool.builder("certificate_order", words("mcp_tool_certificate_order"), writes())
            .code(words("mcp_code_certificate_order"))
            .formerArgument(HOSTNAME.former(), HOSTNAME.word())
            .creates(CertificateOperations.REQUEST, HohenheimMcpAnswers::ordered,
                CertificateOperations.DOMAINS.getInputName(), words("certificate_thing"))
            .route(CertificateOperations.REISSUE, HohenheimMcpAnswers::ordered)
            .routeBy(HOSTNAME.word(), words("mcp_address_certificate_order"), CertificateOperations.REQUEST_FOR_DOMAIN,
                HohenheimMcpAnswers::ordered)
            .build();
        // A waiting manual DNS order is finished, any other Let's Encrypt certificate renewed: as the record stands.
        McpHostTool renew = McpCodeTool.builder("certificate_renew", words("mcp_tool_certificate_renew"), writes())
            .code(words("mcp_code_certificate_renew"))
            .route(CertificateOperations.RENEW, null)
            .routeByState(CertificateOperations.CONTINUE_DNS, null)
            .build();
        // A connection is a credential: a key made for it shows its public half in the answer, never the private one.
        McpHostTool gitConnection = McpCodeTool.builder("git_connection_set", words("mcp_tool_git_connection_set"),
                writes())
            .code(words("mcp_code_git_connection"))
            .creates(GitConnectionWrites.CREATE, HohenheimMcpAnswers::connectionMade,
                List.of(GitProviderModel.NAME.getName(), GitConnectionWrites.KIND), words("git_connection_thing"))
            .route(GitConnectionWrites.CHANGE, HohenheimMcpAnswers::changed)
            .build();
        // Its own tool, never an argument of address_stream_set: a set tool never trashes the site it is given.
        McpHostTool movePorts = McpCodeTool.builder("address_ports_move", words("mcp_tool_site_ports_move"),
                destroys())
            .code(words("mcp_code_site_ports_move"))
            .route(SitePortMoves.MOVE, HohenheimMcpAnswers::portsMoved)
            .build();
        // Its own tool, never an argument of address_static_files_set: a set never copies a site's files, and a change
        // of where they are kept is refused while files are there.
        McpHostTool moveFiles = McpCodeTool.builder("address_files_move", words("mcp_tool_site_files_move"), writes())
            .code(words("mcp_code_site_files_move"))
            .route(SiteFileMoves.MOVE, null)
            .build();
        List<McpHostTool> tools = new ArrayList<>(List.of(logs, delete, deploy, rollBack, restore, appRestore, power,
            backUp, exec, game, variables, test, recordList, recordSet, zoneSet, hostname, order, renew, gitConnection,
            movePorts, moveFiles));
        // An app made from a template named by its own argument; its server and project by their codes, as every
        // creating tool names them. The answer names the new app and its server.
        tools.add(McpCodeTool.builder("app_create_from_template", words("mcp_tool_app_create_from_template"),
                writes())
            .subject(TEMPLATE, words("mcp_code_app_create_from_template"))
            .argument(InstanceTemplateOperations.HOST_ID.getName(), SERVER.word())
            .formerArgument(SERVER.former(), SERVER.word())
            .argument(InstanceTemplateOperations.PROJECT_ID.getName(), AppKindWrites.PROJECT)
            .leavesOut(InstanceTemplateOperations.ENVIRONMENT_ID.getName())
            .route(InstanceTemplateOperations.CREATE_INSTANCE_FROM_TEMPLATE, HohenheimMcpAnswers::appMade)
            .build());
        for (KindSettingsWrites.Kind kind : AppKindWrites.all()) {
            tools.add(McpCodeTool.builder(kind.tool(), kind.described(), writes())
                .code(words("mcp_code_set"))
                .formerArgument(SERVER.former(), SERVER.word())
                .creates(kind.create(), null, kind.needs(), kind.thing())
                .route(kind.change(), HohenheimMcpAnswers::changed)
                // describe code=AP12 names its own kind's tool only; a call still turns another kind (change_kind).
                .describedFor(kind::holds)
                // A template of the kind (template=TP3) takes the same settings; describe code=TP3 names this tool
                // for a template of this kind only.
                .routeBy(TEMPLATE, words("mcp_template_kind_settings"), Objects.requireNonNull(kind.template(),
                    "an app kind writes its templates"), HohenheimMcpAnswers::changed)
                .describedFor(kind::makes)
                .build());
        }
        for (KindSettingsWrites.Kind kind : SiteKindWrites.all()) {
            // A dev namespace's token is shown once in the panel, never here: its create says where, and a lost one is
            // replaced by a route of its own, which every change names by the flag.
            boolean namespace = kind == SiteKindWrites.DEV_NAMESPACE;
            String[] changing = namespace ? new String[] {SiteRegistrationTokens.REGENERATE, "false"} : new String[0];
            McpCodeTool.Builder site = McpCodeTool.builder(kind.tool(), kind.described(), writes())
                .code(words("mcp_code_site"));
            if (namespace) site.flag(SiteRegistrationTokens.REGENERATE, words("site_regenerate_registration_token"));
            site.creates(kind.create(), namespace ? HohenheimMcpAnswers::devNamespaceMade : null, kind.needs(),
                    kind.thing())
                .route(kind.change(), HohenheimMcpAnswers::changed, changing)
                // describe code=S20 names its own kind's tool only; a call still turns another kind (change_kind).
                .describedFor(kind::holds);
            if (namespace) {
                site.route(SiteOperations.REGENERATE_REGISTRATION_TOKEN, HohenheimMcpAnswers::said,
                    SiteRegistrationTokens.REGENERATE, "true").describedFor(kind::holds);
            }
            tools.add(site.build());
        }
        return tools;
    }

    static McpHostTool.@NonNull Annotations writes() {
        return new McpHostTool.Annotations(null, false, false, false, false);
    }

    static McpHostTool.@NonNull Annotations destroys() {
        return new McpHostTool.Annotations(null, false, true, false, false);
    }
}
