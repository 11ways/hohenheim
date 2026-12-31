package be.elevenways.hohenheim.server.backup.computers;

import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.hohenheim.instance.ComputerPresence;
import be.elevenways.hohenheim.instance.ComputerScope;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.app.PutOnlineGroup;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.backup.borg.BorgPlaceServe;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.KindListFact;
import be.elevenways.hohenheim.server.runtime.InstanceRuntime;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NothingRuntime;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.validator.Range;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A place one other computer backs up into: a folder with a size limit, and nothing that runs.
 *
 * AIDEV-NOTE: the size limit is Borg's own, given to it at every connection, on every kind of storage area: no quota
 * is set on the folder, which Borg would run into in the middle of a write instead of ending in words.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ComputerBackupsKind implements InstanceKindHandler {

    public static final Identifier ID = HohenheimIds.id("computer_backups");

    /** The one folder of a place. */
    public static final String FOLDER = "backups";

    public static final Schema SETTINGS_SCHEMA = new Schema();

    /** The most the computer's backups may take, in GB. */
    public static final IntegerField SIZE_LIMIT_GB = SETTINGS_SCHEMA.addField(
        IntegerField.builder().name("size_limit_gb").required().validator(Range.of(1, 100_000)).defaultValue(250)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("size_limit_gb"))
            .help(HohenheimMicrocopy.HELP.of("size_limit_gb"))
            .build());

    /** How often the computer is on ({@link ComputerPresence}). */
    public static final EnumField PRESENCE = SETTINGS_SCHEMA.addField(
        EnumField.builder("presence")
            .value(ComputerPresence.OFTEN_OFF.token(), "Often off", ComputerPresence.OFTEN_OFF.label())
            .value(ComputerPresence.USUALLY_ON.token(), "Usually on", ComputerPresence.USUALLY_ON.label())
            .defaultValue(ComputerPresence.OFTEN_OFF.token())
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("presence"))
            .help(HohenheimMicrocopy.COMPUTER_BACKUPS.of("presence_help")
                .withArg("off", ComputerPresence.OFTEN_OFF.silentDays())
                .withArg("on", ComputerPresence.USUALLY_ON.silentDays()))
            .build());

    /** What of the computer is backed up ({@link ComputerScope}); its program is told when it is connected. */
    public static final EnumField SCOPE = SETTINGS_SCHEMA.addField(
        EnumField.builder("scope")
            .value(ComputerScope.HOME.token(), "The home folder", ComputerScope.HOME.label())
            .value(ComputerScope.WHOLE.token(), "The whole computer", ComputerScope.WHOLE.label())
            .value(ComputerScope.FOLDERS.token(), "These folders", ComputerScope.FOLDERS.label())
            .defaultValue(ComputerScope.HOME.token())
            .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("scope"))
            .help(HohenheimMicrocopy.COMPUTER_BACKUPS.of("scope_help"))
            .build());

    /** The folders of {@link ComputerScope#FOLDERS}, a line each. */
    public static final TextField FOLDERS = SETTINGS_SCHEMA.addField(TextField.builder().name("folders")
        .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("folders"))
        .help(HohenheimMicrocopy.COMPUTER_BACKUPS.of("folders_help"))
        .build());

    /** How many backups its computer keeps, by the day, the week and the month: the newest of each. */
    public static final IntegerField KEEP_DAILY = kept("keep_daily", 7);
    public static final IntegerField KEEP_WEEKLY = kept("keep_weekly", 4);
    public static final IntegerField KEEP_MONTHLY = kept("keep_monthly", 6);

    private static @NonNull IntegerField kept(@NonNull String name, int proposed) {
        return SETTINGS_SCHEMA.addField(IntegerField.builder().name(name).validator(Range.of(0, 400))
            .defaultValue(proposed).label(HohenheimMicrocopy.COMPUTER_BACKUPS.of(name))
            .help(HohenheimMicrocopy.COMPUTER_BACKUPS.of("keep_help")).build());
    }

    /** @return how many of one of these its computer keeps */
    static int kept(@NonNull Map<String, Object> settings, @NonNull IntegerField field) {
        Integer given = RawValues.parsedInt(settings.get(field.getName()));
        return given == null || given < 0 ? field.getDefaultValue() : given;
    }

    /** Refuses keep rules that keep nothing: a computer would then remove every backup it has. */
    public static void requireKept(@NonNull Map<String, Object> settings) {
        if (kept(settings, KEEP_DAILY) + kept(settings, KEEP_WEEKLY) + kept(settings, KEEP_MONTHLY) == 0) {
            throw Violations.ofField(KEEP_DAILY.getName(), 0, HohenheimMicrocopy.VIOLATIONS.of("computer_keeps_nothing"));
        }
    }

    /** What the list of computers shows of each beside what every app has (board FO304). */
    static final KindListFact LAST_BACKUP = KindListFact.of(DateTimeField.builder().name("last_backup")
        .label(HohenheimMicrocopy.COMPUTER_BACKUPS.of("last_backup")).build());
    static final KindListFact SIZE = KindListFact.worded("backups_size", HohenheimMicrocopy.COMPUTER_BACKUPS.of("size"));

    /** @return how often the computer of these settings is on; one nobody answered it for is taken for a laptop */
    static @NonNull ComputerPresence presence(@NonNull Map<String, Object> settings) {
        ComputerPresence given = ComputerPresence.ofToken(RawValues.trimmed(settings.get(PRESENCE.getName())));
        return given == null ? ComputerPresence.OFTEN_OFF : given;
    }

    /** @return what of the computer is backed up; the home folder where nobody said */
    static @NonNull ComputerScope scope(@NonNull Map<String, Object> settings) {
        ComputerScope given = ComputerScope.ofToken(RawValues.trimmed(settings.get(SCOPE.getName())));
        return given == null ? ComputerScope.HOME : given;
    }

    /** @return the folders somebody typed, none of them blank */
    static @NonNull List<String> folders(@NonNull Map<String, Object> settings) {
        String typed = RawValues.trimmed(settings.get(FOLDERS.getName()));
        return typed == null ? List.of() : typed.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
    }

    /** Refuses folders a computer could not find: each stands whole, from its root or from the home folder. */
    public static void requireFolders(@NonNull Map<String, Object> settings) {
        if (scope(settings) != ComputerScope.FOLDERS) {
            return;
        }
        List<String> folders = folders(settings);
        if (folders.isEmpty() || !folders.stream().allMatch(folder -> folder.startsWith("/") || folder.startsWith("~/"))) {
            throw Violations.ofField(FOLDERS.getName(), settings.get(FOLDERS.getName()),
                HohenheimMicrocopy.VIOLATIONS.of("computer_folders"));
        }
    }

    /** @return the limit these settings give a place, in MB */
    public static long limitMb(@NonNull Map<String, Object> settings) {
        Integer limit = RawValues.parsedInt(settings.get(SIZE_LIMIT_GB.getName()));
        return (limit == null || limit < 1 ? SIZE_LIMIT_GB.getDefaultValue() : limit) * 1000L;
    }

    /** @return whether the app is such a place */
    public static boolean isPlace(@NonNull Row instance) {
        return ID.toString().equals(String.valueOf((Object) instance.get(InstanceModel.KIND)));
    }

    @Override public @NonNull Identifier typeId() { return ID; }

    @Override public @NonNull NamedVolumes namedVolumes() { return NamedVolumes.NONE; }

    @Override public @NonNull String getDisplayName() { return "Backups of a computer"; }

    @Override public Icon getIcon() { return Icon.of("laptop"); }

    @Override public PutOnlineGroup putOnlineGroup() { return PutOnlineGroup.BACKUPS; }

    @Override public BadgeColor color() { return ColorHue.INDIGO; }

    @Override public Schema getSchema() { return SETTINGS_SCHEMA; }

    @Override public boolean runsNothing() { return true; }

    @Override public @Nullable Microcopy leadNote(@NonNull Row place) {
        return ComputerBackups.notConnected(place.get(InstanceModel.ID));
    }

    @Override public @NonNull List<KindListFact> listFacts() { return List.of(LAST_BACKUP, SIZE); }

    @Override public @NonNull Map<Integer, Map<String, Object>> listValues(@NonNull Collection<Integer> places) {
        return ComputerBackups.listValues(places);
    }

    @Override public @NonNull List<RecordReadLines.Line> readLines(@NonNull Row place, @NonNull AccessContext access) {
        return ComputerBackups.readLines(place, access);
    }

    @Override public int defaultFootprintMb(@NonNull Map<String, Object> settings) { return 0; }

    @Override public boolean allowsBlankImage(@NonNull Map<String, Object> settings) { return true; }

    @Override public @NonNull Class<? extends InstanceRuntime> driverOn(@NonNull String hostRuntime) {
        return NothingRuntime.class;
    }

    /** Borg runs in Hohenheim's helper container, so the server that holds the folder has Docker. */
    @Override public @NonNull Set<String> supportedRuntimes() { return Set.of(HostModel.RUNTIME_DOCKER); }

    @Override public @NonNull InstanceRuntime runtimeFor(@NonNull String serverName) {
        return new NothingRuntime(new NothingRuntime.Release() {
            @Override
            public void takeAgain(int instanceId) {
                BorgPlaceServe.takeAgain(instanceId);
            }

            @Override
            public void release(int instanceId) throws IOException {
                BorgPlaceServe.release(instanceId, serverName);
            }
        }, () -> BorgPlaceServe.requireAnswers(serverName));
    }

    @Override
    public @NonNull InstanceSpec specFor(int instanceId, @NonNull Map<String, Object> settings) {
        return InstanceSpec.builder(ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId), "",
            ResourceLimits.none(), ContainerHardening.SERVICE,
            OwnerLabels.of(InstanceModel.MODEL_ID, instanceId)).build();
    }

    /** Refuses a server nobody switched on for this, and one whose storage keeps no folders of its apps. */
    @Override
    public void requirePlaceableOn(@NonNull String serverName, @NonNull Map<String, Object> settings,
                                   boolean declaresVolumes) {
        Row server = Models.get(HostModel.class).findByName(serverName);
        if (server == null || !ComputerBackups.taken(server)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("computer_backups_server_off")
                .withArg("server", server == null ? serverName : HostModel.labelOf(server.get(HostModel.ID))));
        }
        VolumeBackends.requireQuotaCapableHost(serverName, this.getLabel());
    }

    /**
     * Makes the place's folder at its first start. One that was declared before is never made again here: a folder
     * that went missing holds somebody's backups, and an empty one in its place would hide that.
     */
    @Override
    public @NonNull Map<String, String> prepareForDeploy(int instanceId, @NonNull String serverName,
                                                         @NonNull Map<String, Object> settings) {
        if (!InstanceVolumes.declaresAny(instanceId)) {
            Row server = Models.get(HostModel.class).findByName(serverName);
            StorageAreas.Area area = ComputerBackups.roomFor(Objects.requireNonNull(server), limitMb(settings));
            if (area.drive() != null) {
                InstanceVolumes.declareOnDrive(instanceId, FOLDER, "/" + FOLDER, area);
            } else {
                InstanceVolumes.declareOnHost(instanceId, FOLDER, "/" + FOLDER, null, false, null, null, null,
                    area.root());
            }
        }
        return Map.of();
    }
}
