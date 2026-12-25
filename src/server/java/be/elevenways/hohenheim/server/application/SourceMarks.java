package be.elevenways.hohenheim.server.application;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.BuildOperationModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.instance.RuntimeImageBuilds;
import be.elevenways.hohenheim.server.instance.RuntimeImages;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The values in a release's source fingerprint that Hohenheim moves by itself while the app stays as it is: the version
 * of its runtime image (the tag of a built-in, its packaged recipe, when its row was written) and when the record of each
 * attached database was last written. A release records them beside its fingerprint, so a backup can tell what
 * Hohenheim moved from what somebody changed ({@link ReleaseEngine.SourceIdentity#asMade}).
 *
 * AIDEV-NOTE: a fingerprint is a hash, so a value it was made with is lost once the record holding that value moves.
 * The first start of a Hohenheim carrying java-25-browsing:2 moves that image's row, and every backup of an app on it was
 * refused from then on until somebody deployed the app (found 2026-12-24); marking an attached database's dump overdue,
 * or giving it another backup storage, did the same (Herinnerd, 2026-12-24).
 *
 * AIDEV-NOTE: a mark is never believed: the fingerprint is computed again with the marks in the place of today's values,
 * and only an equal hash says the release was made so. A setting, variable, secret file, limit, attachment, password or
 * default command that differs therefore still differs, and a wrong mark matches nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SourceMarks {

    /** Where a release stores its marks. */
    public static final String KEY = "source_marks";

    /** The runtime image an application runs inside, in its resolved settings; never a mark. */
    static final String IMAGE_ID = "runtime_image_id";

    /** The reference its runtime image had, "hohenheim/java-25:1". */
    static final String IMAGE_REFERENCE = "runtime_image_reference";

    /** The digest of the packaged recipe that image had (RuntimeImages.contextFingerprint). */
    static final String IMAGE_CONTENT = "runtime_image_content";

    /** When that image's row was last written. */
    static final String IMAGE_WRITTEN = "runtime_image_updated_at";

    /** What the mark of an attached database's last write starts with, its id following. */
    private static final String DATABASE_WRITTEN = "database_";

    /** The recipe of a runtime image nobody recorded: equal to none, so a deploy takes the one here. */
    private static final String NOT_KNOWN = "not known";

    private SourceMarks() {
    }

    /** @return the marks of a source of these resolved settings and attached databases, empty for neither */
    static @NonNull Map<String, String> of(@NonNull Map<String, Object> settings,
                                           @NonNull List<ReleaseEngine.AttachedDatabase> databases) {
        Map<String, String> marks = new TreeMap<>();
        for (String key : List.of(IMAGE_REFERENCE, IMAGE_CONTENT, IMAGE_WRITTEN)) {
            put(marks, key, settings.get(key));
        }
        for (ReleaseEngine.AttachedDatabase database : databases) {
            put(marks, DATABASE_WRITTEN + database.databaseId(), database.writtenAt());
        }
        return marks;
    }

    private static void put(@NonNull Map<String, String> marks, @NonNull String key, @Nullable Object value) {
        if (value != null) {
            marks.put(key, value.toString());
        }
    }

    /** @return the marks the release recorded, empty for a release that recorded none */
    static @NonNull Map<String, String> recordedBy(@NonNull Row release) {
        return EnvVars.toMap(InstanceModel.settingsOf(release).get(KEY));
    }

    /**
     * The runtime image an application's release was made on, as the release itself tells it: the reference it was
     * resolved from, else the one its marks name.
     *
     * @return "" for a release that stands on one its records do not name, made before releases recorded it; null for
     *         one that stands on none: an image built from its repository, or one its application names by itself
     */
    public static @Nullable String runtimeReferenceOf(@NonNull Row release) {
        Map<String, Object> made = InstanceModel.settingsOf(release);
        String resolvedFrom = trimmed(made.get("image_ref"));
        if (!resolvedFrom.isEmpty()) {
            return resolvedFrom;
        }
        if (!trimmed(made.get(ApplicationReleases.BUILD_IDENTITY)).isEmpty()) {
            return null;
        }
        String marked = recordedBy(release).get(IMAGE_REFERENCE);
        if (marked != null) {
            return marked;
        }
        return trimmed(made.get(ApplicationReleases.ARTIFACT_PATH)).isEmpty()
            && trimmed(made.get(RuntimeImageBuilds.RELEASE_BASE)).isEmpty() ? null : "";
    }

    /**
     * What is known of the values {@code release} was made with: its marks, else, for a release made before releases
     * recorded them, the recipe its runtime image was built from.
     *
     * @param settings the resolved settings its application has now
     */
    static @NonNull Map<String, String> knownOf(@NonNull Row release, @NonNull Map<String, Object> settings) {
        Map<String, String> recorded = recordedBy(release);
        Integer imageId = RawValues.parsedInt(settings.get(IMAGE_ID));
        if (!recorded.isEmpty() || imageId == null) {
            return recorded;
        }
        String recipe = recipeOf(release, imageId);
        return recipe == null ? Map.of() : Map.of(IMAGE_CONTENT, recipe);
    }

    /**
     * @return the resolved settings with the runtime image as the marks name it, {@code settings} itself when that
     *         changes nothing
     */
    static @NonNull Map<String, Object> imageAsMarked(@NonNull Map<String, Object> settings,
                                                      @NonNull Map<String, String> marks) {
        Map<String, Object> marked = new LinkedHashMap<>(settings);
        // A recipe is packaged with Hohenheim, whoever made the image's row; the row itself is Hohenheim's to move only
        // for a built-in: another reference on an image of the server's own is somebody's choice of another image.
        replace(marked, marks, IMAGE_CONTENT);
        if (!marks.isEmpty() && builtin(RawValues.parsedInt(settings.get(IMAGE_ID)))) {
            replace(marked, marks, IMAGE_REFERENCE);
            replace(marked, marks, IMAGE_WRITTEN);
        }
        return marked.equals(settings) ? settings : marked;
    }

    /**
     * @param reference the reference the runtime image under a carried image had, null when its archive names none
     * @param recipe    the digest of that image's recipe, null when its archive does not tell
     * @return the resolved settings with the runtime image as a carried image was built over, a recipe the archive
     *         does not tell being not known and never the one here
     */
    static @NonNull Map<String, Object> imageCarried(@NonNull Map<String, Object> settings,
                                                     @Nullable String reference, @Nullable String recipe) {
        Map<String, String> marks = new TreeMap<>();
        put(marks, IMAGE_REFERENCE, reference);
        marks.put(IMAGE_CONTENT, recipe == null ? NOT_KNOWN : recipe);
        return imageAsMarked(settings, marks);
    }

    /** @return the digest of the runtime image's recipe these settings name, null for none or one not known */
    static @Nullable String recipeIn(@NonNull Map<String, Object> settings) {
        String recipe = trimmed(settings.get(IMAGE_CONTENT));
        return recipe.isEmpty() || recipe.equals(NOT_KNOWN) ? null : recipe;
    }

    private static void replace(@NonNull Map<String, Object> settings, @NonNull Map<String, String> marks,
                                @NonNull String key) {
        if (marks.containsKey(key) && settings.containsKey(key)) {
            settings.put(key, marks.get(key));
        }
    }

    private static boolean builtin(@Nullable Integer imageId) {
        Row image = imageId == null ? null : Models.get(RuntimeImageModel.class).findById(imageId);
        return image != null && Boolean.TRUE.equals(image.get(RuntimeImageModel.BUILTIN));
    }

    /** @return the database with its record last written when the marks say, itself when they name none */
    static ReleaseEngine.@NonNull AttachedDatabase asMarked(ReleaseEngine.@NonNull AttachedDatabase database,
                                                            @NonNull Map<String, String> marks) {
        String written = marks.get(DATABASE_WRITTEN + database.databaseId());
        return written == null || database.writtenAt() == null ? database
            : new ReleaseEngine.AttachedDatabase(database.named(), database.databaseId(), written);
    }

    /**
     * The resolved settings with the runtime image as {@code release} runs it, told from the records without the
     * release's fingerprint: the image it stands on names its build, whose record names the runtime image and its
     * recipe, and that image's reference is the one its row had, by the release's marks or still, when the row was last
     * written before the release was made.
     *
     * @return {@code settings} for an application inside no runtime image; null when the records do not tell, or the
     *         release stands on another image than the application names now
     */
    static @Nullable Map<String, Object> imageServed(@NonNull Row release, @NonNull Map<String, Object> settings) {
        Integer imageId = RawValues.parsedInt(settings.get(IMAGE_ID));
        if (imageId == null) {
            return settings;
        }
        Row build = buildUnder(release, imageId);
        Row image = Models.get(RuntimeImageModel.class).findById(imageId);
        Instant made = release.get(InstanceModel.CREATED_AT);
        Map<String, String> marks = recordedBy(release);
        String written = marks.getOrDefault(IMAGE_WRITTEN, trimmed(settings.get(IMAGE_WRITTEN)));
        String reference = marks.getOrDefault(IMAGE_REFERENCE, trimmed(settings.get(IMAGE_REFERENCE)));
        // An image of the server's own is its operator's to change at any moment, a deploy's build under way included,
        // so when its row was written tells nothing of the release: only its fingerprint does.
        if (build == null || image == null || !Boolean.TRUE.equals(image.get(RuntimeImageModel.BUILTIN))
                || made == null || !writtenBy(written, made) || !RuntimeImages.isNamedBy(image, reference)) {
            return null;
        }
        Map<String, Object> served = new LinkedHashMap<>(settings);
        served.put(IMAGE_REFERENCE, reference);
        served.put(IMAGE_CONTENT, trimmed(build.get(BuildOperationModel.SOURCE_REF)));
        served.put(IMAGE_WRITTEN, written);
        return served;
    }

    /** @return whether the release stands on a build of another runtime image than the application runs inside now */
    static boolean standsOnAnother(@NonNull Row release, @NonNull Map<String, Object> settings) {
        String base = trimmed(InstanceModel.settingsOf(release).get(RuntimeImageBuilds.RELEASE_BASE));
        Integer imageId = RawValues.parsedInt(settings.get(IMAGE_ID));
        if (base.isEmpty() || imageId == null || buildUnder(release, imageId) != null) {
            return false;
        }
        return Models.get(BuildOperationModel.class).find()
            .where(BuildOperationModel.FOR_MODEL.eq(RuntimeImageModel.MODEL_ID.toString()))
            .where(BuildOperationModel.IMAGE_ID.eq(base)).first() != null;
    }

    /** @return whether a row last written then stood so when a release was made; a moment that cannot be read did not */
    private static boolean writtenBy(@NonNull String written, @NonNull Instant made) {
        try {
            return !Instant.parse(written).isAfter(made);
        } catch (DateTimeParseException unreadable) {
            return false;
        }
    }

    /** @return whether both sources run the same version of their runtime image */
    static boolean sameImage(@NonNull Map<String, Object> left, @NonNull Map<String, Object> right) {
        return trimmed(left.get(IMAGE_REFERENCE)).equals(trimmed(right.get(IMAGE_REFERENCE)))
            && trimmed(left.get(IMAGE_CONTENT)).equals(trimmed(right.get(IMAGE_CONTENT)));
    }

    /**
     * Records on every release of the apps on a built-in runtime image that recorded no marks what it is still known to
     * have been made with: called with the image's row as it stands, before Hohenheim moves it to the version it carries
     * now (RuntimeImageSeeder).
     *
     * AIDEV-NOTE: the last moment the row still says what those releases' fingerprints hold. Its recipe is this
     * Hohenheim's no more: the build record of the image each release stands on kept its digest. An app changed since
     * its release gets its marks too, and matches by them once that change is taken back; one that stands on another
     * image, its app moved to this one since, gets none: this row says nothing of it. A release that cannot be written
     * costs its app's backups until its next deploy, never the start.
     */
    public static void recordBeforeMove(@NonNull Row image) {
        Integer imageId = image.get(RuntimeImageModel.ID);
        List<Integer> apps = new ArrayList<>();
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.RUNTIME_IMAGE_ID.eq(imageId)).all()) {
            apps.add(app.get(InstanceModel.ID));
        }
        if (apps.isEmpty()) {
            return;
        }
        for (Row release : Models.get(InstanceModel.class).find()
                .where(InstanceModel.GENERATED_FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
                .where(InstanceModel.GENERATED_FOR_ID.in(apps)).all()) {
            int appId = release.get(InstanceModel.GENERATED_FOR_ID);
            try {
                if (!recordedBy(release).isEmpty() || standsOnAnother(release, Map.of(IMAGE_ID, imageId))) {
                    continue;
                }
                Map<String, Object> standing = new LinkedHashMap<>();
                standing.put(IMAGE_REFERENCE, image.get(RuntimeImageModel.DOCKER_IMAGE));
                standing.put(IMAGE_CONTENT, recipeOf(release, imageId));
                standing.put(IMAGE_WRITTEN, image.get(RuntimeImageModel.UPDATED_AT));
                Map<String, String> marks = of(standing, ReleaseEngine.attachedDatabases(appId));
                ApplicationReleases.inScopeUnchecked(appId,
                    () -> ReleaseEngine.recordOn(release.get(InstanceModel.ID), null, marks));
            } catch (RuntimeException unwritten) {
                Blast.log("RELEASE: release", release.get(InstanceModel.ID), "of application", appId,
                    "could not record the runtime image it was made with; its backups wait for its next deploy -",
                    unwritten.getMessage());
            }
        }
    }

    /**
     * The digest of the recipe the runtime image under {@code release} was built from, which its build record keeps
     * (RuntimeImages.buildDockerImage).
     *
     * @return that of the image it stands on; for a release naming none (a restored app's first) or whose build is no
     *         longer recorded, that of the runtime image's newest build; null when none is recorded
     */
    private static @Nullable String recipeOf(@NonNull Row release, int imageId) {
        Row build = buildUnder(release, imageId);
        if (build == null) {
            build = Models.get(BuildOperationModel.class).latestSuccess(RuntimeImageModel.MODEL_ID.toString(), imageId);
        }
        String recipe = build == null ? "" : trimmed(build.get(BuildOperationModel.SOURCE_REF));
        return recipe.isEmpty() ? null : recipe;
    }

    /** @return the runtime image the build under the release made, by its id; null when it names none or none is recorded */
    public static @Nullable Integer runtimeImageIdUnder(@NonNull Row release) {
        String base = trimmed(InstanceModel.settingsOf(release).get(RuntimeImageBuilds.RELEASE_BASE));
        Row build = base.isEmpty() ? null : Models.get(BuildOperationModel.class).find()
            .where(BuildOperationModel.FOR_MODEL.eq(RuntimeImageModel.MODEL_ID.toString()))
            .where(BuildOperationModel.IMAGE_ID.eq(base)).orderBy(BuildOperationModel.ID, SortOrder.DESC).first();
        return build == null ? null : build.get(BuildOperationModel.FOR_ID);
    }

    /** @return the build of that runtime image the release stands on, null when it names none or none is recorded */
    private static @Nullable Row buildUnder(@NonNull Row release, int imageId) {
        String base = trimmed(InstanceModel.settingsOf(release).get(RuntimeImageBuilds.RELEASE_BASE));
        return base.isEmpty() ? null : Models.get(BuildOperationModel.class).find()
            .where(BuildOperationModel.FOR_MODEL.eq(RuntimeImageModel.MODEL_ID.toString()))
            .where(BuildOperationModel.FOR_ID.eq(imageId)).where(BuildOperationModel.IMAGE_ID.eq(base))
            .orderBy(BuildOperationModel.ID, SortOrder.DESC).first();
    }
}
