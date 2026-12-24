package be.elevenways.hohenheim.server.application;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.database.DatabaseEnvInjection;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.instance.RuntimeImageBuilds;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * Whether the release that serves an application was made from the application's configuration as it stands, and what
 * differs when it was not: asked by whoever pairs the two (a backup, a move, the app's page), never by a deploy, which
 * takes a newer runtime image too (ReleaseEngine.SourceIdentity.madeFrom).
 *
 * AIDEV-NOTE: two ways to establish it. The fingerprint answers for everything at once, with what Hohenheim moved since
 * put back ({@link ReleaseEngine.SourceIdentity#asMade}). Where that cannot be put back (a release from before source
 * marks, whose attached database's record was written since: its dump storage was enough, Herinnerd, 2026-12-24), what
 * the release stored of itself is compared, value by value, with what one made now would store
 * (ApplicationReleases.carriedSettings): all that reaches its container. That is the comparison a deploy keeps a
 * release by (ReleaseEngine.specMadeAs), so nothing passes here that a deploy would release for its configuration. A
 * fact the records do not hold is said as not known and passes nothing: which runtime image a restored app's first
 * release stands on, what an image of a repository was built of besides its commit.
 *
 * @param made        the configuration the release was made from, null when it was made from another
 * @param differences what differs, or what is not known to be the same, each in words that name it and never carry a
 *                    value; empty with {@code made}
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record ReleaseComparison(ReleaseEngine.@Nullable SourceIdentity made, @NonNull List<Microcopy> differences) {

    /**
     * What a release stores that {@link ApplicationReleases#carriedSettings} does not answer for: its image and what it
     * was built from (compared apart), what the records tell by themselves (ReleaseInputs.changedInRecords), and what
     * it is recognised by.
     */
    private static final Set<String> APART = Set.of(InstanceKindFields.IMAGE, "tag", "image_ref", "built_image_id",
        "commit_sha", ApplicationReleases.ARTIFACT_PATH, ApplicationReleases.BUILD_IDENTITY,
        RuntimeImageBuilds.RELEASE_BASE, ApplicationReleases.CONFIG_FILE_DIGESTS,
        ApplicationReleases.CERTIFICATE_EXPIRIES, ApplicationReleases.DEVICE_FILES, ApplicationReleases.VOLUME_MOUNTS,
        "source_fingerprint", SourceMarks.KEY, InstanceKindFields.ENVIRONMENT_VARIABLES,
        ApplicationReleases.FILE_SECRET_DIGESTS);

    /** What a database's variables are called after its prefix (DatabaseEnvInjection.vars). */
    private static final Set<String> DATABASE_VARIABLES = Set.of("HOST", "PORT", "USER", "PASSWORD", "NAME", "URL");

    public ReleaseComparison {
        differences = List.copyOf(differences);
    }

    /** @param now the application's configuration as it stands, over the source {@code release} serves */
    public static @NonNull ReleaseComparison of(@NonNull Row application, @NonNull Row release,
                                                ReleaseEngine.@NonNull SourceIdentity now) {
        ReleaseEngine.SourceIdentity recognised = now.asMade(release);
        if (recognised != null) {
            return new ReleaseComparison(recognised, List.of());
        }
        Map<String, Object> stored = ApplicationReleases.storedSettings(release);
        Map<String, Object> carried = ApplicationReleases.carriedSettings(application, now.settings());
        List<Microcopy> differences = new ArrayList<>();
        settings(differences, stored, carried);
        variables(differences, now.applicationId(), EnvVars.toMap(stored.get(InstanceKindFields.ENVIRONMENT_VARIABLES)),
            EnvVars.toMap(carried.get(InstanceKindFields.ENVIRONMENT_VARIABLES)));
        if (!ReleaseEngine.filesAsMade(now.applicationId(), release)) {
            named(differences, "release_differs_file", differing(EnvVars.toMap(stored.get(
                ApplicationReleases.FILE_SECRET_DIGESTS)), now.files()));
        }
        if (SourceMarks.standsOnAnother(release, now.settings())) {
            differences.add(HohenheimMicrocopy.DEPLOYMENTS.of("release_differs_image"));
        }
        // An uploaded file is a source the records hold whole. What an image of a repository is built of besides its
        // commit (its builder, its arguments) no release keeps, so that app is recognised by its fingerprint alone.
        boolean file = !trimmed(stored.get(ApplicationReleases.ARTIFACT_PATH)).isEmpty();
        if (file && SiteSources.hasRepository(now.settings())
                || !trimmed(stored.get("commit_sha")).equals(trimmed(now.settings().get("commit_sha")))) {
            differences.add(HohenheimMicrocopy.DEPLOYMENTS.of("release_differs_source"));
        }
        if (!differences.isEmpty()) {
            return new ReleaseComparison(null, differences);
        }
        // Nothing the records hold differs, so what they do not hold decides, and is said as not known.
        Map<String, Object> image = SourceMarks.imageServed(release, now.settings());
        if (!file) {
            return new ReleaseComparison(null, List.of(HohenheimMicrocopy.DEPLOYMENTS.of("release_unknown_source")));
        }
        return image == null
            ? new ReleaseComparison(null, List.of(HohenheimMicrocopy.DEPLOYMENTS.of("release_unknown_image")))
            : new ReleaseComparison(now.with(image), List.of());
    }

    /** The settings and limits its container was made with. */
    private static void settings(@NonNull List<Microcopy> differences, @NonNull Map<String, Object> stored,
                                 @NonNull Map<String, Object> carried) {
        Set<String> keys = new TreeSet<>(stored.keySet());
        keys.addAll(carried.keySet());
        keys.removeAll(APART);
        for (String key : keys) {
            if (!ApplicationReleases.settingsEqual(stored.get(key), carried.get(key))) {
                Field<?, ?> field = key.equals(InstanceModel.CRASH_POLICY.getName()) ? InstanceModel.CRASH_POLICY
                    : ReleaseKind.SETTINGS_SCHEMA.getField(key);
                differences.add(HohenheimMicrocopy.DEPLOYMENTS.of("release_differs_setting")
                    .withArg("setting", field == null ? Microcopy.literal(key) : FieldLabels.labelFor(field)));
            }
        }
    }

    /** Its variables by name, those an attached database gives it under that database. */
    private static void variables(@NonNull List<Microcopy> differences, int applicationId,
                                  @NonNull Map<String, String> stored, @NonNull Map<String, String> carried) {
        Set<String> names = differing(stored, carried);
        if (names.isEmpty()) {
            return;
        }
        boolean first = true;
        for (Row link : Models.get(InstanceDatabaseModel.class).findByInstanceId(applicationId)) {
            String prefix = DatabaseEnvInjection.normalizedPrefix(link.get(InstanceDatabaseModel.ENV_PREFIX));
            Set<String> given = new TreeSet<>();
            for (String name : names) {
                if (first && name.equals("DATABASE_URL") || name.startsWith(prefix + "_")
                        && DATABASE_VARIABLES.contains(name.substring(prefix.length() + 1))) {
                    given.add(name);
                }
            }
            first = false;
            if (!given.isEmpty()) {
                names.removeAll(given);
                Row database = Models.get(DatabaseModel.class).findById(link.get(InstanceDatabaseModel.DATABASE_ID));
                differences.add(HohenheimMicrocopy.DEPLOYMENTS.of("release_differs_database")
                    .withArg("database", database == null ? "#" + link.get(InstanceDatabaseModel.DATABASE_ID)
                        : String.valueOf((Object) database.get(DatabaseModel.NAME)))
                    .withArg("names", String.join(", ", given)));
            }
        }
        named(differences, "release_differs_variable", names);
    }

    private static void named(@NonNull List<Microcopy> differences, @NonNull String key, @NonNull Set<String> names) {
        names.forEach(name -> differences.add(HohenheimMicrocopy.DEPLOYMENTS.of(key).withArg("name", name)));
    }

    /** @return the names one map holds and the other does not, or holds with another value, sorted */
    private static @NonNull Set<String> differing(@NonNull Map<String, String> left,
                                                  @NonNull Map<String, String> right) {
        Set<String> names = new TreeSet<>(left.keySet());
        names.addAll(right.keySet());
        names.removeIf(name -> left.containsKey(name) && right.containsKey(name)
            && Objects.equals(left.get(name), right.get(name)));
        return names;
    }
}
