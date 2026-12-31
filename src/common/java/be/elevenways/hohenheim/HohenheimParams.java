package be.elevenways.hohenheim;

import be.elevenways.zenit.common.routing.ParameterDefinition;

/**
 * THE declared vocabulary of Hohenheim's query parameters: the prefill values a CMS
 * create form is opened with and the selection state a record subpage carries.
 *
 * AIDEV-NOTE: every one of these is addressable page STATE -- it belongs in a URL a
 * reader can bookmark and share. NOTIFICATIONS do not: the seven error/saved/restored/
 * imported/skipped/exit/output parameters that used to live here were deleted because
 * they put operator-facing text (and command output) into logged, shareable URLs. Use
 * {@code HohenheimFlash} for an outcome message and a session stash for page content.
 * A CMS route plus one of these is {@code CmsRoutes.x(...).with(PARAM, value)} --
 * never a concatenated {@code "?site_id=" + id}.
 */
public final class HohenheimParams {

    private HohenheimParams() {
    }

    /** Prefill for a create form whose record belongs to a project. */
    public static final ParameterDefinition<Integer> PROJECT_ID_PREFILL =
        ParameterDefinition.builder(Integer.class).name("project_id")
            .stringResolver(Integer::parseInt).build();

    /** Prefill for a create form whose record belongs to an environment. */
    public static final ParameterDefinition<Integer> ENVIRONMENT_ID_PREFILL =
        ParameterDefinition.builder(Integer.class).name("environment_id")
            .stringResolver(Integer::parseInt).build();

    /** Prefill for a create form whose record belongs to a site. */
    public static final ParameterDefinition<Integer> SITE_ID_PREFILL =
        ParameterDefinition.builder(Integer.class).name("site_id")
            .stringResolver(Integer::parseInt).build();

    /** Prefill for a create form whose record belongs to an instance. */
    public static final ParameterDefinition<Integer> INSTANCE_ID_PREFILL =
        ParameterDefinition.builder(Integer.class).name("instance_id")
            .stringResolver(Integer::parseInt).build();

    /** Prefill for the site create form's upstream kind (the Expose action). */
    public static final ParameterDefinition<String> UPSTREAM_KIND_PREFILL =
        ParameterDefinition.builder(String.class).name("upstream_kind")
            .stringResolver(value -> value).build();

    /** Prefill for a create form whose record belongs to a DNS zone. */
    public static final ParameterDefinition<Integer> ZONE_ID_PREFILL =
        ParameterDefinition.builder(Integer.class).name("zone_id")
            .stringResolver(Integer::parseInt).build();

    /** Prefill for a create form whose record belongs to a stack. */
    public static final ParameterDefinition<Integer> STACK_ID_PREFILL =
        ParameterDefinition.builder(Integer.class).name("stack_id")
            .stringResolver(Integer::parseInt).build();

    /** Prefill for a create form whose record belongs to a stack service. */
    public static final ParameterDefinition<Integer> STACK_SERVICE_ID_PREFILL =
        ParameterDefinition.builder(Integer.class).name("stack_service_id")
            .stringResolver(Integer::parseInt).build();

    /** Prefill for the record-schedule create form (the scheduled record's own id). */
    public static final ParameterDefinition<Integer> RECORD_ID_PREFILL =
        ParameterDefinition.builder(Integer.class).name("record_id")
            .stringResolver(Integer::parseInt).build();

    /** Prefill for the instance-device create form: {@code disk} or {@code nic}. */
    public static final ParameterDefinition<String> DEVICE_TYPE_PREFILL =
        ParameterDefinition.builder(String.class).name("type")
            .stringResolver(value -> value).build();

    /** The instance template the create-from-template page is opened for. */
    public static final ParameterDefinition<Integer> FROM_TEMPLATE_TEMPLATE =
        ParameterDefinition.builder(Integer.class).name("template")
            .stringResolver(Integer::parseInt).build();

    /**
     * {@link #FROM_TEMPLATE_TEMPLATE} as Put something online's template action selects its subject: this server's
     * template id, or a linked server's template by the key this server keeps it under ({@code <server>-<id>}).
     */
    public static final ParameterDefinition<String> FROM_TEMPLATE_KEY =
        ParameterDefinition.builder(String.class).name(FROM_TEMPLATE_TEMPLATE.getName())
            .stringResolver(value -> value).build();

    /**
     * The kind "Put something online" opens when it is no template: an upstream kind on that page, an instance kind as
     * the instance create form's prefill.
     */
    public static final ParameterDefinition<String> PUT_ONLINE_KIND =
        ParameterDefinition.builder(String.class).name("kind")
            .stringResolver(value -> value).build();

    /** The instance kind "Put something online" opens from its own settings: an operator's Git app or container. */
    public static final ParameterDefinition<String> PUT_ONLINE_WORKLOAD =
        ParameterDefinition.builder(String.class).name("workload")
            .stringResolver(value -> value).build();

    /**
     * How that instance kind is reached once online ({@code PutOnlineReach.token()}), when the chooser offers it more
     * than one way; absent, the kind's own card's way.
     */
    public static final ParameterDefinition<String> PUT_ONLINE_REACH =
        ParameterDefinition.builder(String.class).name("reach")
            .stringResolver(value -> value).build();

