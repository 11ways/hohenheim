package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.AppLinkOperations;
import be.elevenways.hohenheim.instance.CertificateHandOverOperations;
import be.elevenways.hohenheim.instance.KerberosKdcOperations;
import be.elevenways.hohenheim.instance.InstanceLogOperations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.site.SiteOperations;
import be.elevenways.hohenheim.server.instance.KerberosKdc;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpResponse;
import be.elevenways.zenit.ai.server.mcp.host.McpToolContext;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * Hohenheim's tools over the acts of one app or site that no create-or-change tool takes: a site's addresses taken out
 * of the route table and back, a machine's install ISO put in and taken out, an app's push webhook registered, an
 * app's link to another app made and removed, a certificate handed to an app and taken back, and an app's deploys
 * and builds listed, and a KDC app's database loaded from a dump and a principal's keytab kept as its secret.
 *
 * AIDEV-NOTE: each was a tool per panel button (site_pause, site_resume, app_attach_media, app_detach_media,
 * app_connect_webhook, app_list_deploys); the variants of one act are now one tool's argument. They stay tools of
 * their own because an operation is reached by exactly one tool (HohenheimMcpTest): the site kinds' and the app
 * kinds' tools are several, so none of them can take the act.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
final class HohenheimRecordActionTools {

    private static final String PAUSED = "paused";
    private static final String REMOVE = "remove";
    private static final String ACT = "act";
    private static final String LOAD = "load";
    private static final String PUT_BACK = "put_back";
    private static final String MAKE_ROOM = "make_room";
    private static final String LEAVE = "leave";
    private static final String FILES_LINE = "files_line";
    private static final String KEYTAB = "keytab";

    private HohenheimRecordActionTools() {
    }

