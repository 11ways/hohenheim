package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.instance.InstanceScheduleOperations;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.cms.AppPartWrites;
import be.elevenways.hohenheim.server.cms.DatabaseParts;
import be.elevenways.hohenheim.server.cms.ScheduleWrites;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpResponse;
import be.elevenways.zenit.ai.server.mcp.host.McpToolContext;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * Hohenheim's hand-declared tools over an app's parts beside its settings: its volumes, the config files written into
 * containers and its schedules, each over the operations the panel's forms and buttons run; {@link HohenheimTools}
 * offers them beside its own.
 *
 * AIDEV-NOTE: declarations only, as in HohenheimTools: a gate, a check or a writer of a tool here is its operation's.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
final class HohenheimAppPartTools {

    private static final String KEEP = "keep";
    private static final String UNDO = "undo";
    private static final String DROP_COPIES = "drop_copies";

    private HohenheimAppPartTools() {
    }

    /** @return every tool of this class, in the order an assistant is offered them */
    static @NonNull List<McpHostTool> declared() {
        McpHostTool volumeSet = McpCodeTool.builder("volume_set", HohenheimTools.words("mcp_tool_volume_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_volume_set"))
            .creates(AppPartWrites.VOLUMES.create(), null, List.of(AppPartWrites.OWNER,
                InstanceVolumeModel.NAME.getInputName(), InstanceVolumeModel.CONTAINER_PATH.getInputName()),
                HohenheimTools.words("volume_thing"))
            .route(AppPartWrites.VOLUMES.change(), HohenheimMcpAnswers::changed)
            .build();
        // A container app's named volumes move onto Hohenheim folders once; until then its deploy is refused, naming
        // this.
        McpHostTool volumeMove = McpCodeTool.builder("volume_move", HohenheimTools.words("mcp_tool_volume_move"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_volume_move"))
            .route(InstanceOperations.MOVE_VOLUMES, HohenheimAppPartTools::moved)
            // A database server's or a dedicated database's engine moves by that record's code: the engine's own app
            // code is no record its reader sees.
            .route(DatabaseParts.MOVE_ENGINE_VOLUMES, HohenheimAppPartTools::moved)
            .route(DatabaseParts.MOVE_DATABASE_VOLUMES, HohenheimAppPartTools::moved)
            // A folder (VO12) moves onto another storage area of its server, named by its root.
            .route(VolumeOperations.MOVE_AREA, HohenheimMcpAnswers::said)
            .build();
        // A folder inside a volume becomes a volume of its own; the volume it made is then kept or taken back.
        McpHostTool volumeSplit = McpCodeTool.builder("volume_split", HohenheimTools.words("mcp_tool_volume_split"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_volume_split"))
            .flag(KEEP, HohenheimTools.words("mcp_split_keep"))
            .flag(UNDO, HohenheimTools.words("mcp_split_undo"))
            .flag(DROP_COPIES, HohenheimTools.words("mcp_split_drop_copies"))
            .route(VolumeOperations.SPLIT, null, KEEP, "false", UNDO, "false", DROP_COPIES, "false")
            .route(VolumeOperations.KEEP_SPLIT, null, KEEP, "true", UNDO, "false", DROP_COPIES, "false")
            .route(VolumeOperations.UNDO_SPLIT, null, KEEP, "false", UNDO, "true", DROP_COPIES, "false")
            .route(VolumeOperations.DROP_SPLIT_COPIES, null, KEEP, "false", UNDO, "false", DROP_COPIES, "true")
            .build();
        // A config file has no code: its owner's code (an app, a template or a stack service) and its path name it.
        McpHostTool configFileSet = McpCodeTool.builder("config_file_set",
                HohenheimTools.words("mcp_tool_config_file_set"), HohenheimTools.writes())
            .subject(AppPartWrites.OWNER, HohenheimTools.words("mcp_code_config_file_owner"))
            .route(AppPartWrites.APP_FILES.set(), HohenheimMcpAnswers::changed)
            .route(AppPartWrites.TEMPLATE_FILES.set(), HohenheimMcpAnswers::changed)
            .route(AppPartWrites.STACK_FILES.set(), HohenheimMcpAnswers::changed)
            .build();
        McpHostTool scheduleSet = McpCodeTool.builder("schedule_set", HohenheimTools.words("mcp_tool_schedule_set"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_schedule_set"))
            // A schedule needs its app and when it fires, a cron or a run_at: the schedule's own save asks for either.
            .creates(ScheduleWrites.SCHEDULES.create(), null, List.of(ScheduleWrites.APP),
                HohenheimTools.words("schedule_thing"))
            .route(ScheduleWrites.SCHEDULES.change(), HohenheimMcpAnswers::changed)
            .build();
        // A chain with a long exec step outlasts a call: its run's code answers at once, followed with run_read.
        McpHostTool scheduleRun = McpCodeTool.builder("schedule_run", HohenheimTools.words("mcp_tool_schedule_run"),
                HohenheimTools.writes())
            .code(HohenheimTools.words("mcp_code_schedule_run"))
            .route(InstanceScheduleOperations.RUN_SCHEDULE, null)
            .build();
        return List.of(volumeSet, volumeMove, volumeSplit, configFileSet, scheduleSet, scheduleRun);
    }

    /**
     * What a volume move carried: the volumes, then the entries and bytes it checked in their folders, and once that
     * the build before the folders cannot serve the app any more (R14: its rollback serves it empty).
     */
    private static @NonNull McpResponse moved(@NonNull McpToolContext context,
                                              InstanceOperations.@Nullable VolumesMoved moved) {
        // Its size through the framework's one bytes wording, never a count of bytes spelled by hand (R17 P8).
        return moved == null ? McpResponse.create().line("nothing moved")
            : McpResponse.create().line(context.access().text(HohenheimMicrocopy.INSTANCE.of("volumes_moved_answer")
                    .withArg("volumes", String.join(", ", moved.volumes())).withArg("entries", moved.entries())
                    .withArg("bytes", moved.bytes())))
                .line(context.access().text(HohenheimMicrocopy.INSTANCE.of("volumes_moved_no_way_back")));
    }
}
