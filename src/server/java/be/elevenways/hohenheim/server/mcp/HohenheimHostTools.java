package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.ProjectAllowancePart;
import be.elevenways.hohenheim.model.EnvironmentModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceQuotaModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.server.cms.DynamicDnsNameParts;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.model.StackServiceModel;
import be.elevenways.hohenheim.server.cms.HostMediaOperations;
import be.elevenways.hohenheim.server.cms.HostParts;
import be.elevenways.hohenheim.server.cms.LinkedServerParts;
import be.elevenways.hohenheim.server.cms.ProjectAddressParts;
import be.elevenways.hohenheim.server.cms.ProjectMembershipParts;
import be.elevenways.hohenheim.server.cms.HostingRecordWrites;
import be.elevenways.hohenheim.server.cms.ProjectAllowanceParts;
import be.elevenways.hohenheim.server.cms.ServerScreenActions;
import be.elevenways.hohenheim.server.cms.SpeedOperations;
import be.elevenways.hohenheim.server.cms.SpeedParts;
import be.elevenways.hohenheim.server.cms.StackOperations;
import be.elevenways.hohenheim.server.cms.SystemOperations;
import be.elevenways.hohenheim.server.host.pool.DiskPoolVerbs;
import be.elevenways.hohenheim.server.host.pool.DiskPoolTypes;
import be.elevenways.hohenheim.server.host.pool.JoinedPoolReadings;
import be.elevenways.hohenheim.server.host.pool.SystemMirrorHalf;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpResponse;
import be.elevenways.zenit.ai.server.mcp.host.McpToolContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.MAX_ADDRESSES;
import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.SERVER;
import static be.elevenways.hohenheim.server.mcp.ToolArgumentWord.SERVERS;

