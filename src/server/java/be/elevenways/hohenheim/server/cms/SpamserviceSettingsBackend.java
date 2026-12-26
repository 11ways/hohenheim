package be.elevenways.hohenheim.server.cms;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.spamservice.client.SettingEntry;
import be.elevenways.spamservice.client.SettingsApplyResult;
import be.elevenways.spamservice.client.SpamserviceApiException;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.cms.server.page.SettingsBackend;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.setting.SettingGroup;
import be.elevenways.zenit.server.setting.SettingAccess;
import be.elevenways.zenit.server.setting.SettingsEditor;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Adapts Spamservice's metadata-rich management settings API to a SettingsPage mount.
 *
 * AIDEV-NOTE: an unavailable snapshot always says why: the one statement every spam page says while the spam service
 * does not answer ({@link SpamservicePartWords#unavailable}), or the failed read's own reason.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SpamserviceSettingsBackend implements SettingsBackend {

    /** The abuse-protection section's icon in the settings list. */
    private static final String ROOT_ICON = "robot";

    /** The groups this host words (help and icon); a future remote group has neither and reads as a folder. */
    private static final Map<String, GroupLook> KNOWN_GROUPS = Map.of(
        "scoring", new GroupLook(Microcopy.of("settings.spamservice.scoring.help"), "gauge"),
        "reputation", new GroupLook(Microcopy.of("settings.spamservice.reputation.help"), "star"),
        "events", new GroupLook(Microcopy.of("settings.spamservice.events.help"), "list"));

    private final Supplier<SpamserviceClient> clientSupplier;
    private final Supplier<@Nullable Microcopy> reasonSupplier;
    private final BooleanSupplier set;
    private volatile @Nullable BuiltSnapshot lastSnapshot;
    /** Where and when the spam service last answered a read of its settings, said as read; null before one. */
    private volatile @Nullable Microcopy readFrom;

    public SpamserviceSettingsBackend() {
        this(() -> SpamserviceConnection.get().client(), SpamservicePartWords::unavailable,
            () -> SpamserviceConnection.get().snapshot().set());
    }

    SpamserviceSettingsBackend(@NonNull Supplier<SpamserviceClient> clientSupplier) {
        this(clientSupplier, () -> null, () -> true);
    }

    /**
     * @param reasonSupplier why no client is installed, read when none is; null there (the client went away between the
     *                       two reads) words it as not answering
     * @param set            whether a spam service is set at all
     */
    SpamserviceSettingsBackend(@NonNull Supplier<SpamserviceClient> clientSupplier,
                               @NonNull Supplier<@Nullable Microcopy> reasonSupplier, @NonNull BooleanSupplier set) {
        this.clientSupplier = Objects.requireNonNull(clientSupplier, "clientSupplier cannot be null");
        this.reasonSupplier = Objects.requireNonNull(reasonSupplier, "reasonSupplier cannot be null");
        this.set = Objects.requireNonNull(set, "set cannot be null");
    }

    @Override
    public @NonNull Snapshot snapshot() {
        if (!this.set.getAsBoolean()) {
            // None set (board FO138 2a): the spam service's own settings draw nothing at all, not even why, and a
            // spam service set later never shows the settings of the one used before.
            this.lastSnapshot = null;
            this.readFrom = null;
            return new Snapshot(rootGroup(), Map.of(), "", true, null);
        }
        SpamserviceClient client = this.clientSupplier.get();
        if (client == null) {
            Microcopy reason = this.reasonSupplier.get();
            return unavailableSnapshot(reason != null ? reason
                : HohenheimMicrocopy.SPAMSERVICE.of("not_answering_title"));
        }
        try {
            BuiltSnapshot built = buildData(client.settings());
            this.lastSnapshot = built;
            this.readFrom = SpamservicePartWords.ownSettingsRead(Now.instant());
            return built.snapshot();
        } catch (SpamserviceApiException unavailable) {
            return unavailableSnapshot(HohenheimMicrocopy.SPAMSERVICE.of("settings_unreachable")
                .withArg("reason", SpamservicePartWords.reason(SpamserviceConnection.Unanswered.of(unavailable))));
        }
    }

    /**
     * @return the sentence under the heading of the spam service's own settings (board FO138 1a, 1b): where and when
     *         the settings shown were read, which a cached read keeps naming; null before a read
     */
    public @Nullable Microcopy readFrom(@NonNull AccessContext reader) {
        return this.readFrom;
    }

    @Override
    public @NonNull List<Refusal> validate(@NonNull Patch patch) {
        SpamserviceClient client = this.clientSupplier.get();
        if (client == null) {
            return List.of(new Refusal("", RefusalKind.NOT_ALLOWED, null));
        }
        try {
            BuiltSnapshot built = buildData(client.settings());
            this.lastSnapshot = built;
            return validateAgainst(patch, built);
        } catch (SpamserviceApiException unavailable) {
            return List.of(new Refusal("", RefusalKind.NOT_ALLOWED, null));
        }
    }

    @Override
    public @NonNull ApplyResult apply(@NonNull Patch patch) {
        SpamserviceClient client = this.clientSupplier.get();
        if (client == null) {
            return new ApplyResult("", List.of(
                new Refusal("", RefusalKind.NOT_ALLOWED, null)), 0, false, Set.of());
        }

        BuiltSnapshot built;
        try {
            built = buildData(client.settings());
            this.lastSnapshot = built;
        } catch (SpamserviceApiException unavailable) {
            return new ApplyResult("", List.of(
                new Refusal("", RefusalKind.NOT_ALLOWED, null)), 0, false, Set.of());
        }
        List<Refusal> refusals = validateAgainst(patch, built);
        if (!refusals.isEmpty()) {
            return new ApplyResult(built.snapshot().revision(), refusals, 0, false, Set.of());
        }

        Map<String, be.elevenways.spamservice.client.SettingChange> changes = new LinkedHashMap<>();
        Set<String> elided = new LinkedHashSet<>();
        for (Change change : patch.changes()) {
            if (change.kind() == ChangeKind.CLEAR) {
                changes.put(change.path(), be.elevenways.spamservice.client.SettingChange.reset());
                elided.add(change.path());
            } else {
                changes.put(change.path(), be.elevenways.spamservice.client.SettingChange.value(change.value()));
                SettingEntry entry = built.entries().get(change.path());
                SettingDefinition<?> definition = built.definitions().get(change.path());
                if (entry != null && definition != null) {
                    SettingDefinition.CoercionResult<?> coerced = definition.coerce(change.value());
                    if (coerced.accepted() && Objects.equals(coerced.value(), entry.defaultValue())) {
                        elided.add(change.path());
                    }
                }
            }
        }

        try {
            SettingsApplyResult result = client.applySettings(patch.expectedRevision(), changes);
            return new ApplyResult(result.revision(), List.of(), result.changed(),
                result.restartRequired(), elided);
        } catch (SpamserviceApiException failure) {
            return new ApplyResult(built.snapshot().revision(), List.of(refusalOf(failure, built.snapshot().revision())),
                0, false, Set.of());
        }
    }

    /**
     * What the spam service refused a whole change for, as this page says it. Only the service knows the settings file it
     * runs on, so one it can not use is said in its own words; an older service has no answer for that and fails, which
     * stays the refusal it always was here.
     *
     * @param revision the revision the change was made on
     */
    private static @NonNull Refusal refusalOf(@NonNull SpamserviceApiException failure, @NonNull String revision) {
        if (SettingsApplyResult.FILE_UNUSABLE.equals(failure.code())) {
            return new Refusal("", RefusalKind.FILE_UNUSABLE, null, List.of(),
                HohenheimMicrocopy.SPAMSERVICE.of("service_refused").withArg("reason", failure.getMessage()));
        }
        if (failure.status() == 409 || failure.code().toLowerCase(Locale.ROOT).contains("revision")) {
            return new Refusal("", RefusalKind.STALE_REVISION, revision);
        }
        return new Refusal("", RefusalKind.NOT_ALLOWED, null);
    }

    private @NonNull Snapshot unavailableSnapshot(@NonNull Microcopy reason) {
        BuiltSnapshot cached = this.lastSnapshot;
        if (cached == null) {
            return new Snapshot(rootGroup(), Map.of(), "", false, reason);
        }
        Snapshot snapshot = cached.snapshot();
        return new Snapshot(snapshot.rootGroup(), snapshot.settings(), snapshot.revision(), false, reason);
    }

    /** @return the root group of a snapshot holding no setting of the service */
    private static @NonNull SettingGroup rootGroup() {
        return new SettingGroup("spamservice").label(Microcopy.of("settings.spamservice.label"))
            .describe(Microcopy.of("settings.spamservice.help")).icon(ROOT_ICON);
    }

    private static @NonNull Snapshot build(be.elevenways.spamservice.client.SettingsSnapshot remote) {
        return buildData(remote).snapshot();
    }

    private static @NonNull BuiltSnapshot buildData(be.elevenways.spamservice.client.SettingsSnapshot remote) {
        // The spam service is read and written with its controller key, an operator credential: only the system tier
        // sees or changes it.
        SettingGroup root = new SettingGroup("spamservice").label(Microcopy.of("settings.spamservice.label"))
            .describe(Microcopy.of("settings.spamservice.help"))
            .icon(ROOT_ICON)
            .readPermission(HohenheimSources.ADMIN_SYSTEM)
            .writePermission(HohenheimSources.ADMIN_SYSTEM);
        Map<String, SettingGroup> groups = new LinkedHashMap<>();
        groups.put("", root);
        Map<String, SettingState> states = new LinkedHashMap<>();
        Map<String, SettingDefinition<?>> definitions = new LinkedHashMap<>();
        Map<String, SettingEntry> entries = new LinkedHashMap<>();

        for (SettingEntry entry : remote.settings()) {
            String path = entry.path();
            int lastDot = path.lastIndexOf('.');
            String groupPath = lastDot >= 0 ? path.substring(0, lastDot) : "";
            String name = lastDot >= 0 ? path.substring(lastDot + 1) : path;
            SettingGroup group = group(root, groups, groupPath);
            SettingDefinition<?> definition = definition(group, name, entry);
            definitions.put(path, definition);
            entries.put(path, entry);
            states.put(path, new SettingState(entry.secret() ? null : entry.value(), entry.configured(),
                entry.readonly(), entry.source(), entry.hasSecret()));
        }
        return new BuiltSnapshot(new Snapshot(root, states, remote.revision()), definitions, entries);
    }

    private static SettingGroup group(SettingGroup root, Map<String, SettingGroup> groups, String path) {
        if (path.isEmpty()) return root;
        SettingGroup current = root;
        StringBuilder full = new StringBuilder();
        for (String part : path.split("\\.")) {
            if (!full.isEmpty()) full.append('.');
            full.append(part);
            String key = full.toString();
            SettingGroup known = groups.get(key);
            if (known == null) {
                known = current.createGroup(part).label(Microcopy.of("settings.spamservice." + key + ".label")
                    .withFallback(humanize(part)));
                // The wire carries setting metadata, not group descriptions. This host words its known groups;
                // a future remote group keeps an absent description instead of rendering an unclaimed key.
                GroupLook look = KNOWN_GROUPS.get(key);
                if (look != null) known.describe(look.help());
                // Every row of the settings list carries an icon; a future remote group reads as a
                // folder until this host words it.
                known.icon(look != null ? look.icon() : "folder");
                groups.put(key, known);
            }
            current = known;
        }
        return current;
    }

    private static SettingDefinition<?> definition(SettingGroup group, String name, SettingEntry entry) {
        return switch (entry.type().toLowerCase(Locale.ROOT)) {
            case "boolean", "bool", "java.lang.boolean" -> configure(
                group.buildSetting(name, Boolean.class), entry, Boolean.class).build();
            case "integer", "int", "java.lang.integer" -> configure(
                group.buildSetting(name, Integer.class), entry, Integer.class).build();
            case "long", "java.lang.long" -> configure(
                group.buildSetting(name, Long.class), entry, Long.class).build();
            case "double", "float", "java.lang.double" -> configure(
                group.buildSetting(name, Double.class), entry, Double.class).build();
            default -> configure(group.buildSetting(name, String.class), entry, String.class).build();
        };
    }

    @SuppressWarnings("unchecked")
    private static <T> SettingDefinition.Builder<T> configure(SettingDefinition.Builder<T> builder,
                                                               SettingEntry entry, Class<T> type) {
        builder.label(entry.label());
        if (entry.description() != null) builder.description(entry.description());
        if (entry.secret()) builder.secret();
        if (entry.multiline()) builder.multiline();
        if (entry.suffix() != null) builder.suffix(entry.suffix());
        if (entry.filesystemPath()) builder.filesystemPath();
        if (entry.restartRequired()) builder.restartRequired();
        if (entry.defaultValue() != null) {
            SettingDefinition.CoercionResult<T> coerced = temporary(type, entry.defaultValue());
            if (coerced.accepted()) builder.defaultValue(coerced.value());
        }
        if (!entry.allowedValues().isEmpty()) {
            List<T> allowed = new ArrayList<>();
            for (Object raw : entry.allowedValues()) {
                SettingDefinition.CoercionResult<T> coerced = temporary(type, raw);
                if (coerced.accepted()) allowed.add(coerced.value());
            }
            T[] array = (T[]) java.lang.reflect.Array.newInstance(type, allowed.size());
            builder.allowedValues(allowed.toArray(array));
        }
        return builder;
    }

    private static <T> SettingDefinition.CoercionResult<T> temporary(Class<T> type, Object raw) {
        SettingGroup temporary = new SettingGroup("temporary");
        return temporary.buildSetting("value", type).build().coerce(raw);
    }

    private static List<Refusal> validateAgainst(Patch patch, BuiltSnapshot built) {
        if (!Objects.equals(patch.expectedRevision(), built.snapshot().revision())) {
            return List.of(new Refusal("", RefusalKind.STALE_REVISION, built.snapshot().revision()));
        }
        List<Refusal> refusals = new ArrayList<>();
        for (Change change : patch.changes()) {
            SettingDefinition<?> definition = built.definitions().get(change.path());
            SettingEntry entry = built.entries().get(change.path());
            if (definition == null || entry == null) {
                refusals.add(new Refusal(change.path(), RefusalKind.NOT_ALLOWED, "Unknown setting path"));
                continue;
            }
            SettingsEditor.RejectionKind refused = SettingAccess.writeRefusal(definition, SettingAccess.saver());
            if (refused != null) {
                refusals.add(new Refusal(change.path(), RefusalKind.of(refused), null));
                continue;
            }
            if (entry.readonly()) {
                refusals.add(new Refusal(change.path(), RefusalKind.READ_ONLY, entry.source()));
                continue;
            }
            if (change.kind() == ChangeKind.CLEAR) continue;
            SettingDefinition.CoercionResult<?> coerced = definition.coerce(change.value());
            if (!coerced.accepted()) {
                refusals.add(new Refusal(change.path(), RefusalKind.NOT_COERCIBLE,
                    String.valueOf(change.value())));
            } else if (!isAllowed(definition, coerced.value())) {
                refusals.add(new Refusal(change.path(), RefusalKind.NOT_ALLOWED,
                    String.valueOf(change.value())));
            }
        }
        return List.copyOf(refusals);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static boolean isAllowed(SettingDefinition definition, @Nullable Object value) {
        return definition.isValueAllowed(value);
    }

    private static String humanize(String value) {
        return BlastString.upperFirst(value.replace('_', ' '));
    }

    private record BuiltSnapshot(Snapshot snapshot, Map<String, SettingDefinition<?>> definitions,
                                 Map<String, SettingEntry> entries) {}

    /** How this host words one known settings group. */
    private record GroupLook(@NonNull Microcopy help, @NonNull String icon) {
    }
}
