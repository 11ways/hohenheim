package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.model.BuildHookModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceQuotaModel;
import be.elevenways.hohenheim.model.NetworkModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.cms.BuildHookParts;
import be.elevenways.hohenheim.server.cms.GameProxyBackendParts;
import be.elevenways.hohenheim.server.cms.CertificateOperations;
import be.elevenways.hohenheim.server.cms.CertificateParts;
import be.elevenways.hohenheim.server.cms.DnsOperations;
import be.elevenways.hohenheim.server.cms.DnsPeerParts;
import be.elevenways.hohenheim.server.cms.GameDomainResource;
import be.elevenways.hohenheim.server.cms.InstanceQuotaParts;
import be.elevenways.hohenheim.server.cms.LocalNetworkParts;
import be.elevenways.hohenheim.server.cms.NetworkMemberParts;
import be.elevenways.hohenheim.server.cms.NetworkParts;
import be.elevenways.hohenheim.server.cms.NfsOpeningParts;
import be.elevenways.hohenheim.server.cms.OwnNetworkNameParts;
import be.elevenways.hohenheim.server.cms.SharedFolderActions;
import be.elevenways.hohenheim.server.cms.SharedFolderParts;
import be.elevenways.hohenheim.server.cms.SharedFolderUseParts;
import be.elevenways.hohenheim.server.cms.TemplateChildParts;
import be.elevenways.hohenheim.server.cms.WatchedThingParts;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpResponse;
import be.elevenways.zenit.ai.server.mcp.host.McpToolContext;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.HOSTNAME;
import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.MAX_ADDRESSES;

