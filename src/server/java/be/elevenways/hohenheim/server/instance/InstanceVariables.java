package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.InstanceVariableOperations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.instance.variable.SecretVariableType;
import be.elevenways.hohenheim.server.instance.variable.VariableTypeHandler;
import be.elevenways.hohenheim.server.instance.variable.VariableTypes;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.edit.submit.SubmittedValueCoercion;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecureTokens;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Reads and writes the table-backed variable VALUES of an instance. Secret values ride
 * the statically declared encrypted column ONLY (the model's carrier invariant); a
 * declared-but-blank secret with {@code generate} on mints a SecureTokens value at
 * write time, so the Velocity forwarding-secret shape needs no operator-invented
 * entropy.
 */
public final class InstanceVariables {

    /**
     * Persist one value per declared template variable from an already-COERCED submit
     * map (typed coercion/validation happened against the template's variable form).
     * Existing rows for the same key are replaced -- reinstall and re-create flows must
     * never end with two rows answering for one key.
     */
    public void writeForInstance(int instanceId, @NonNull List<Row> declaredVariables,
                                 @NonNull Map<String, Object> coercedValues) {
        InstanceVariableModel model = Models.get(InstanceVariableModel.class);
        for (Row declared : declaredVariables) {
            String key = declared.get(InstanceTemplateVariableModel.KEY);
            VariableTypeHandler handler = handlerOf(declared);
            Map<String, Object> settings = RawValues.map(declared.get(InstanceTemplateVariableModel.SETTINGS));
            String value = handler.toStoredString(coercedValues.get(key));

            // AIDEV-NOTE: a declared default beats generation. The template author's own
            // value is the more specific instruction; generation only fills a secret that
            // declares none. InstanceTemplates.withDefaults applies the same order
            // before validation, since the create form no longer prefills a secret default.
            if (value == null || value.isEmpty()) {
                value = declared.get(InstanceTemplateVariableModel.DEFAULT_VALUE);
            }
            if (handler.isSecretValue() && (value == null || value.isEmpty())
                    && SecretVariableType.generates(settings)) {
                value = SecureTokens.randomToken(SecretVariableType.generateBytes(settings));
            }
            writeAnswer(model, instanceId, key, handler, value, deliveryOf(declared));
        }
    }

    /**
     * Answers the template's questions again on an existing app (its Startup tab): every declared variable answered
     * takes its value, except a secret left blank, which keeps the value it holds, since nobody can see it to type it
     * again; a question left out keeps its answer. Each written key is recorded on the app.
     *
     * @param coercedValues the answers, already coerced against the template's variable form, secrets revealed
     * @return the keys it wrote
     */
    public @NonNull List<String> answer(int instanceId, @NonNull List<Row> declaredVariables,
                                        @NonNull Map<String, Object> coercedValues) {
        requireVariableAuthority(instanceId);
        InstanceVariableModel model = Models.get(InstanceVariableModel.class);
        List<String> written = new ArrayList<>();
        for (Row declared : declaredVariables) {
            String key = declared.get(InstanceTemplateVariableModel.KEY);
            if (!coercedValues.containsKey(key)) {
                continue;
            }
            VariableTypeHandler handler = handlerOf(declared);
            String value = handler.toStoredString(coercedValues.get(key));
            if (handler.isSecretValue() && (value == null || value.isEmpty())) {
                continue;
            }
            writeAnswer(model, instanceId, key, handler, value, deliveryOf(declared));
            recordSet(instanceId, key);
            written.add(key);
        }
        return written;
    }

    /** @return how a template question's answer reaches the app: a secret's declared delivery, else its environment */
    private static @NonNull VariableDelivery deliveryOf(@NonNull Row declared) {
        return handlerOf(declared).isSecretValue()
            ? SecretVariableType.deliveryOf(RawValues.map(declared.get(InstanceTemplateVariableModel.SETTINGS)))
            : VariableDelivery.ENVIRONMENT;
    }

    /**
     * Makes {@code value} the one row answering for one declared variable of the app; an empty secret stores none.
     *
     * AIDEV-NOTE: an answer over a row the app holds is never refused for its name, and one that would make a NEW row
     * of a name Hohenheim hands out is refused, by the one held-row rule of every authored write
     * (SystemVariables.requireAuthorableRow): a question under such a name can no longer be declared
     * (TemplateDeclarationGuards), so one that exists predates it, and a new app from such a template is refused
     * before it is made (requireNewAnswers). A row Hohenheim wrote is never answered over.
     *
     * @throws Violations {@code variable_system_owned} for a key holding Hohenheim's own row, {@code
     *         variable_key_reserved} on the question for a new row of a name Hohenheim hands out
     */
    private static void writeAnswer(@NonNull InstanceVariableModel model, int instanceId, @NonNull String key,
                                    @NonNull VariableTypeHandler handler, @Nullable String value,
                                    @NonNull VariableDelivery delivery) {
        List<Row> held = model.find()
            .where(InstanceVariableModel.INSTANCE_ID.eq(instanceId))
            .where(InstanceVariableModel.KEY.eq(key)).all();
        refuseMarked(held);
        SystemVariables.requireAuthorableRow(key, key, held);
        SystemVariables.judged(() -> {
            for (Row existing : held) {
                model.delete(existing.get(InstanceVariableModel.ID));
            }

            // Optional, non-generating secrets have no stored carrier until supplied by their owning flow.
            if (handler.isSecretValue() && (value == null || value.isEmpty())) {
                return;
            }

            Row row = model.createEmptyRow();
            row.set(InstanceVariableModel.INSTANCE_ID, instanceId);
            row.set(InstanceVariableModel.KEY, key);
            row.set(InstanceVariableModel.DELIVERY, delivery == VariableDelivery.ENVIRONMENT ? null : delivery.token());
            if (handler.isSecretValue()) {
                row.set(InstanceVariableModel.KIND, InstanceVariableModel.KIND_SECRET);
                row.set(InstanceVariableModel.SECRET_VALUE, value);
                InstanceConsoles.registerSecret(instanceId, key, value);
            } else {
                row.set(InstanceVariableModel.KIND, InstanceVariableModel.KIND_PLAIN);
                row.set(InstanceVariableModel.PLAIN_VALUE, value);
            }
            model.save(row);
        });
    }

    /**
     * Refuses a person's write over or removal of a row Hohenheim wrote, before any other judgement of it.
     *
     * @throws Violations {@code variable_system_owned}
     */
    private static void refuseMarked(@NonNull List<Row> held) {
        for (Row existing : held) {
            SystemVariables.requireNotMarked(existing);
        }
    }

    /**
     * Refuses, before an app is made from them, template questions under a name Hohenheim hands out: each answer would
     * be a new authored row of that name.
     *
     * @throws Violations {@code variable_key_reserved} on the first such question, naming it
     */
    public static void requireNewAnswers(@NonNull List<Row> declaredVariables) {
        for (Row declared : declaredVariables) {
            String key = declared.get(InstanceTemplateVariableModel.KEY);
            SystemVariables.requireAuthorable(String.valueOf(key), key);
        }
    }

    /**
     * Set (create or replace) ONE direct value on an instance or an environment --
     * the automation-API write lane. Exactly one owner id must be non-null (the
     * model's owner hook re-checks); existing rows for the same key are replaced so
     * one key never answers twice. Secret values enter the encrypted carrier only.
     *
     * @throws Violations {@code instance_not_permitted}, {@code variable_key_required}, {@code variable_key_reserved},
     *         {@code variable_system_owned}, {@code variable_kind_unknown}, {@code variable_secret_too_short}, plus the
     *         model's carrier/owner invariants
     */
    public void setValue(@Nullable Integer instanceId, @Nullable Integer environmentId,
                         @NonNull String key, @NonNull String kind, @NonNull String value) {
        this.write(instanceId, environmentId, key, kind, value, Origin.AUTHORED, null);
    }

    /**
     * Sets one SECRET of an app that reaches it as {@code delivery} says, whatever its key held before: Hohenheim's own
     * write of a value it made (a KDC's stash, an exported keytab).
     *
     * @throws Violations as {@link #setValue}
     */
    public void setSecret(int instanceId, @NonNull String key, @NonNull String value,
                          @NonNull VariableDelivery delivery) {
        this.write(instanceId, null, key, VariableKind.SECRET.token(), value, Origin.AUTHORED, delivery);
    }

    /**
     * {@link #setValue} for a value its author already holds (a generated record's environment, a restored backup):
     * a secret shorter than the redaction minimum is stored, since refusing it would fail the deploy or the restore,
     * and a name Hohenheim hands out is stored too, as the record it came from held it as its own.
     */
    void storeValue(@Nullable Integer instanceId, @Nullable Integer environmentId,
                    @NonNull String key, @NonNull String kind, @NonNull String value) {
        this.write(instanceId, environmentId, key, kind, value, Origin.CARRIED, null);
    }

    /** {@link #storeValue} reaching the app as {@code delivery} says (a restored row's own). */
    void storeValue(@Nullable Integer instanceId, @Nullable Integer environmentId, @NonNull String key,
                    @NonNull String kind, @NonNull String value, @NonNull VariableDelivery delivery) {
        this.write(instanceId, environmentId, key, kind, value, Origin.CARRIED, delivery);
    }

    /**
     * Sets one of Hohenheim's own variables of an app ({@link SystemVariables}), the one lane that writes a row marked
     * as Hohenheim's; whatever row of its own the key held before is replaced.
     *
     * @throws IllegalArgumentException for a name that is not Hohenheim's own
     * @throws IllegalStateException when the app holds an authored row of the name, which a grant refuses first
     */
    public void handSystemValue(int instanceId, @NonNull String key, @NonNull VariableKind kind, @NonNull String value,
                                @NonNull VariableDelivery delivery) {
        if (!SystemVariables.isHandedOut(key)) {
            throw new IllegalArgumentException("not a system-owned variable: " + key);
        }
        this.write(instanceId, null, key, kind.token(), value, Origin.SYSTEM, delivery);
    }

    /** Who a write of {@link #write} comes from, which decides the names and rows it may write over. */
    private enum Origin {
        /** A person's (or an operation's) own value: refused under a name Hohenheim hands out. */
        AUTHORED,
        /** A value carried from a record that held it as its own (a restore, a generated record's author). */
        CARRIED,
        /** Hohenheim's own value: the row is marked as Hohenheim's. */
        SYSTEM
    }

    /** @param delivery how the value reaches the app; null keeps what its key held, else its environment */
    private void write(@Nullable Integer instanceId, @Nullable Integer environmentId,
                       @NonNull String key, @NonNull String kind, @NonNull String value, @NonNull Origin origin,
                       @Nullable VariableDelivery delivery) {
        requireVariableAuthority(instanceId);
        if (key.isBlank()) {
            throw Violations.ofField("key", key,
                HohenheimMicrocopy.VIOLATIONS.of("variable_key_required"));
        }
        InstanceVariableModel model = Models.get(InstanceVariableModel.class);
        List<Row> held = rowsForKey(model, instanceId, environmentId, key);
        if (origin == Origin.SYSTEM) {
            for (Row existing : held) {
                if (!SystemVariables.isMarked(existing)) {
                    throw new IllegalStateException("app " + instanceId + " holds its own row of " + key);
                }
            }
        } else {
            refuseMarked(held);
        }
        if (origin == Origin.AUTHORED) {
            SystemVariables.requireAuthorableRow("key", key, held);
        }
        if ((instanceId == null) == (environmentId == null)) {
            throw Violations.ofField("environment_id", environmentId,
                HohenheimMicrocopy.VIOLATIONS.of("variable_one_owner"));
        }
        VariableKind parsed = VariableKind.parse(kind);
        if (parsed == null) {
            throw Violations.ofField("kind", kind,
                HohenheimMicrocopy.VIOLATIONS.of("variable_kind_unknown")
                    .withArg("kind", kind));
        }
        boolean secret = parsed.isSecret();
        if (secret && origin == Origin.AUTHORED) {
            InstanceVariableModel.requireRedactableSecret(value);
        }
        // A value's delivery stays with its key: a secret that never reaches the app's environment is not put there by
        // a later set of its value.
        String delivered = delivery == null || delivery == VariableDelivery.ENVIRONMENT ? null : delivery.token();
        for (Row existing : held) {
            if (delivery == null) {
                delivered = existing.get(InstanceVariableModel.DELIVERY);
            }
        }
        Row row = model.createEmptyRow();
        row.set(InstanceVariableModel.INSTANCE_ID, instanceId);
        row.set(InstanceVariableModel.ENVIRONMENT_ID, environmentId);
        row.set(InstanceVariableModel.KEY, key);
        row.set(InstanceVariableModel.KIND, parsed.token());
        row.set(InstanceVariableModel.DELIVERY, delivered);
        row.set(InstanceVariableModel.SYSTEM_OWNED, origin == Origin.SYSTEM);
        if (secret) {
            row.set(InstanceVariableModel.SECRET_VALUE, value);
            if (instanceId != null) {
                // A secret written while a console streams must start being redacted NOW.
                InstanceConsoles.registerSecret(instanceId, key, value);
            }
        } else {
            row.set(InstanceVariableModel.PLAIN_VALUE, value);
        }
        SystemVariables.judged(() -> {
            for (Row existing : held) {
                model.delete(existing.get(InstanceVariableModel.ID));
            }
            model.save(row);
        });
    }

    /**
     * Take a generated record's {@code environment_variables} out of its settings map.
     *
     * AIDEV-NOTE: the half of the secret-environment lane that runs BEFORE the row is
     * saved: {@code instances.settings} is a plain JSON column, so an environment left in
     * it is a stored plaintext copy of values whose author (a stack service, a preview's
     * source, a release's application) keeps them encrypted. Pair it with
     * {@link #storeSecretEnvironment} once the row has an id.
     *
     * @return the removed environment, empty when the settings carried none
     */
    public static @NonNull Map<String, String> detachEnvironment(@NonNull Map<String, Object> settings) {
        return EnvVars.toMap(settings.remove(InstanceKindFields.ENVIRONMENT_VARIABLES));
    }

    /**
     * Make {@code environment} the WHOLE set of the generated instance's own variable rows,
     * every value SECRET: rows for keys it no longer names are removed, so a key dropped
     * from the source stops reaching the workload. What {@link #valuesFor} merges back at
     * deploy time.
     *
     * AIDEV-NOTE: only for GENERATED records (a release, a stack service, a preview), whose
     * variables are a derived copy of their author's environment. An authored instance's
     * variable rows are the operator's, and this would delete them.
     */
    public void storeSecretEnvironment(int instanceId, @NonNull Map<String, String> environment) {
        InstanceVariableModel model = Models.get(InstanceVariableModel.class);
        for (Row existing : model.findByInstanceId(instanceId)) {
            if (!environment.containsKey(String.valueOf((Object) existing.get(InstanceVariableModel.KEY)))) {
                removeValue(instanceId, null, existing.get(InstanceVariableModel.KEY));
            }
        }
        environment.forEach((key, value) ->
            storeValue(instanceId, null, key, VariableKind.SECRET.token(), value));
    }

    /**
     * Remove one direct value by key from an instance or an environment.
     *
     * @throws Violations {@code instance_not_permitted}, {@code variable_system_owned} for Hohenheim's own row
     * @return whether a row existed for the key
     */
    public boolean removeValue(@Nullable Integer instanceId, @Nullable Integer environmentId,
                               @NonNull String key) {
        requireVariableAuthority(instanceId);
        InstanceVariableModel model = Models.get(InstanceVariableModel.class);
        List<Row> held = rowsForKey(model, instanceId, environmentId, key);
        refuseMarked(held);
        for (Row existing : held) {
            model.delete(existing.get(InstanceVariableModel.ID));
        }
        return !held.isEmpty();
    }

    /**
     * Removes every value of the instance's own, the continuation of a delete with its data whose destroy gate ran at
     * the funnel: a deleted app's variables go with it, its secrets and Hohenheim's own rows among them, and no list
     * names them afterwards.
     */
    static void removeAllOwn(int instanceId) {
        InstanceVariableModel model = Models.get(InstanceVariableModel.class);
        TenantWrites.inAuthorizedOperation(() -> SystemVariables.judged(() -> {
            for (Row existing : model.findByInstanceId(instanceId)) {
                model.delete(existing.get(InstanceVariableModel.ID));
            }
        }));
    }

    /**
     * Removes the rows Hohenheim wrote on the instance itself, trashed instance included, and records each removal on
     * it: what the system handed it and takes back (the sandbox key and address), with no caller's authority over the
     * instance. A row the app authored under the same name stays.
     *
     * @return how many rows it removed
     */
    public static int removeSystemOwned(int instanceId) {
        InstanceVariableModel model = Models.get(InstanceVariableModel.class);
        List<Row> marked = model.find().noCache().where(InstanceVariableModel.INSTANCE_ID.eq(instanceId))
            .where(InstanceVariableModel.SYSTEM_OWNED.eq(true)).all();
        TenantWrites.inAuthorizedOperation(() -> SystemVariables.judged(() -> {
            for (Row existing : marked) {
                model.delete(existing.get(InstanceVariableModel.ID));
                History.event(Models.get(InstanceModel.class), instanceId, Change.fact(
                    HohenheimActivityAction.VARIABLE_DELETED, Map.of(HohenheimActivityAction.VARIABLE_KEY,
                        String.valueOf((Object) existing.get(InstanceVariableModel.KEY)))));
            }
        }));
        return marked.size();
    }

    /**
     * Removes one direct value from an instance and records it on the instance, the one unset every surface runs.
     *
     * @throws Violations {@code instance_not_permitted}, {@code variable_not_found} for a key it holds nothing under
     */
    public void unset(int instanceId, @NonNull String key) {
        if (!this.removeValue(instanceId, null, key)) {
            throw Violations.ofField("key", key, HohenheimMicrocopy.VIOLATIONS.of("variable_not_found"));
        }
        History.event(Models.get(InstanceModel.class), instanceId, Change.fact(
            HohenheimActivityAction.VARIABLE_DELETED, Map.of(HohenheimActivityAction.VARIABLE_KEY, key)));
    }

    /** Records on the instance that one of its variables was set, as every surface's set does once it wrote it. */
    public static void recordSet(int instanceId, @NonNull String key) {
        History.event(Models.get(InstanceModel.class), instanceId, Change.fact(HohenheimActivityAction.VARIABLE_SET,
            Map.of(HohenheimActivityAction.VARIABLE_KEY, key)));
    }

    /**
     * THE capability gate on a direct variable write: {@code config} on the owning
     * instance, asked on the SERVICE so every surface answers to it.
     *
     * AIDEV-NOTE: a variable write IS a config write, and this is the enforcement the
     * automation API shipped without. {@link #applyToSettings} substitutes {@code {{KEY}}}
     * into {@code command} and {@code cloud_init}, so a written variable becomes part of
     * WHAT THE WORKLOAD RUNS at the next deploy -- and view/console/power all reach the
     * same endpoint through InstanceApi's shared visibility resolver, which checks
     * {@code view} alone. Requiring config moves no boundary: a config holder already
     * rewrites {@code settings.command} through the /manage instance entry (InstanceParts.manage), so this enforces
     * the line HohenheimCapabilities.CONFIG already declares rather than drawing a new one. A
     * separate {@code variables} verb was rejected for exactly that reason -- it would add
     * a grant-matrix column carrying authority config already covers.
     *
     * AIDEV-NOTE: ENVIRONMENT-owned values (instanceId null) are deliberately NOT gated
     * here, and that is a statement about THIS method, not a hole: they hang off a
     * project, so there is no instance capability for a service-level gate to ask about.
     * Their gate is PaasApi.visibleEnvironment, which is now ADMIN-ONLY -- the same
     * permission EnvironmentParts.variables()'s panel demands. This note previously said
     * that gate was "project membership AND an API key covering the instance vocabulary";
     * it was, and that was the defect: membership is grant-derived and a scope token only
     * narrows a key, so neither is authority over the instances an environment value
     * reaches through {@link #valuesFor}. Do not reintroduce a per-instance walk here --
     * the affected set is unbounded (instances join an environment after the write) and
     * empty for a fresh environment, so it is vacuous exactly where it must bite.
     *
     * @throws Violations {@code instance_not_permitted}
     */
    private static void requireVariableAuthority(@Nullable Integer instanceId) {
        if (instanceId != null) {
            HohenheimAccess.requireOperationCapability(instanceId, HohenheimCapabilities.CONFIG);
        }
    }

    private static @NonNull List<Row> rowsForKey(@NonNull InstanceVariableModel model,
                                                 @Nullable Integer instanceId,
                                                 @Nullable Integer environmentId,
                                                 @NonNull String key) {
        if (instanceId == null && environmentId == null) {
            return List.of();
        }
        var query = model.find().where(InstanceVariableModel.KEY.eq(key));
        if (instanceId != null) {
            query.where(InstanceVariableModel.INSTANCE_ID.eq(instanceId));
        } else {
            query.where(InstanceVariableModel.ENVIRONMENT_ID.eq(environmentId));
        }
        return query.all();
    }

    /**
     * Every variable value of one instance that reaches its environment, secrets decrypted (the ORM read path owns
     * that): what env injection and file rendering consume. The instance's ENVIRONMENT
     * contributes its values as the baseline and the instance's own row for the same
     * key wins. Null values are omitted, and so is a value delivered as a file or kept ({@link VariableDelivery}).
     */
    public @NonNull Map<String, String> valuesFor(int instanceId) {
        // Trashed included: the boot seal of a trashed engine instance reads these too.
        return valuesOf(instanceId, StoredRows.byId(Models.get(InstanceModel.class), instanceId));
    }

    /** {@link #valuesFor(int)} of an instance whose stored row the caller holds: its environment is read off it. */
    public @NonNull Map<String, String> valuesFor(@NonNull Row instance) {
        return valuesOf(instance.get(InstanceModel.ID), instance);
    }

    private @NonNull Map<String, String> valuesOf(int instanceId, @Nullable Row instance) {
        Map<String, String> values = new LinkedHashMap<>();
        Integer environmentId = instance == null ? null
            : instance.get(InstanceModel.ENVIRONMENT_ID);
        if (environmentId != null) {
            collect(values, Models.get(InstanceVariableModel.class)
                .findByEnvironmentId(environmentId), VariableDelivery::inEnvironment);
        }
        values.putAll(ownValuesFor(instanceId));
        return values;
    }

    /** The values of one instance staged into it as files before it starts ({@link VariableDelivery#FILE}), by key. */
    public @NonNull Map<String, String> filesFor(int instanceId) {
        Map<String, String> values = new LinkedHashMap<>();
        collect(values, Models.get(InstanceVariableModel.class).findByInstanceId(instanceId),
            VariableDelivery::asFile);
        return values;
    }

    /** @return the value one of the instance's own rows holds under {@code key}, however it is delivered; null for none */
    public @Nullable String heldValue(int instanceId, @NonNull String key) {
        Map<String, String> values = new LinkedHashMap<>();
        collect(values, rowsForKey(Models.get(InstanceVariableModel.class), instanceId, null, key), delivery -> true);
        return values.get(key);
    }

    /** @return the value of the row Hohenheim wrote under {@code key} on the instance, never an authored one's */
    public @Nullable String systemValue(int instanceId, @NonNull String key) {
        List<Row> marked = new ArrayList<>();
        for (Row row : rowsForKey(Models.get(InstanceVariableModel.class), instanceId, null, key)) {
            if (SystemVariables.isMarked(row)) {
                marked.add(row);
            }
        }
        Map<String, String> values = new LinkedHashMap<>();
        collect(values, marked, delivery -> true);
        return values.get(key);
    }

    /** @return the value one of the instance's own rows keeps under {@code key} and never delivers; null for none */
    public @Nullable String keptValue(int instanceId, @NonNull String key) {
        Map<String, String> values = new LinkedHashMap<>();
        collect(values, rowsForKey(Models.get(InstanceVariableModel.class), instanceId, null, key),
            delivery -> delivery == VariableDelivery.KEPT);
        return values.get(key);
    }

    /**
     * Moves the instance's own row of {@code key} onto {@code delivery}, its value untouched: Hohenheim's follow of a
     * key whose delivery its code owns (a KDC's master key), asked of no caller.
     *
     * @return whether a row moved
     */
    public static boolean deliver(int instanceId, @NonNull String key, @NonNull VariableDelivery delivery) {
        InstanceVariableModel model = Models.get(InstanceVariableModel.class);
        boolean moved = false;
        for (Row row : rowsForKey(model, instanceId, null, key)) {
            if (VariableDelivery.of(row.get(InstanceVariableModel.DELIVERY)) != delivery) {
                // The value's columns are not written: a secret stays as it is encrypted.
                model.find().where(InstanceVariableModel.ID.eq(row.get(InstanceVariableModel.ID)))
                    .assign(InstanceVariableModel.DELIVERY,
                        delivery == VariableDelivery.ENVIRONMENT ? null : delivery.token())
                    .updateAll();
                moved = true;
            }
        }
        return moved;
    }

    /**
     * The values of one instance's own rows alone, never its environment's: what a game package's asks may name, so
     * a package (an app manager may write one) never sends a value set on the environment by somebody else.
     */
    public @NonNull Map<String, String> ownValuesFor(int instanceId) {
        Map<String, String> values = new LinkedHashMap<>();
        collect(values, Models.get(InstanceVariableModel.class).findByInstanceId(instanceId),
            VariableDelivery::inEnvironment);
        return values;
    }

    /** The values of one environment alone (admin surfaces, tests). */
    public @NonNull Map<String, String> valuesForEnvironment(int environmentId) {
        Map<String, String> values = new LinkedHashMap<>();
        collect(values, Models.get(InstanceVariableModel.class)
            .findByEnvironmentId(environmentId), VariableDelivery::inEnvironment);
        return values;
    }

    private static void collect(@NonNull Map<String, String> into, @NonNull Iterable<Row> rows,
                                @NonNull Predicate<VariableDelivery> delivered) {
        for (Row row : rows) {
            if (!delivered.test(VariableDelivery.of(row.get(InstanceVariableModel.DELIVERY)))) {
                continue;
            }
            String key = row.get(InstanceVariableModel.KEY);
            // Fail closed: a kind nobody recognizes reads the ENCRYPTED carrier, never a
            // plaintext column that a drifted row might have filled.
            boolean secret = VariableKind.of(row.get(InstanceVariableModel.KIND)).isSecret();
            String value = secret
                ? row.get(InstanceVariableModel.SECRET_VALUE)
                : row.get(InstanceVariableModel.PLAIN_VALUE);
            if (key != null && value != null) {
                into.put(key, value);
            }
        }
    }

    /**
     * THE list view of variable rows: key, kind, and the value ONLY of a plain row.
     *
     * AIDEV-NOTE: a secret's value has NO representation here, deliberately: a read that echoes a stored secret makes
     * every CI log, shell history, proxy cache and assistant transcript a leak. Secrets are write-only: {@code set}
     * says one is stored, and env injection is the only reader. The API's variable list and the variable list
     * operation both read this.
     */
    public static @NonNull List<InstanceVariableOperations.Variable> listed(@NonNull List<Row> rows) {
        List<InstanceVariableOperations.Variable> variables = new ArrayList<>();
        for (Row row : rows) {
            // Fail closed: a kind nobody recognizes reads as a SECRET, value withheld.
            VariableKind kind = VariableKind.of(row.get(InstanceVariableModel.KIND));
            String key = String.valueOf((Object) row.get(InstanceVariableModel.KEY));
            boolean marked = SystemVariables.isMarked(row);
            if (kind.isSecret()) {
                String stored = row.get(InstanceVariableModel.SECRET_VALUE);
                variables.add(new InstanceVariableOperations.Variable(key, kind, null,
                    stored != null && !stored.isEmpty(), marked));
            } else {
                // Hohenheim's own row shows by its name and that fact alone.
                String value = marked ? null : row.get(InstanceVariableModel.PLAIN_VALUE);
                boolean set = row.get(InstanceVariableModel.PLAIN_VALUE) != null;
                variables.add(new InstanceVariableOperations.Variable(key, kind, value, set, marked));
            }
        }
        return variables;
    }

    /**
     * Sets one PLAIN value on an instance, the variable operation's write: a key that holds a secret is refused,
     * never silently turned plain, since nobody could tell the secret was lost.
     *
     * AIDEV-NOTE: the refusal lives in this lane alone; the v1 API's set keeps replacing whatever the key holds
     * ({@link #setValue}), as it always did.
     *
     * @throws Violations {@code variable_holds_secret}, plus every refusal of {@link #setValue}
     */
    public void setPlainValue(int instanceId, @NonNull String key, @NonNull String value) {
        requireVariableAuthority(instanceId);
        List<Row> held = rowsForKey(Models.get(InstanceVariableModel.class), instanceId, null, key);
        refuseMarked(held);
        for (Row existing : held) {
            if (VariableKind.of(existing.get(InstanceVariableModel.KIND)).isSecret()) {
                throw Violations.ofField("key", key, HohenheimMicrocopy.VIOLATIONS.of("variable_holds_secret"));
            }
        }
        requireAnswerable(instanceId, key, value);
        this.setValue(instanceId, null, key, VariableKind.PLAIN.token(), value);
    }

    /**
     * A key the app's template asks as a question takes what that question's entry takes beside the app's other
     * answers, as the create from the template judged it: one rule for both ways a value reaches the app (a choice
     * outside the declared options is refused by both, unless another answer opens it).
     *
     * @throws Violations the question's entry's refusal, naming the key
     */
    private void requireAnswerable(int instanceId, @NonNull String key, @NonNull String value) {
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        if (instance == null) {
            return;
        }
        Map<String, Object> answers = new LinkedHashMap<>(this.startEnvironment(instance));
        answers.put(key, value);
        for (Row question : InstanceStartup.questionsOf(instance)) {
            if (key.equals(question.get(InstanceTemplateVariableModel.KEY)) && !handlerOf(question).isSecretValue()) {
                answered(question, value, answers);
            }
        }
    }

    /**
     * One answer as its question's entry takes it beside the app's other answers, which may decide what it takes (a
     * choice open while another question holds a given answer).
     *
     * @param answers the app's answers by key, this question's among them or not
     * @return the typed answer
     * @throws Violations the entry's refusal, naming the question's key
     */
    static @Nullable Object answered(@NonNull Row question, @Nullable Object value,
                                     @NonNull Map<String, ?> answers) {
        String key = question.get(InstanceTemplateVariableModel.KEY);
        FormEntry entry = handlerOf(question).buildEntry(key, key, null, false,
            RawValues.map(question.get(InstanceTemplateVariableModel.SETTINGS)));
        return SubmittedValueCoercion.coerceEntryOrThrow(entry, value, null, new LinkedHashMap<>(answers));
    }

    /**
     * Has the server make a secret value for one key the instance holds no value under, as a template's generated
     * secret is made; never over a value, which nobody could get back once replaced.
     *
     * @throws Violations {@code variable_holds_value}, plus every refusal of {@link #setValue}
     */
    public void generateSecret(int instanceId, @NonNull String key) {
        requireVariableAuthority(instanceId);
        List<Row> rows = rowsForKey(Models.get(InstanceVariableModel.class), instanceId, null, key);
        refuseMarked(rows);
        for (InstanceVariableOperations.Variable held : listed(rows)) {
            if (held.set()) {
                throw Violations.ofField("key", key, HohenheimMicrocopy.VIOLATIONS.of("variable_holds_value"));
            }
        }
        this.setValue(instanceId, null, key, VariableKind.SECRET.token(),
            SecureTokens.randomToken(SecretVariableType.generateBytes(Map.of())));
    }

    /**
     * The deploy-facing view of an instance's settings with its variables applied:
     * variables merge into {@code environment_variables} (variable wins over the
     * baseline) and {@code {{KEY}}} tokens substitute inside {@code command} and
     * {@code cloud_init}, nowhere else.
     *
     * AIDEV-NOTE: substitution deliberately does NOT touch {@code image}/{@code tag}.
     * InstanceImagePolicy compares those columns verbatim against the approved
     * template's, so a substitutable image would let a variable value change the
     * effective image while the comparison still passes -- the exact laundering the
     * gate exists to refuse.
     *
     * AIDEV-NOTE: THREE layers, in this order: the derived baseline, then the settings'
     * own {@code environment_variables}, then the declared variables. Anything the
     * operator authored therefore overrides an attached database's derived family, which
     * is the SAME order the site lane documents at {@code SiteInstances}
     * ("injected database variables first, operator-authored ones override"). One rule
     * across both tiers, and the safe direction: attaching a database can never clobber a
     * value the workload already depends on.
     *
     * @param declared the instance's (and its environment's) own variable values
     * @param derived  values derived at resolve time and stored NOWHERE -- an attached
     *                 managed database's connection family
     */
    public @NonNull Map<String, Object> applyToSettings(@NonNull Map<String, Object> settings,
                                                        @NonNull Map<String, String> declared,
                                                        @NonNull Map<String, String> derived) {
        if (declared.isEmpty() && derived.isEmpty()) {
            return settings;
        }
        Map<String, Object> applied = new LinkedHashMap<>(settings);

        Map<String, String> substitutions = layered(derived, declared);
        Map<String, String> env = new LinkedHashMap<>(derived);
        if (settings.get(InstanceKindFields.ENVIRONMENT_VARIABLES) instanceof Map<?, ?> baseline) {
            // A settings value may name a variable ({{KEY}}), as a command or a config file may: a template's
            // APP_SECRET={{SHARED_SECRET}} gives the container that variable's value under the image's own name.
            baseline.forEach((name, value) -> {
                if (name != null && value != null) {
                    env.put(String.valueOf(name), substitute(String.valueOf(value), substitutions));
                }
            });
        }
        env.putAll(declared);
        applied.put(InstanceKindFields.ENVIRONMENT_VARIABLES, env);

        if (settings.get("command") instanceof String command && !command.isEmpty()) {
            applied.put("command", substitute(command, substitutions));
        }
        // Cloud-init user-data is CONTENT like a config file, so it takes the same
        // {{KEY}} substitution (secret variables included) -- never image/tag, which
        // the image policy compares verbatim.
        if (settings.get("cloud_init") instanceof String cloudInit && !cloudInit.isEmpty()) {
            applied.put("cloud_init", substitute(cloudInit, substitutions));
        }
        // A published port's container part may name a variable (PublishedPort): the port the server listens on
        // follows its answer, as itzg's SERVER_PORT moves its server-port and its health check alike.
        if (settings.get(PublishedPort.FIELD) instanceof Map<?, ?> ports && !ports.isEmpty()) {
            Map<String, Object> resolved = new LinkedHashMap<>();
            ports.forEach((name, spec) -> resolved.put(String.valueOf(name),
                spec instanceof String text ? substitute(text, substitutions) : spec));
            applied.put(PublishedPort.FIELD, resolved);
        }
        return applied;
    }

    /** @return the environment the app gets at its next start, secrets included: the deploy's own layering */
    public @NonNull Map<String, String> startEnvironment(@NonNull Row instance) {
        Map<String, Object> applied = this.applyToSettings(InstanceModel.settingsOf(instance),
            this.valuesFor(instance.get(InstanceModel.ID)), Map.of());
        Map<String, String> environment = new LinkedHashMap<>();
        RawValues.map(applied.get(InstanceKindFields.ENVIRONMENT_VARIABLES))
            .forEach((key, value) -> environment.put(key, value == null ? null : String.valueOf(value)));
        return environment;
    }

    /**
     * The substitution view a deploy renders {@code {{KEY}}} tokens from: derived values
     * underneath, declared values on top.
     */
    public static @NonNull Map<String, String> layered(@NonNull Map<String, String> derived,
                                                       @NonNull Map<String, String> declared) {
        if (derived.isEmpty()) {
            return declared;
        }
        Map<String, String> layered = new LinkedHashMap<>(derived);
        layered.putAll(declared);
        return layered;
    }

    /** Replace every {@code {{KEY}}} token with its variable value (missing keys stay verbatim). */
    public static @NonNull String substitute(@NonNull String text,
                                             @NonNull Map<String, String> variables) {
        String result = text;
        for (Map.Entry<String, String> variable : variables.entrySet()) {
            result = result.replace("{{" + variable.getKey() + "}}", variable.getValue());
        }
        return result;
    }

    /**
     * @throws Violations when the declared type has no registered handler
     */
    static @NonNull VariableTypeHandler handlerOf(@NonNull Row declared) {
        String type = declared.get(InstanceTemplateVariableModel.TYPE);
        VariableTypeHandler handler = VariableTypes.getHandler(type);
        if (handler == null) {
            throw Violations.ofField("type", type,
                HohenheimMicrocopy.VIOLATIONS.of("variable_type_unknown")
                    .withArg("type", String.valueOf(type)));
        }
        return handler;
    }
}