    /** @return every tool of this class, in the order an assistant is offered them */
    static @NonNull List<McpHostTool> declared() {
        McpHostTool pause = McpCodeTool.builder("address_pause", HohenheimTools.words("mcp_tool_site_pause"),
                HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_site_pause"))
            .optionalFlag(PAUSED, HohenheimTools.words("mcp_site_paused"))
            .route(SiteOperations.DISABLE, null, PAUSED, "true")
            .route(SiteOperations.ENABLE, null, PAUSED, "false")
            .build();
        McpHostTool media = McpCodeTool.builder("app_install_media_set",
                HohenheimTools.words("mcp_tool_app_install_media_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_app_install_media_set"))
            .argument(InstanceOperations.DRIVE_MEDIA.getName(), "install_media")
            .flag(REMOVE, HohenheimTools.words("mcp_install_media_remove"))
            .route(InstanceOperations.ATTACH_INSTALL_MEDIA, null, REMOVE, "false")
            .route(InstanceOperations.DETACH_INSTALL_MEDIA, null, REMOVE, "true")
            .build();
        McpHostTool webhook = McpCodeTool.builder("app_webhook_set", HohenheimTools.words("mcp_tool_app_webhook_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_app_webhook_set"))
            .route(InstanceOperations.CONNECT_WEBHOOK, HohenheimRecordActionTools::webhook)
            .build();
        McpHostTool deploys = McpCodeTool.builder("app_deploy_list", HohenheimTools.words("mcp_tool_app_deploy_list"),
                McpHostTool.Annotations.ofReadOnly())
            .code(HohenheimTools.words("mcp_code_app_deploy_list"))
            .route(InstanceLogOperations.LIST_DEPLOYS, HohenheimMcpAnswers::deploys)
            .build();
        // One app may reach another of its server by a name that survives every deploy; the same call again changes
        // its ports, remove takes it away.
        McpHostTool link = McpCodeTool.builder("app_link", HohenheimTools.words("mcp_tool_app_link"),
                HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_app_link"))
            .flag(REMOVE, HohenheimTools.words("mcp_app_link_remove"))
            .route(AppLinkOperations.LINK, HohenheimAppNetworkTools::linked, REMOVE, "false")
            .route(AppLinkOperations.UNLINK, HohenheimAppNetworkTools::unlinked, REMOVE, "true")
            .build();
        // A certificate of the app's server handed to it as two files in a folder of it; remove takes it back.
        McpHostTool certificate = McpCodeTool.builder("app_certificate",
                HohenheimTools.words("mcp_tool_app_certificate"), HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_app_certificate"))
            .flag(REMOVE, HohenheimTools.words("mcp_app_certificate_remove"))
            .route(CertificateHandOverOperations.HAND_OVER, HohenheimAppNetworkTools::handedOver, REMOVE, "false")
            .route(CertificateHandOverOperations.TAKE_BACK, HohenheimAppNetworkTools::takenBack, REMOVE, "true")
            .build();
        // A KDC app's two acts: a realm's database loaded from its dump, and a principal's keytab kept as its secret.
        McpHostTool kerberos = McpCodeTool.builder("app_kerberos", HohenheimTools.words("mcp_tool_app_kerberos"),
                HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_app_kerberos"))
            .choice(ACT, HohenheimTools.words("mcp_app_kerberos_act"), List.of(LOAD, KEYTAB), null)
            .route(KerberosKdcOperations.LOAD_DUMP, HohenheimRecordActionTools::loaded, ACT, LOAD)
            .route(KerberosKdcOperations.EXPORT_KEYTAB, HohenheimRecordActionTools::keytabKept, ACT, KEYTAB)
            .build();
        // The key of the computer that backs up into a place here: given, or ended for one that is lost or stolen.
        McpHostTool computerKey = McpCodeTool.builder("app_computer_key_set",
                HohenheimTools.words("mcp_tool_app_computer_key_set"), HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_app_computer_key_set"))
            .flag(REMOVE, HohenheimTools.words("mcp_computer_key_remove"))
            .route(InstanceOperations.CONNECT_COMPUTER, null, REMOVE, "false")
            .route(InstanceOperations.DISCONNECT_COMPUTER, null, REMOVE, "true")
            .build();
        McpHostTool computerLine = McpCodeTool.builder("app_computer_line_make",
                HohenheimTools.words("mcp_tool_app_computer_line_make"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_app_computer_key_set"))
            .route(InstanceOperations.MAKE_COMPUTER_LINE, (context, line) -> McpResponse.create().line(line))
            .build();
        // What a place's people do about what its computer, or a thief with it, removed.
        McpHostTool computerPlace = McpCodeTool.builder("app_computer_backups_care",
                HohenheimTools.words("mcp_tool_app_computer_backups_care"), HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_app_computer_key_set"))
            .choice(ACT, HohenheimTools.words("mcp_app_computer_backups_care_act"),
                List.of(PUT_BACK, MAKE_ROOM, LEAVE, FILES_LINE), null)
            .route(InstanceOperations.PUT_PLACE_BACK, null, ACT, PUT_BACK)
            .route(InstanceOperations.MAKE_PLACE_ROOM, null, ACT, MAKE_ROOM)
            .route(InstanceOperations.LEAVE_REMOVAL, null, ACT, LEAVE)
            .route(InstanceOperations.MAKE_FILES_LINE, (context, line) -> McpResponse.create().line(line), ACT, FILES_LINE)
            .build();
        return List.of(pause, media, webhook, link, deploys, certificate, kerberos, computerKey, computerLine,
            computerPlace);
    }

    /** @return the principals the loaded database holds, and whether the app took the dumped KDC's master key */
    private static @NonNull McpResponse loaded(@NonNull McpToolContext context,
                                               KerberosKdcOperations.@Nullable Loaded loaded) {
        AccessContext access = context.access();
        if (loaded == null) {
            return McpResponse.create().line(access.text(HohenheimMicrocopy.HOHENHEIM.of("kdc_loaded_nothing")));
        }
        McpResponse response = McpResponse.create()
            .line(access.text(HohenheimMicrocopy.HOHENHEIM.of("kdc_loaded")
                .withArg("count", loaded.principals().size())))
            .line(access.text(loaded.masterKey()
                ? HohenheimMicrocopy.HOHENHEIM.of("kdc_loaded_master_key").withArg("secret", KerberosKdc.STASH_VARIABLE)
                : HohenheimMicrocopy.HOHENHEIM.of("kdc_loaded_own_key")));
        if (loaded.before() != null) {
            response.line(access.text(HohenheimMicrocopy.HOHENHEIM.of("kdc_loaded_before")
                .withArg("dump", loaded.before())));
        }
        response.line(access.text(HohenheimMicrocopy.HOHENHEIM.of(loaded.dumpRemoved() ? "kdc_loaded_dump_removed"
            : "kdc_loaded_dump_left").withArg("path", loaded.dump())));
        return response.line(access.text(HohenheimMicrocopy.HOHENHEIM.of("kdc_loaded_principals")
            .withArg("names", String.join(", ", loaded.principals()))));
    }

    /** @return where the keytab is kept; never the keytab */
    private static @NonNull McpResponse keytabKept(@NonNull McpToolContext context,
                                                   KerberosKdcOperations.@Nullable KeytabKept kept) {
        AccessContext access = context.access();
        if (kept == null) {
            return McpResponse.create().line(access.text(HohenheimMicrocopy.HOHENHEIM.of("kdc_keytab_nothing")));
        }
        return McpResponse.create().line(access.text(HohenheimMicrocopy.HOHENHEIM.of("kdc_keytab_kept")
            .withArg("principal", kept.principal()).withArg("secret", kept.secret()).withArg("keys", kept.keys())
            .withArg("kvno", kept.kvno())));
    }

    /** @return whether the webhook was made at the provider or brought up to date there */
    private static @NonNull McpResponse webhook(@NonNull McpToolContext context, @Nullable Boolean created) {
        return McpResponse.create().line(Boolean.TRUE.equals(created) ? "webhook: created"
            : "webhook: brought up to date");
    }
}