/**
 * Hohenheim's hand-declared tools over servers and stacks: a server's admission, trust, client key and leftovers, its
 * install media, the image cleanup and a stack's volume purge, each over the operations the panel runs;
 * {@link HohenheimTools} offers them beside its own.
 *
 * AIDEV-NOTE: declarations only, as in HohenheimTools: a gate, a check or a writer of a tool here is its operation's.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
final class HohenheimHostTools {

    private static final String STATE = "state";
    private static final String ADMITTED = "admitted";
    private static final String PAUSED = "paused";
    private static final String MOVE_APPS_OFF = "move_apps_off";
    private static final String KIND = "kind";
    private static final String SSH = "ssh";
    private static final String INCUS = "incus";
    private static final String REMOVE = "remove";
    private static final String RENAME = "rename";
    /** The flag taking what is at an area's root now as its data. */
    private static final String ACCEPT_DATA = "accept_data";
    private static final String NEW_STORAGE = "new_storage";
    private static final String PREVIEW = "preview";
    private static final String ACTION = "action";
    private static final String MAKE = DiskPoolVerbs.MAKE.token();
    private static final String REPLACE = DiskPoolVerbs.REPLACE.token();
    private static final String TAKE_APART = DiskPoolVerbs.TAKE_APART.token();
    private static final String ADD = "add";
    private static final String CHANGE = "change";
    private static final String PART = "part";
    private static final String USUAL = "usual";
    private static final String HOURS = "hours";
    private static final String CLEAR = "clear";
    private static final String RESERVE = DiskPoolVerbs.RESERVE.token();
    private static final String MEASURE = "measure";
    private static final String STOP = "stop";
    private static final String WEEKLY = "weekly";
    private static final String WEEKLY_CLEAR = "weekly_clear";
    private static final String ADD_COMPUTER = "add_computer";
    private static final String REMOVE_COMPUTER = "remove_computer";
    private static final String CHECK = "check";
    private static final String INSTALL = "install";
    private static final String REPAIR = "repair";
    private static final String RESTORE_DATABASE = "restore_database";
    private static final String NIGHTLY = "nightly";

    private HohenheimHostTools() {
    }

    /** @return every tool of this class, in the order an assistant is offered them */
    static @NonNull List<McpHostTool> declared() {
        McpHostTool hostSet = McpCodeTool.builder("server_set", HohenheimTools.words("mcp_tool_host_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host_set"))
            .creates(HostingRecordWrites.HOSTS.create(), null, HostModel.NAME.getInputName(),
                HohenheimTools.words("host_thing"))
            .route(HostingRecordWrites.HOSTS.change(), HohenheimMcpAnswers::changed)
            .build();
        // admitted checks a server and admits a waiting one; on a paused server it ends the pause (its own step).
        McpHostTool admission = McpCodeTool.builder("server_admission_set",
                HohenheimTools.words("mcp_tool_host_admission_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .choice(STATE, HohenheimTools.words("mcp_host_state"), List.of(ADMITTED, PAUSED), null)
            .flag(MOVE_APPS_OFF, HohenheimTools.words("mcp_move_apps_off"))
            .route(HostParts.CHECK, HohenheimMcpAnswers::said, STATE, ADMITTED, MOVE_APPS_OFF, "false")
            .routeByState(HostParts.RESUME, HohenheimMcpAnswers::said, STATE, ADMITTED, MOVE_APPS_OFF, "false")
            .route(HostParts.PAUSE, HohenheimMcpAnswers::said, STATE, PAUSED, MOVE_APPS_OFF, "false")
            .route(HostParts.MOVE_APPS_OFF, HohenheimMcpAnswers::said, STATE, PAUSED, MOVE_APPS_OFF, "true")
            .build();
        McpHostTool trust = McpCodeTool.builder("server_trust", HohenheimTools.words("mcp_tool_host_trust"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .choice(KIND, HohenheimTools.words("mcp_trust_kind"), List.of(SSH, INCUS), null)
            .route(HostParts.TRUST_SSH, HohenheimMcpAnswers::said, KIND, SSH)
            .route(HostParts.TRUST_INCUS, HohenheimMcpAnswers::said, KIND, INCUS)
            .build();
        McpHostTool keyReset = McpCodeTool.builder("server_client_key_reset",
                HohenheimTools.words("mcp_tool_host_client_key_reset"), HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_host"))
            .choice(KIND, HohenheimTools.words("mcp_client_key_kind"), List.of(SSH, INCUS), null)
            .route(HostParts.NEW_SSH_KEY, HohenheimMcpAnswers::said, KIND, SSH)
            .route(HostParts.NEW_INCUS_CERT, HohenheimMcpAnswers::said, KIND, INCUS)
            .build();
        // A server's storage areas: a mount point registered under a name, an area renamed, or an empty one given up;
        // its read lists them, and volume_move moves a folder between them.
        McpHostTool areaSet = McpCodeTool.builder("server_area_set", HohenheimTools.words("mcp_tool_host_area_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .flag(REMOVE, HohenheimTools.words("mcp_remove_area"))
            .flag(RENAME, HohenheimTools.words("mcp_rename_area"))
            .flag(ACCEPT_DATA, HohenheimTools.words("mcp_accept_area_data"))
            .flag(NEW_STORAGE, HohenheimTools.words("mcp_accept_new_storage"))
            .route(HostParts.REGISTER_AREA, HohenheimMcpAnswers::said, REMOVE, "false", RENAME, "false",
                ACCEPT_DATA, "false", NEW_STORAGE, "false")
            .route(HostParts.RENAME_AREA, HohenheimMcpAnswers::said, REMOVE, "false", RENAME, "true",
                ACCEPT_DATA, "false", NEW_STORAGE, "false")
            .route(HostParts.UNREGISTER_AREA, HohenheimMcpAnswers::said, REMOVE, "true", RENAME, "false",
                ACCEPT_DATA, "false", NEW_STORAGE, "false")
            .route(HostParts.ACCEPT_AREA_DATA, HohenheimMcpAnswers::said, REMOVE, "false", RENAME, "false",
                ACCEPT_DATA, "true", NEW_STORAGE, "false")
            .route(HostParts.ACCEPT_NEW_STORAGE, HohenheimMcpAnswers::said, REMOVE, "false", RENAME, "false",
                ACCEPT_DATA, "false", NEW_STORAGE, "true")
            .build();
        // A server's Kerberos for the NFS folders of other machines it mounts: realm, domain, KDCs and host keytab.
        McpHostTool kerberosSet = McpCodeTool.builder("server_kerberos_set",
                HohenheimTools.words("mcp_tool_host_kerberos_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .route(HostParts.SET_KERBEROS, HohenheimMcpAnswers::said)
            .build();
        // A server's disk pools: a pool made from its drives and a name (of type, by default the default type), a drive
        // of one replaced, drives added, its spare reserve switched (reserve true or false), a closed pool opened
        // without a drive that is away (open_without: drive, and its label typed again under label), one drive's check
        // started now or stopped (check, stop_check: drive), or one taken apart (its name typed again under typed);
        // with preview true only judged and its plan answered, nothing touched; the server's read lists the pools with
        // their types, drives, checks and folders. The actions are DiskPoolVerbs'; a pool's type says which it offers.
        McpHostTool poolSet = McpCodeTool.builder("server_pool_set", HohenheimTools.words("mcp_tool_host_pool_set")
                .withArg("types", DiskPoolTypes.known()),
                HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_host"))
            .choice(ACTION, HohenheimTools.words("mcp_pool_action"), List.of(MAKE, REPLACE, DiskPoolVerbs.ADD.token(),
                TAKE_APART, RESERVE, DiskPoolVerbs.OPEN_WITHOUT.token(), DiskPoolVerbs.CHECK.token(),
                DiskPoolVerbs.STOP_CHECK.token(), SystemMirrorHalf.ACTION, JoinedPoolReadings.ACTION), MAKE)
            .flag(PREVIEW, HohenheimTools.words("mcp_pool_preview"))
            .route(HostParts.PREVIEW_POOL, HohenheimMcpAnswers::said, ACTION, MAKE, PREVIEW, "true")
            .route(HostParts.MAKE_POOL, null, ACTION, MAKE, PREVIEW, "false")
            .route(HostParts.PREVIEW_REPLACE_POOL_DRIVE, HohenheimMcpAnswers::said, ACTION, REPLACE, PREVIEW, "true")
            .route(HostParts.REPLACE_POOL_DRIVE, null, ACTION, REPLACE, PREVIEW, "false")
            .route(HostParts.TAKE_APART_POOL, null, ACTION, TAKE_APART, PREVIEW, "false")
            .route(HostParts.PREVIEW_ADD_POOL_DRIVES, HohenheimMcpAnswers::said, ACTION, DiskPoolVerbs.ADD.token(),
                PREVIEW, "true")
            .route(HostParts.ADD_POOL_DRIVES, null, ACTION, DiskPoolVerbs.ADD.token(), PREVIEW, "false")
            .route(HostParts.PREVIEW_POOL_RESERVE, HohenheimMcpAnswers::said, ACTION, RESERVE, PREVIEW, "true")
            .route(HostParts.SET_POOL_RESERVE, HohenheimMcpAnswers::said, ACTION, RESERVE, PREVIEW, "false")
            .route(HostParts.PREVIEW_OPEN_POOL_WITHOUT, HohenheimMcpAnswers::said, ACTION,
                DiskPoolVerbs.OPEN_WITHOUT.token(), PREVIEW, "true")
            .route(HostParts.OPEN_POOL_WITHOUT, HohenheimMcpAnswers::said, ACTION, DiskPoolVerbs.OPEN_WITHOUT.token(),
                PREVIEW, "false")
            .route(HostParts.CHECK_POOL_DRIVE, HohenheimMcpAnswers::said, ACTION, DiskPoolVerbs.CHECK.token(),
                PREVIEW, "false")
            .route(HostParts.STOP_POOL_CHECK, HohenheimMcpAnswers::said, ACTION, DiskPoolVerbs.STOP_CHECK.token(),
                PREVIEW, "false")
            .route(HostParts.PREVIEW_MIRROR_HALF, HohenheimMcpAnswers::said, ACTION, SystemMirrorHalf.ACTION,
                PREVIEW, "true")
            .route(HostParts.GIVE_MIRROR_HALF, null, ACTION, SystemMirrorHalf.ACTION, PREVIEW, "false")
            .route(HostParts.READ_POOL_DRIVES, null, ACTION, JoinedPoolReadings.ACTION, PREVIEW, "false")
            .build();
        McpHostTool leftovers = McpCodeTool.builder("server_leftover_cleanup",
                HohenheimTools.words("mcp_tool_host_leftover_cleanup"), HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_incus_host"))
            .route(HostParts.CLEAN_LEFTOVERS, HohenheimMcpAnswers::said)
            .build();
        // Installs the programs a server's page says it lacks, through its privileged helper: the run answers at once,
        // as a backup's does; the server's read says afterwards what is still missing.
        McpHostTool programs = McpCodeTool.builder("server_programs_install",
                HohenheimTools.words("mcp_tool_host_programs_install"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .route(HostParts.INSTALL_MISSING_PROGRAMS, null)
            .build();
        McpHostTool images = McpCodeTool.single("image_cleanup", HohenheimTools.words("mcp_tool_image_cleanup"),
            HohenheimTools.destroys(), StackOperations.RECLAIM_IMAGES, HohenheimMcpAnswers::said);
        // One effect per tool: removing a medium destroys, a fetch only writes; the tool says destroy.
        McpHostTool media = McpCodeTool.builder("server_media_set", HohenheimTools.words("mcp_tool_host_media_set"),
                HohenheimTools.destroys())
            .subject(SERVER.word(), HohenheimTools.words("mcp_code_media_host"))
            .formerArgument(SERVER.former(), SERVER.word())
            .flag(REMOVE, HohenheimTools.words("mcp_remove_media"))
            .route(HostMediaOperations.FETCH, HohenheimMcpAnswers::said, REMOVE, "false")
            .route(HostMediaOperations.DELETE, HohenheimMcpAnswers::said, REMOVE, "true")
            .build();
        McpHostTool purge = McpCodeTool.builder("stack_volumes_purge",
                HohenheimTools.words("mcp_tool_stack_volumes_purge"), HohenheimTools.destroys())
            .code(HohenheimTools.words("mcp_code_stack_purge"))
            .route(StackOperations.PURGE_VOLUMES, HohenheimHostTools::purgeQueued)
            .build();
        McpHostTool projectSet = McpCodeTool.builder("project_set", HohenheimTools.words("mcp_tool_project_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_project_set"))
            .creates(HostingRecordWrites.PROJECTS.create(), null, ProjectModel.NAME.getInputName(),
                HohenheimTools.words("project_thing"))
            .route(HostingRecordWrites.PROJECTS.change(), HohenheimMcpAnswers::changed)
            .build();
        // A project's person has no code: the project's code and his address name him, his removal included.
        McpHostTool personSet = McpCodeTool.single("project_person_set",
            HohenheimTools.words("mcp_tool_project_person_set"), HohenheimTools.writes(), ProjectMembershipParts.SET,
            HohenheimMcpAnswers::said);
        // Who sees a linked server, which has no code either: its name in the Servers list names it.
        McpHostTool linkedPeopleSet = McpCodeTool.single("linked_server_people_set",
            HohenheimTools.words("mcp_tool_linked_server_people_set"), HohenheimTools.writes(),
            LinkedServerParts.SET_PEOPLE, HohenheimMcpAnswers::said);
        // A project's own address and the look its addresses show: the operator's acts on the project's page.
        McpHostTool addressSet = McpCodeTool.builder("project_address_set",
                HohenheimTools.words("mcp_tool_project_address_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_project"))
            .route(ProjectAddressParts.ADD, HohenheimMcpAnswers::changed)
            .build();
        McpHostTool lookSet = McpCodeTool.builder("project_look_set",
                HohenheimTools.words("mcp_tool_project_look_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_project"))
            .route(ProjectAddressParts.LOOK, HohenheimMcpAnswers::changed)
            .build();
        McpHostTool allowanceSet = McpCodeTool.builder("project_allowance_set",
                HohenheimTools.words("mcp_tool_project_allowance_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_project"))
            .argument(ProjectAllowancePart.HOSTS.token(), SERVERS.word())
            .formerArgument(SERVERS.former(), SERVERS.word())
            .argument(InstanceQuotaModel.MAX_SITES.getInputName(), MAX_ADDRESSES.word())
            .formerArgument(MAX_ADDRESSES.former(), MAX_ADDRESSES.word())
            .route(ProjectAllowanceParts.SET, HohenheimMcpAnswers::changed)
            .build();
        McpHostTool environmentSet = McpCodeTool.builder("environment_set",
                HohenheimTools.words("mcp_tool_environment_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_environment_set"))
            .creates(HostingRecordWrites.ENVIRONMENTS.create(), null, List.of(HostingRecordWrites.PROJECT,
                EnvironmentModel.NAME.getInputName()), HohenheimTools.words("environment_thing"))
            .route(HostingRecordWrites.ENVIRONMENTS.change(), HohenheimMcpAnswers::changed)
            .build();
        McpHostTool stackSet = McpCodeTool.builder("stack_set", HohenheimTools.words("mcp_tool_stack_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_stack_set"))
            .formerArgument(SERVER.former(), SERVER.word())
            .creates(HostingRecordWrites.STACKS.create(), null, StackModel.NAME.getInputName(),
                HohenheimTools.words("stack_thing"))
            .route(HostingRecordWrites.STACKS.change(), HohenheimMcpAnswers::changed)
            .build();
        McpHostTool serviceSet = McpCodeTool.builder("stack_service_set",
                HohenheimTools.words("mcp_tool_stack_service_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_stack_service_set"))
            .creates(HostingRecordWrites.SERVICES.create(), null, List.of(HostingRecordWrites.STACK,
                StackServiceModel.NAME.getInputName(), StackServiceModel.IMAGE.getInputName()),
                HohenheimTools.words("stack_service_thing"))
            .route(HostingRecordWrites.SERVICES.change(), HohenheimMcpAnswers::changed)
            .build();
        // A server's own screen (board FO166): a row of what it shows added, changed or removed by its place from 1;
        // the server's read lists the rows numbered. server_set's screen still makes it show exactly one thing, always.
        McpHostTool screenSet = McpCodeTool.builder("server_screen_set",
                HohenheimTools.words("mcp_tool_host_screen_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .choice(ACTION, HohenheimTools.words("mcp_screen_action"), List.of(ADD, CHANGE, REMOVE), ADD)
            .route(ServerScreenActions.ADD_ROW, HohenheimMcpAnswers::said, ACTION, ADD)
            .route(ServerScreenActions.CHANGE_ROW, HohenheimMcpAnswers::said, ACTION, CHANGE)
            .route(ServerScreenActions.REMOVE_ROW, HohenheimMcpAnswers::said, ACTION, REMOVE)
            .build();
        // Its brightness: the usual one set (a percent is required), cleared by the explicit action clear (Hohenheim
        // then leaves the backlight where it is; refused while hours stand), or hours with another one added, changed
        // or removed by their place from 1. Its own tool: an hour's days are always asked, a row's only for set hours.
        McpHostTool brightnessSet = McpCodeTool.builder("server_brightness_set",
                HohenheimTools.words("mcp_tool_host_brightness_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .choice(PART, HohenheimTools.words("mcp_screen_part"), List.of(USUAL, HOURS), USUAL)
            .choice(ACTION, HohenheimTools.words("mcp_screen_action"), List.of(ADD, CHANGE, REMOVE, CLEAR), CHANGE)
            .route(ServerScreenActions.SET_BRIGHTNESS, HohenheimMcpAnswers::said, PART, USUAL, ACTION, CHANGE)
            .route(ServerScreenActions.CLEAR_BRIGHTNESS, HohenheimMcpAnswers::said, PART, USUAL, ACTION, CLEAR)
            .route(ServerScreenActions.ADD_BRIGHTNESS_HOURS, HohenheimMcpAnswers::said, PART, HOURS, ACTION, ADD)
            .route(ServerScreenActions.CHANGE_BRIGHTNESS_HOURS, HohenheimMcpAnswers::said, PART, HOURS, ACTION,
                CHANGE)
            .route(ServerScreenActions.REMOVE_BRIGHTNESS_HOURS, HohenheimMcpAnswers::said, PART, HOURS, ACTION,
                REMOVE)
            .build();
        // How fast its machine is (board FO178): measure now (without_disk leaves the disk part out; the run answers
        // at once and its steps are the five numbers), stop the run going, or the weekly hour set by weekday and hour
        // of the office clock or cleared; a managed server's code is carried to it. Without a code: a computer's
        // result file added under a name (add_computer) or removed with its runs (remove_computer). The server's read
        // says its numbers, its weekly hour and its newest runs.
        McpHostTool speedSet = McpCodeTool.builder("server_speed_set",
                HohenheimTools.words("mcp_tool_host_speed_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .choice(ACTION, HohenheimTools.words("mcp_speed_action"), List.of(MEASURE, STOP, WEEKLY, WEEKLY_CLEAR,
                ADD_COMPUTER, REMOVE_COMPUTER), null)
            .route(SpeedOperations.MEASURE, null, ACTION, MEASURE)
            .route(SpeedOperations.STOP, HohenheimMcpAnswers::said, ACTION, STOP)
            .route(SpeedOperations.SET_WEEKLY, HohenheimMcpAnswers::said, ACTION, WEEKLY)
            .route(SpeedOperations.CLEAR_WEEKLY, HohenheimMcpAnswers::said, ACTION, WEEKLY_CLEAR)
            .routeWithoutRecord(SpeedParts.ADD, HohenheimMcpAnswers::said, ACTION, ADD_COMPUTER)
            .routeWithoutRecord(SpeedParts.REMOVE, HohenheimMcpAnswers::said, ACTION, REMOVE_COMPUTER)
            .build();
        // Every machine side by side (board FO178 screen 2), and two of them beside each other when named.
        McpHostTool speedRead = McpCodeTool.single("speed_read", HohenheimTools.words("mcp_tool_speed_read"),
            McpHostTool.Annotations.ofReadOnly(), SpeedParts.READ_ALL, HohenheimHostTools::sideBySide);
        // The updates of its operating system: look again, install (security, all or one package), repair, put the
        // package database's daily copy back, or the nightly switch with its hour; a managed server's code is carried
        // to it. The server's read says what waits; server_updates_read lists all of it, or rehearses an install.
        McpHostTool updatesSet = McpCodeTool.builder("server_updates_set",
                HohenheimTools.words("mcp_tool_host_updates_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .choice(ACTION, HohenheimTools.words("mcp_updates_action"), List.of(CHECK, INSTALL, REPAIR,
                RESTORE_DATABASE, NIGHTLY), null)
            .route(SystemOperations.CHECK, null, ACTION, CHECK)
            .route(SystemOperations.INSTALL, null, ACTION, INSTALL)
            .route(SystemOperations.REPAIR, null, ACTION, REPAIR)
            .route(SystemOperations.RESTORE_DATABASE, null, ACTION, RESTORE_DATABASE)
            .route(SystemOperations.SET_NIGHTLY, HohenheimMcpAnswers::said, ACTION, NIGHTLY)
            .build();
        McpHostTool updatesRead = McpCodeTool.builder("server_updates_read",
                HohenheimTools.words("mcp_tool_host_updates_read"), McpHostTool.Annotations.ofReadOnly())
            .code(HohenheimTools.words("mcp_code_host"))
            .route(SystemOperations.READ, HohenheimHostTools::sideBySide)
            .build();
        // The names a server keeps pointing at its own changing address (DN1): one named by hostname and record_type (A
        // or AAAA) set with how and where it reports (way, update_url, username, token), or removed; the server's read
        // says where each one stands. A name is reported at once when set or changed.
        McpHostTool dyndnsSet = McpCodeTool.builder("server_dyndns_set",
                HohenheimTools.words("mcp_tool_host_dyndns_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .route(DynamicDnsNameParts.WRITES.set(), HohenheimMcpAnswers::changed)
            .build();
        // One of the SSH keys that open an account there named, by its fingerprint; the server's read lists them.
        McpHostTool sshKeySet = McpCodeTool.builder("server_ssh_key_set",
                HohenheimTools.words("mcp_tool_server_ssh_key_set"), HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_host"))
            .route(SystemOperations.NAME_SSH_KEY, HohenheimMcpAnswers::said)
            .build();
        return List.of(hostSet, admission, trust, keyReset, areaSet, kerberosSet, poolSet, leftovers, programs, images,
            media, projectSet, personSet, linkedPeopleSet, addressSet, lookSet, allowanceSet, environmentSet, stackSet, serviceSet,
            purge, screenSet, brightnessSet, speedSet, speedRead, dyndnsSet, updatesSet, sshKeySet,
            updatesRead);
    }

    /** A read as it words itself, line by line. */
    private static @NonNull McpResponse sideBySide(@NonNull McpToolContext context, @Nullable String read) {
        McpResponse response = McpResponse.create();
        for (String line : (read == null ? "" : read).split("\n")) {
            response.line(line);
        }
        return response;
    }

    /** A purge is queued on the stack's worker; its history records it once it settled. */
    private static @NonNull McpResponse purgeQueued(@NonNull McpToolContext context, @Nullable Void none) {
        return McpResponse.create().line("volume purge queued; history of the stack shows it once it settled");
    }
}
