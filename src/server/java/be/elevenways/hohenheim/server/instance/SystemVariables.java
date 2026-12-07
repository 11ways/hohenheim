package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.auth.ThreadScope;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;

/**
 * THE variables Hohenheim writes on an app itself: the two names it hands out, and the fact on a row that it wrote it.
 *
 * AIDEV-NOTE: ownership is a FACT ON THE ROW (InstanceVariableModel.SYSTEM_OWNED), never a name: an app may hold a row
 * it authored under one of these names before Hohenheim handed them out, and that row stays the app's own in every
 * way (kept by every sweep, carried by every backup and copy, delivered by every deploy). The names only refuse a NEW
 * authored write, so nothing new can shadow what Hohenheim hands out; a grant that would have to write over an
 * authored value is refused instead (SandboxKeys).
 *
 * AIDEV-NOTE: InstanceVariables judges every write it makes (an authored one, one carried from a record that held it,
 * Hohenheim's own) and runs it inside {@link #judged}; this class's hooks guard every other door (a panel form, a
 * direct save or delete), which may neither add one of the names, nor touch a row Hohenheim wrote, nor mark one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SystemVariables {

    /** An app's sandbox key, a file secret: {@code /run/secrets/HOHENHEIM_SANDBOX_KEY}. */
    public static final String SANDBOX_KEY = "HOHENHEIM_SANDBOX_KEY";

    /** Hohenheim's address, the installation's main URL, a plain variable of an app with sandboxes. */
    public static final String URL = "HOHENHEIM_URL";

    /** Every name Hohenheim hands an app itself. */
    public static final List<String> NAMES = List.of(SANDBOX_KEY, URL);

    /**
     * The read of a variable's plain value: hidden on a row Hohenheim wrote, which every read shows by its name alone.
     */
    public static final FieldAccess PLAIN_VALUE_READ = FieldAccess.customRecordAware((access, record) ->
            record instanceof Row row && isMarked(row) ? FieldAccess.Decision.HIDDEN : FieldAccess.Decision.READONLY)
        .readableWhere(access -> InstanceVariableModel.SYSTEM_OWNED.eq(false));

    private static final ThreadScope JUDGED = new ThreadScope();

    /** The settings maps of names to values a person writes on an app. */
    private static final List<String> SETTINGS_ENVIRONMENTS = List.of(InstanceKindFields.ENVIRONMENT_VARIABLES,
        GitSourceSchema.PREVIEW_ENVIRONMENT_VARIABLES);

    private static boolean installed;

    private SystemVariables() {
    }

    /** @return whether {@code key} is exactly one of the names Hohenheim hands out */
    public static boolean isHandedOut(@Nullable String key) {
        return key != null && NAMES.contains(key);
    }

    /** @return whether Hohenheim itself wrote the variable row */
    public static boolean isMarked(@NonNull Row variable) {
        return Boolean.TRUE.equals(variable.get(InstanceVariableModel.SYSTEM_OWNED));
    }

    /**
     * Refuses a NEW authored write under a name Hohenheim hands out.
     *
     * @throws Violations {@code variable_key_reserved} on {@code field}
     */
    public static void requireAuthorable(@NonNull String field, @Nullable String key) {
        if (isHandedOut(key)) {
            throw Violations.ofField(field, key, HohenheimMicrocopy.VIOLATIONS.of("variable_key_reserved")
                .withArg("key", key));
        }
    }

    /**
     * THE held-row rule of every authored variable write (a set, a secret, a template answer, the API, the assistant):
     * a write that would make a NEW row under a name Hohenheim hands out is refused, and one over a row the app already
     * holds of it changes the app's own row and is taken.
     *
     * @param held the owner's rows of {@code key} the write replaces, none of them Hohenheim's (refused before)
     * @throws Violations {@code variable_key_reserved} on {@code field}
     */
    static void requireAuthorableRow(@NonNull String field, @NonNull String key, @NonNull List<Row> held) {
        if (held.isEmpty()) {
            requireAuthorable(field, key);
        }
    }

    /**
     * Refuses a person's edit or removal of a row Hohenheim wrote.
     *
     * @throws Violations {@code variable_system_owned} on {@code key}
     */
    static void requireNotMarked(@NonNull Row variable) {
        if (isMarked(variable)) {
            String key = variable.get(InstanceVariableModel.KEY);
            throw Violations.ofField(InstanceVariableModel.KEY.getName(), key,
                HohenheimMicrocopy.VIOLATIONS.of("variable_system_owned").withArg("key", String.valueOf(key)));
        }
    }

    /** Runs a write whose names and rows its caller judged already: InstanceVariables' own, a landing's carry. */
    static void judged(@NonNull Runnable body) {
        JUDGED.run(body);
    }

    /**
     * The first name Hohenheim hands out that the app holds as its own: an authored row of it, or an entry of a
     * settings environment, which a grant would have Hohenheim write over.
     *
     * @param appId    the app, null for one being created (no row of it exists)
     * @param settings the app's settings as the write leaves them
     * @return the name, null for none
     */
    public static @Nullable String authoredName(@Nullable Integer appId, @NonNull Map<String, Object> settings) {
        for (String field : SETTINGS_ENVIRONMENTS) {
            for (String key : EnvVars.toMap(settings.get(field)).keySet()) {
                if (isHandedOut(key)) {
                    return key;
                }
            }
        }
        if (appId == null) {
            return null;
        }
        Row authored = Models.get(InstanceVariableModel.class).find().noCache()
            .where(InstanceVariableModel.INSTANCE_ID.eq(appId)).where(InstanceVariableModel.KEY.in(NAMES))
            .where(InstanceVariableModel.SYSTEM_OWNED.eq(false)).first();
        return authored == null ? null : authored.get(InstanceVariableModel.KEY);
    }

    /** Guards every door outside {@link #judged} on variable rows and app environments (MODULES stage); idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        InstanceVariableModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null || JUDGED.isActive()) {
                return;
            }
            if (Boolean.TRUE.equals(row.get(InstanceVariableModel.SYSTEM_OWNED))) {
                throw Violations.ofField(InstanceVariableModel.SYSTEM_OWNED.getName(), true,
                    HohenheimMicrocopy.VIOLATIONS.of("variable_system_owned")
                        .withArg("key", String.valueOf((Object) row.get(InstanceVariableModel.KEY))));
            }
            Row stored = StoredRows.of(Models.get(InstanceVariableModel.class), row);
            if (stored != null) {
                requireNotMarked(stored);
            }
            if (row.changes(InstanceVariableModel.KEY, stored)) {
                requireAuthorable(InstanceVariableModel.KEY.getName(), row.get(InstanceVariableModel.KEY));
            }
        });
        InstanceVariableModel.SCHEMA.addBeforeRemoveHook(context -> {
            if (!JUDGED.isActive()) {
                context.eachDoomedRow(SystemVariables::requireNotMarked);
            }
        });
        InstanceModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row != null && row.has(InstanceModel.SETTINGS.getName()) && !JUDGED.isActive()) {
                refuseAddedNames(row);
            }
        });
    }

    /**
     * Refuses a write that ADDS a handed-out name to an app's settings environment; a name its stored row holds already
     * is the app's own and stays, whatever else the write changes (a trash and a restore save the whole record).
     *
     * @throws Violations {@code variable_key_reserved} on the environment's field
     */
    private static void refuseAddedNames(@NonNull Row row) {
        Map<String, Object> settings = RawValues.map(row.get(InstanceModel.SETTINGS));
        Row stored = null;
        boolean read = false;
        for (String field : SETTINGS_ENVIRONMENTS) {
            for (String key : EnvVars.toMap(settings.get(field)).keySet()) {
                if (!isHandedOut(key)) {
                    continue;
                }
                // Only a write carrying a handed-out name pays the read of the stored row.
                if (!read) {
                    stored = StoredRows.of(Models.get(InstanceModel.class), row);
                    read = true;
                }
                boolean held = stored != null && EnvVars.toMap(RawValues.map(stored.get(InstanceModel.SETTINGS))
                    .get(field)).containsKey(key);
                // A generated record (a release, a preview) holds a derived copy of its author's environment.
                if (!held && row.afterWrite(InstanceModel.GENERATED_FOR_MODEL, stored) == null) {
                    requireAuthorable(field, key);
                }
            }
        }
    }
}