    /** The application a preview create form opens for: the Deploys tab's "Preview a branch". */
    public static final ParameterDefinition<Integer> PREVIEW_APPLICATION =
        ParameterDefinition.builder(Integer.class).name("application")
            .stringResolver(Integer::valueOf).build();

    /** The card "Put something online" was asked to open: a value the chooser itself drew. */
    public static final ParameterDefinition<String> PUT_ONLINE_CHOICE =
        ParameterDefinition.builder(String.class).name("choice")
            .stringResolver(value -> value).build();

    /** The directory the instance Files tab browses. */
    public static final ParameterDefinition<String> FILES_PATH =
        ParameterDefinition.builder(String.class).name("path")
            .stringResolver(value -> value).build();

    /** The backup of an app its Backups tab browses (BackupFilesTab.UnderApp). */
    public static final ParameterDefinition<Integer> BROWSED_BACKUP =
        ParameterDefinition.builder(Integer.class).name("backup")
            .stringResolver(Integer::parseInt).build();

    /** The file the instance Files tab opens in its inline editor. */
    public static final ParameterDefinition<String> FILES_EDIT =
        ParameterDefinition.builder(String.class).name("edit")
            .stringResolver(value -> value).build();

    /** The stored log entry a console / processes tab renders inline. */
    public static final ParameterDefinition<Integer> SELECTED_LOG =
        ParameterDefinition.builder(Integer.class).name("log")
            .stringResolver(Integer::parseInt).build();

    /** The remote DNS record the secondary-zone editor opens ({@code new} for a fresh one). */
    public static final ParameterDefinition<String> REMOTE_RECORD =
        ParameterDefinition.builder(String.class).name("record")
            .stringResolver(value -> value).build();

    /** The span a traffic screen shows: {@code hour}, {@code day}, {@code week} or {@code month}. */
    public static final ParameterDefinition<String> TRAFFIC_PERIOD =
        ParameterDefinition.builder(String.class).name("period")
            .stringResolver(value -> value).build();

    /** Where a traffic screen's span ends, office time to the minute ({@code 2026-11-25T14:40}); absent, now. */
    public static final ParameterDefinition<String> TRAFFIC_UNTIL =
        ParameterDefinition.builder(String.class).name("until")
            .stringResolver(value -> value).build();

    /** The number a server's Speed tab charts: a family key of the measuring program ({@code one-core}, ...). */
    public static final ParameterDefinition<String> SPEED_NUMBER =
        ParameterDefinition.builder(String.class).name("number")
            .stringResolver(value -> value).build();

    /** Present on the server's Traffic report: the span's steps as a file instead of the page. */
    public static final ParameterDefinition<String> TRAFFIC_DOWNLOAD =
        ParameterDefinition.builder(String.class).name("download")
            .stringResolver(value -> value).build();

    /** The fan connector a server's page opens the row of, and a press of its choice sets (board FO187). */
    public static final ParameterDefinition<String> FAN =
        ParameterDefinition.builder(String.class).name("fan")
            .stringResolver(value -> value).build();

    /** What the fan of {@link #FAN} cools, as server_set's {@code fans} names it: picked on opening, set on a press. */
    public static final ParameterDefinition<String> FAN_COOLS =
        ParameterDefinition.builder(String.class).name("cools")
            .stringResolver(value -> value).build();

    /** The row of a server's temperatures its page opens: {@code processor}, the row of its boost (board FO187). */
    public static final ParameterDefinition<String> HEAT =
        ParameterDefinition.builder(String.class).name("heat")
            .stringResolver(value -> value).build();

    /** The processor's boost as server_set's {@code processor_boost} names it: picked on opening, set on a press. */
    public static final ParameterDefinition<String> BOOST =
        ParameterDefinition.builder(String.class).name("boost")
            .stringResolver(value -> value).build();

    /** The serial of the drive a press of a server's page takes out of use or puts back (board FO187). */
    public static final ParameterDefinition<String> DRIVE =
        ParameterDefinition.builder(String.class).name("drive")
            .stringResolver(value -> value).build();

    /** What a press does with the drive of {@link #DRIVE}, as server_set's {@code drives} names it. */
    public static final ParameterDefinition<String> DRIVE_USE =
        ParameterDefinition.builder(String.class).name("use")
            .stringResolver(value -> value).build();

    /** The PCI address of the graphics card whose row a server's page opens, and whose speed a press sets. */
    public static final ParameterDefinition<String> CARD =
        ParameterDefinition.builder(String.class).name("card")
            .stringResolver(value -> value).build();

    /** A card's speed as server_set's {@code graphics_speed} names it: picked on opening, set on a press. */
    public static final ParameterDefinition<String> SPEED =
        ParameterDefinition.builder(String.class).name("speed")
            .stringResolver(value -> value).build();

    /** On the page of a place for backups: ask a new computer's key though it has one. */
    public static final ParameterDefinition<String> CONNECT = ParameterDefinition.builder(String.class)
        .name("connect")
        .stringResolver(value -> value)
        .build();

    /** On the page of a place for backups: open how its files are got back, a new word at each press. */
    public static final ParameterDefinition<String> FILES_BACK = ParameterDefinition.builder(String.class)
        .name("files_back")
        .stringResolver(value -> value)
        .build();
}