/**
 * Hohenheim's hand-declared tools that set up what apps are made from and reached by: a template's variables and
 * databases, game addresses and a proxy's backends, build hooks, owners' limits, certificates and DNS zone imports
 * and peers, each over the operations the panel's forms and buttons run; {@link HohenheimTools} offers them beside
 * its own.
 *
 * AIDEV-NOTE: declarations only, as in HohenheimTools: a gate, a check or a writer of a tool here is its operation's.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
final class HohenheimSetupTools {

    private static final String TEMPLATE = "template";
    private static final String PROXY_APP = "proxy_app";
    private static final String NEGOTIATE_KEY = "negotiate_key";
    private static final String NETWORK = "network";
    private static final String LOCAL_NETWORK = "local_network";
    private static final String REPAIR_ACCESS = "repair_access";

    private HohenheimSetupTools() {
    }

    /** @return every tool of this class, in the order an assistant is offered them */
    static @NonNull List<McpHostTool> declared() {
        // A template's variable and database have no code: the template's code and their key name them.
        McpHostTool templateVariableSet = McpCodeTool.builder("template_variable_set",
                HohenheimTools.words("mcp_tool_template_variable_set"), HohenheimTools.writes())
            .subject(TEMPLATE, HohenheimTools.words("mcp_code_template_part"))
            .route(TemplateChildParts.VARIABLE_WRITES.set(), HohenheimMcpAnswers::changed)
            .build();
        McpHostTool templateDatabaseSet = McpCodeTool.builder("template_database_set",
                HohenheimTools.words("mcp_tool_template_database_set"), HohenheimTools.writes())
            .subject(TEMPLATE, HohenheimTools.words("mcp_code_template_part"))
            .route(TemplateChildParts.DATABASE_WRITES.set(), HohenheimMcpAnswers::changed)
            .build();
        McpHostTool templateVolumeSet = McpCodeTool.builder("template_volume_set",
                HohenheimTools.words("mcp_tool_template_volume_set"), HohenheimTools.writes())
            .subject(TEMPLATE, HohenheimTools.words("mcp_code_template_part"))
            .route(TemplateChildParts.VOLUME_WRITES.set(), HohenheimMcpAnswers::changed)
            .build();
        // The hostname players connect to (D4) is named hostname; its name before "address" named a site answers.
        McpHostTool gameAddressSet = McpCodeTool.builder("game_address_set",
                HohenheimTools.words("mcp_tool_game_address_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_game_address_set"))
            .formerArgument(HOSTNAME.former(), HOSTNAME.word())
            .creates(GameDomainResource.WRITES.create(), null, List.of(HOSTNAME.word(), "backend_app", "proxy_app"),
                HohenheimTools.words("game_address_thing"))
            .route(GameDomainResource.WRITES.change(), HohenheimMcpAnswers::changed)
            .build();
        // A proxy's backend is named by its proxy app's code and its name.
        McpHostTool proxyBackendSet = McpCodeTool.builder("proxy_backend_set",
                HohenheimTools.words("mcp_tool_proxy_backend_set"), HohenheimTools.writes())
            .subject(PROXY_APP, HohenheimTools.words("mcp_code_proxy_backend_set"))
            .route(GameProxyBackendParts.WRITES.set(), HohenheimMcpAnswers::changed)
            .build();
        // A network of one's own: made on its server, changed by its code; deleted by the delete tool.
        McpHostTool networkSet = McpCodeTool.builder("network_set", HohenheimTools.words("mcp_tool_network_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_network_set"))
            .creates(NetworkParts.WRITES.create(), null, List.of("server", NetworkModel.NAME.getInputName()),
                HohenheimTools.words("network_thing"))
            .route(NetworkParts.WRITES.change(), HohenheimMcpAnswers::changed)
            .build();
        // An app on a network is named by the network's code and the name it has there.
        McpHostTool networkAppSet = McpCodeTool.builder("network_app_set",
                HohenheimTools.words("mcp_tool_network_app_set"), HohenheimTools.writes())
            .subject(NETWORK, HohenheimTools.words("mcp_code_network_app_set"))
            .route(NetworkMemberParts.WRITES.set(), HohenheimMcpAnswers::changed)
            .build();
        // A server's local network: changed by its code (its switch and where other names are asked), never made.
        McpHostTool localNetworkSet = McpCodeTool.builder("local_network_set",
                HohenheimTools.words("mcp_tool_local_network_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_local_network_set"))
            .route(LocalNetworkParts.WRITES.change(), HohenheimMcpAnswers::changed)
            .build();
        // A name added to a local network is named by the network's code and the name as typed.
        McpHostTool localNetworkNameSet = McpCodeTool.builder("local_network_name_set",
                HohenheimTools.words("mcp_tool_local_network_name_set"), HohenheimTools.writes())
            .subject(LOCAL_NETWORK, HohenheimTools.words("mcp_code_local_network_name_set"))
            .route(LocalNetworkParts.NAME_WRITES.set(), HohenheimMcpAnswers::changed)
            .build();
        // A name added to a network of one's own is named by the network's code and its label there.
        McpHostTool networkNameSet = McpCodeTool.builder("network_name_set",
                HohenheimTools.words("mcp_tool_network_name_set"), HohenheimTools.writes())
            .subject(NETWORK, HohenheimTools.words("mcp_code_network_name_set"))
            .route(OwnNetworkNameParts.WRITES.set(), HohenheimMcpAnswers::changed)
            .build();
        // A shared folder: made on its server, changed by its code; deleted by the delete tool, refused while used.
        // repair_access preview counts what Repair access would change (nothing changed), run starts it as a run.
        McpHostTool sharedFolderSet = McpCodeTool.builder("shared_folder_set",
                HohenheimTools.words("mcp_tool_shared_folder_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_shared_folder_set"))
            .optionalChoice(REPAIR_ACCESS, HohenheimTools.words("mcp_shared_folder_repair_access"),
                List.of("preview", "run"))
            .optionalChoice("make_again", HohenheimTools.words("mcp_shared_folder_make_again"), List.of("empty"))
            .creates(SharedFolderParts.WRITES.create(), null, List.of("server", SharedFolderModel.NAME.getInputName()),
                HohenheimTools.words("shared_folder_thing"))
            .route(SharedFolderParts.WRITES.change(), HohenheimMcpAnswers::changed)
            .route(SharedFolderActions.PREVIEW_REPAIR, HohenheimMcpAnswers::said, REPAIR_ACCESS, "preview")
            .route(SharedFolderActions.REPAIR, null, REPAIR_ACCESS, "run")
            .route(SharedFolderActions.MAKE_AGAIN, HohenheimMcpAnswers::said, "make_again", "empty")
            .build();
        // An app's use of a shared folder: given under the app, changed by its code; taken away by the delete tool.
        McpHostTool sharedFolderAppSet = McpCodeTool.builder("shared_folder_app_set",
                HohenheimTools.words("mcp_tool_shared_folder_app_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_shared_folder_app_set"))
            .creates(SharedFolderUseParts.WRITES.create(), null, List.of("app", "folder",
                SharedFolderUseModel.CONTAINER_PATH.getInputName()), HohenheimTools.words("shared_folder_app_thing"))
            .route(SharedFolderUseParts.WRITES.change(), HohenheimMcpAnswers::changed)
            .build();
        // A shared folder opened by NFS: made on the folder, closed by the delete tool, never changed.
        McpHostTool nfsOpeningMake = McpCodeTool.builder("nfs_opening_make",
                HohenheimTools.words("mcp_tool_nfs_opening_make"), HohenheimTools.writes())
            .subject("folder", HohenheimTools.words("mcp_code_nfs_opening_make"))
            .route(NfsOpeningParts.OPEN, HohenheimMcpAnswers::said)
            .build();
        // A hook's URL is a credential: it waits on the app's Build hooks tab, never in the answer.
        McpHostTool buildHookSet = McpCodeTool.builder("build_hook_set",
                HohenheimTools.words("mcp_tool_build_hook_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_build_hook_set"))
            .creates(BuildHookParts.MAKE, HohenheimSetupTools::hookParked, List.of(BuildHookParts.APP,
                BuildHookModel.NAME.getInputName()), HohenheimTools.words("build_hook_thing"))
            .route(BuildHookParts.REPLACE_URL, HohenheimSetupTools::hookParked)
            .build();
        McpHostTool quotaSet = McpCodeTool.builder("quota_set", HohenheimTools.words("mcp_tool_quota_set"),
                HohenheimTools.writes())
            .argument(InstanceQuotaModel.MAX_SITES.getInputName(), MAX_ADDRESSES.word())
            .formerArgument(MAX_ADDRESSES.former(), MAX_ADDRESSES.word())
            .single(InstanceQuotaParts.SET, HohenheimMcpAnswers::changed, Map.of());
        McpHostTool certificateSet = McpCodeTool.builder("certificate_set",
                HohenheimTools.words("mcp_tool_certificate_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_certificate_set"))
            .creates(CertificateParts.WRITES.create(), null, List.of("name",
                CertificateModel.CERTIFICATE_PEM.getInputName(), CertificateModel.PRIVATE_KEY_PEM.getInputName()),
                HohenheimTools.words("certificate_upload_thing"))
            .route(CertificateParts.WRITES.change(), HohenheimMcpAnswers::changed)
            .build();
        McpHostTool certificateSign = McpCodeTool.builder("certificate_sign",
                HohenheimTools.words("mcp_tool_certificate_sign"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_certificate_sign"))
            .creates(CertificateOperations.SIGN, HohenheimSetupTools::signed, List.of(
                CertificateOperations.SIGNING_REQUEST.getInputName(), CertificateOperations.DOMAINS.getInputName()),
                HohenheimTools.words("certificate_signed_thing"))
            .route(CertificateOperations.RESIGN, HohenheimSetupTools::signed)
            .build();
        // A domain is named by its origin as well as its code, as every tool taking a domain takes it.
        McpHostTool zoneImport = McpCodeTool.builder("domain_import",
                HohenheimTools.words("mcp_tool_dns_zone_import"), HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_dns_zone_import"))
            .route(DnsOperations.IMPORT_ZONE, HohenheimMcpAnswers::told)
            .build();
        // negotiate_key makes a new shared transfer key with a Hohenheim peer, on both sides, as the panel's button.
        McpHostTool peerSet = McpCodeTool.builder("dns_peer_set", HohenheimTools.words("mcp_tool_dns_peer_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_dns_peer_set"))
            .flag(NEGOTIATE_KEY, HohenheimTools.words("mcp_negotiate_key"))
            .creates(DnsPeerParts.WRITES.create(), null, "name", HohenheimTools.words("dns_peer_thing"))
            .route(DnsPeerParts.WRITES.change(), HohenheimMcpAnswers::changed, NEGOTIATE_KEY, "false")
            .route(DnsOperations.NEGOTIATE_KEY, HohenheimMcpAnswers::told, NEGOTIATE_KEY, "true")
            .build();
        // A thing watched elsewhere (a web address, a port, a name, a ping, a report): its report-in address waits,
        // shown once to the account behind the call, never in the answer.
        McpHostTool watchSet = McpCodeTool.builder("watch_set", HohenheimTools.words("mcp_tool_watch_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_watch_set"))
            .creates(WatchedThingParts.CREATE, null, List.of(WatchedThingModel.KIND.getInputName()),
                HohenheimTools.words("watched_thing_thing"))
            // ask_now asks what the same arguments describe once, from every server that may, and adds nothing.
            .previews("ask_now", HohenheimTools.words("mcp_watch_ask_now"), WatchedThingParts.ASK_NOW,
                HohenheimMcpAnswers::said)
            .route(WatchedThingParts.CHANGE, HohenheimMcpAnswers::changed)
            .build();
        return List.of(templateVariableSet, templateDatabaseSet, templateVolumeSet, gameAddressSet, proxyBackendSet,
            networkSet, networkAppSet, localNetworkSet, localNetworkNameSet, sharedFolderSet, sharedFolderAppSet, nfsOpeningMake,
            buildHookSet, quotaSet, certificateSet, certificateSign, zoneImport, peerSet, watchSet, networkNameSet);
    }

    /** A hook made or given a new URL, by its code: the URL waits for the caller's account on its app's tab. */
    private static @NonNull McpResponse hookParked(@NonNull McpToolContext context, @Nullable UUID hook) {
        Row row = hook == null ? null : Models.get(BuildHookModel.class).findById(hook);
        if (row == null) return McpResponse.create().line("done");
        String code = RecordCodes.nameUnjudged(BuildHookModel.MODEL_ID, String.valueOf(hook));
        String app = RecordCodes.nameUnjudged(InstanceModel.MODEL_ID,
            String.valueOf((Object) row.get(BuildHookModel.INSTANCE_ID)));
        return McpResponse.create().line(context.access().text(HohenheimTools.words("mcp_build_hook_parked")
            .withArg("hook", code).withArg("app", app)));
    }

    /** A certificate a signing request ordered, by its code: issued with its expiry, or waiting with the reason. */
    private static @NonNull McpResponse signed(@NonNull McpToolContext context, @Nullable Integer certificate) {
        Row row = certificate == null ? null : Models.get(CertificateModel.class).findById(certificate);
        if (row == null) return McpResponse.create().line("done");
        String code = RecordCodes.nameUnjudged(CertificateModel.MODEL_ID, String.valueOf(certificate));
        Instant expires = row.get(CertificateModel.EXPIRES_ON);
        if (CertificateModel.STATUS_ACTIVE.equals(row.get(CertificateModel.STATUS)) && expires != null) {
            return McpResponse.create().line("certificate " + code + ": issued, expires "
                + context.text().moment(expires));
        }
        return McpResponse.create().line("certificate " + code + ": not issued yet; the renewal sweep tries it again")
            .untrustedLine("reason: ", "reason", row.get(CertificateModel.RENEWAL_ERROR));
    }
}
