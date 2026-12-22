package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * THE substrate every product tier that OWNS instances shares: the GeneratedRows
 * attribution guard on {@link InstanceModel}, the refusal that keeps a
 * {@link InstanceKindHandler#generatedOnly() generated-only} kind unwritable outside its
 * owning tier's system scope, the scope entry itself, and the owned-row lookups.
 *
 * The canonical relation this implements: the INSTANCE
 * TIER IS the runtime-resource contract, and a product record (a Site, a managed
 * Database) stays a product record that OWNS its runtime through
 * {@code instances.generated_for_model/_for_id}. Ownership itself stays grant-derived --
 * the attribution is a structural parent link, never an owner column.
 *
 * AIDEV-NOTE: this class exists because the second tier to lower (managed databases)
 * would otherwise have copied SiteInstances' install/scope/lookup trio verbatim, which
 * is the four-copies-of-the-discipline outcome a narrower abstraction was rejected
 * to avoid. The tier-SPECIFIC parts (what a release is, what converge means) stay in
 * SiteInstances and DatabaseInstances; only the attribution mechanics live here.
 *
 * AIDEV-NOTE: {@code instances.owner_app_id} is no such attribution and no tenant ownership: it links an app's
 * computer (a sandbox of the computer tier) to the app it was made for, so the app's key reaches it, its moves and
 * backups follow the app and it goes with the app's removal. It grants no person anything, is written by Computers
 * alone (Computers.requireConfined), and a computer is no generated row: an operator works it as any Incus guest.
 */
public final class OwnedInstances {

    private static volatile boolean installed;

    private OwnedInstances() {
    }

    private static final GeneratedRows.Columns COLUMNS = new GeneratedRows.Columns(InstanceModel.GENERATED_BY,
        InstanceModel.GENERATED_FOR_MODEL, InstanceModel.GENERATED_FOR_ID, InstanceModel.GENERATED_AT);

    private static final String READ_ONLY_KEY = "instance_generated_readonly";

    /**
     * Install the ownership funnel on the instance write pipeline (MODULES stage): the
     * GeneratedRows attribution guard plus the generated-only kind refusal. Idempotent,
     * because more than one owning tier calls it.
     */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        GeneratedRows.installGuards(InstanceModel.SCHEMA, InstanceModel.class, COLUMNS,
            READ_ONLY_KEY, "instance_generated_attribution");
        InstanceModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            // Judged on a create, or an update writing the kind or the host (Row.isWritten, never what the row
            // carries: a narrow save hands its hooks the whole stored record).
            if (row == null || GeneratedRows.inSystemScope() || !context.isCreate()
                    && !row.isWritten(InstanceModel.KIND) && !row.isWritten(InstanceModel.HOST_ID)) {
                return;
            }
            // The refusal itself lives in InstanceKinds, beside the OFFER derived from the
            // same generatedOnly() declaration -- this hook is the authoritative gate but
            // deliberately not a second copy of the rule.
            InstanceKinds.requireAuthorable(row.get(InstanceModel.KIND));
            // A soft delete or an unrelated edit writes neither kind nor host, so a record whose host has
            // since changed runtime stays editable and deletable.
            requireHostRuntime(row);
        });
    }

    /**
     * Refuse removing a generated instance outside its owner's scope, by the guard's own rule,
     * before a destroy touches its workload: the trash write's refusal comes after the teardown.
     *
     * @throws Violations {@code instance_generated_readonly}
     */
    public static void requireRemovable(@NonNull Row instance) {
        GeneratedRows.requireRemovable(COLUMNS, instance, READ_ONLY_KEY);
    }

    /**
     * Refuse a kind pointed at a host that does not run the runtime it requires, at SAVE
     * time rather than only at deploy.
     *
     * AIDEV-NOTE: the comparison is InstanceKinds', not a second copy -- this hook only
     * decides WHICH host and kind are being asked about. It reads the whole row, so the
     * CMS update lane's PARTIAL coerced map is a non-issue: the sibling the operator did
     * not touch is already on the row being validated. A host id naming no row is skipped
     * on purpose, matching {@code InstanceService.resolve}, which folds an absent host
     * onto the local daemon.
     */
    private static void requireHostRuntime(@NonNull Row row) {
        Object declaredHost = row.get(InstanceModel.HOST_ID.getName());
        InstanceKindHandler handler = InstanceKinds.handlerOf(row);
        if (declaredHost == null || handler == null) {
            return;
        }
        int serverId = HostModel.canonicalHostId(declaredHost);
        Row server = Models.get(HostModel.class).findById(serverId);
        if (server == null) {
            return;
        }
        InstanceKinds.requireRuntimeMatch(HostModel.nameOf(serverId),
            HostModel.runtimeOf(server), handler.supportedRuntimes());
    }

    /** A scope body that may fail the way the write it wraps fails. */
    @FunctionalInterface
    public interface ScopedWork<T> {
        T run() throws Exception;
    }

    /**
     * Run {@code work} inside the owning record's GeneratedRows attribution scope, so
     * every instance row written inside is stamped {@code (source, model, id)} and the
     * instance-tier tenant gates judge it as the system consequence it is.
     */
    public static <T> T inScope(@NonNull String source, @NonNull Identifier model, int recordId,
                                @NonNull ScopedWork<T> work) throws Exception {
        Object[] result = new Object[1];
        GeneratedRows.as(new GeneratedRows.Attribution(source, model.toString(), recordId),
            () -> result[0] = work.run());
        @SuppressWarnings("unchecked")
        T value = (T) result[0];
        return value;
    }

    /** {@link #inScope} for callers with no checked exceptions to surface. */
    public static void inScopeUnchecked(@NonNull String source, @NonNull Identifier model,
                                        int recordId, @NonNull Runnable work) {
        try {
            inScope(source, model, recordId, () -> {
                work.run();
                return null;
            });
        } catch (RuntimeException | Error unchecked) {
            throw unchecked;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Every live instance owned by one product record, newest first. */
    public static @NonNull List<Row> ownedBy(@NonNull Identifier model, int recordId) {
        return Models.get(InstanceModel.class).find()
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(model.toString()))
            .where(InstanceModel.GENERATED_FOR_ID.eq(recordId))
            .orderBy(InstanceModel.ID, SortOrder.DESC)
            .all();
    }

    /** The single live instance owned by one product record (newest wins), or null. */
    public static @Nullable Row soleOwnedBy(@NonNull Identifier model, int recordId) {
        return soleOwnedAmong(model, List.of(recordId)).get(recordId);
    }

    /**
     * {@link #soleOwnedBy} for many records of one product model at once: the newest live instance each owns, in one
     * grouped read (a page of databases asks it once, never once per row).
     *
     * @return record id to its newest live instance; a record that owns none is absent
     */
    public static @NonNull Map<Integer, Row> soleOwnedAmong(@NonNull Identifier model,
                                                           @NonNull Collection<Integer> recordIds) {
        return Models.get(InstanceModel.class).find()
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(model.toString()))
            .orderBy(InstanceModel.ID, SortOrder.DESC).firstOfEach(InstanceModel.GENERATED_FOR_ID, recordIds);
    }

    /**
     * THE stored-row answer to "whose workload is this": the manage-grant subjects of the
     * OWNING product record when the row carries an attribution, else of the instance
     * record itself. The empty set is the operator.
     *
     * AIDEV-NOTE: the stored twin of {@code InstanceQuota.creationOwnerPackOf}, which asks the
     * same question about a write in flight (from the ambient GeneratedRows attribution)
     * rather than about a record that exists. Two derivations of "who owns this workload"
     * that could disagree is exactly what the QUOTA_BUCKET note warns about, so this one
     * reads GRANTS, never the charged bucket -- a bucket is bookkeeping, and grants added
     * after create move ownership without moving it.
     *
     * @return the manage subjects, or null when grants are unreadable (callers fail closed)
     */
    public static @Nullable Set<String> ownerSubjectsOf(@NonNull Row instance) {
        Owner owner = ownerOf(instance);
        return owner == null ? Set.of() : HohenheimAccess.manageSubjectsOf(owner.model(), owner.id());
    }

    /**
     * {@link #ownerSubjectsOf} of many instances, the grants of each owning model read once for all of them.
     *
     * @return per instance (by identity), its owner's manage subjects, null where grants are unreadable
     */
    static @NonNull Map<Row, @Nullable Set<String>> ownerSubjectsOfAll(@NonNull Collection<Row> instances) {
        Map<Row, Owner> owners = new IdentityHashMap<>();
        Map<Identifier, Set<Object>> idsByModel = new LinkedHashMap<>();
        for (Row instance : instances) {
            Owner owner = ownerOf(instance);
            if (owner != null) {
                owners.put(instance, owner);
                idsByModel.computeIfAbsent(owner.model(), model -> new LinkedHashSet<>()).add(owner.id());
            }
        }
        Map<Identifier, @Nullable Map<String, Set<String>>> read = new HashMap<>();
        idsByModel.forEach((model, ids) -> read.put(model, HohenheimAccess.manageSubjectsOfAll(model, ids)));
        Map<Row, @Nullable Set<String>> subjects = new IdentityHashMap<>();
        for (Row instance : instances) {
            Owner owner = owners.get(instance);
            Map<String, Set<String>> ofModel = owner == null ? null : read.get(owner.model());
            subjects.put(instance, owner == null ? Set.of()
                : ofModel == null ? null : ofModel.get(String.valueOf(owner.id())));
        }
        return subjects;
    }

    /** The record whose manage grants own a workload: the product record it was made for, else itself. */
    private record Owner(@NonNull Identifier model, @NonNull Object id) {
    }

    /** @return the record owning this instance ({@link #ownerSubjectsOf}), null for an unsaved one of no owner */
    private static @Nullable Owner ownerOf(@NonNull Row instance) {
        String ownerModel = instance.get(InstanceModel.GENERATED_FOR_MODEL);
        Integer ownerId = instance.get(InstanceModel.GENERATED_FOR_ID);
        if (ownerModel != null && ownerId != null) {
            Identifier model = Identifier.tryParse(ownerModel);
            if (model != null) {
                return new Owner(model, ownerId);
            }
        }
        Integer id = instance.get(InstanceModel.ID);
        return id == null ? null : new Owner(InstanceModel.MODEL_ID, id);
    }

    /**
     * The record a reader knows an app by.
     *
     * @param id null for an unsaved app
     */
    public record Known(@NonNull Identifier model, @Nullable Integer id, @NonNull String name) {

        /** @return its code, null for a record that has none */
        public @Nullable String code() {
            return this.id == null ? null : RecordCodes.codeUnjudged(this.model, String.valueOf(this.id));
        }

        /** @return its name and code, as "mysql-websites (DE110)"; its name alone where it has no code */
        public @NonNull String said() {
            String code = this.code();
            return code == null ? this.name : this.name + " (" + code + ")";
        }
    }

    /**
     * THE answer to "which record does a reader know this app by", for every sentence that names one: the database
     * server or database whose engine it is, else the app itself.
     *
     * AIDEV-NOTE: an engine's own app code and its name ("dbengine-mysql-websites") name a record its reader can
     * neither read nor act on (R9 N4, R10 Q2); a refusal, a failure and a read name the owner by its code instead.
     */
    public static @NonNull Known knownAs(@NonNull Row instance) {
        return knownAsAll(List.of(instance)).get(0);
    }

    /** @return {@link Known#code} of each record, one read of the codes per model; null where it has none */
    public static @NonNull List<String> codesOf(@NonNull List<Known> known) {
        Map<Identifier, Set<String>> keys = new HashMap<>();
        for (Known each : known) {
            if (each.id() != null) {
                keys.computeIfAbsent(each.model(), model -> new LinkedHashSet<>()).add(String.valueOf(each.id()));
            }
        }
        Map<Identifier, Map<String, String>> codes = new HashMap<>();
        keys.forEach((model, ids) -> codes.put(model, RecordCodes.codesUnjudged(model, ids)));
        List<String> said = new ArrayList<>();
        for (Known each : known) {
            said.add(each.id() == null ? null
                : codes.getOrDefault(each.model(), Map.of()).get(String.valueOf(each.id())));
        }
        return said;
    }

    /**
     * {@link #knownAs} of many apps, the database servers and databases they serve read once for them all.
     *
     * @return each app's record, in the order given
     */
    public static @NonNull List<Known> knownAsAll(@NonNull List<Row> instances) {
        Map<Identifier, Set<Integer>> owners = new HashMap<>();
        for (Row instance : instances) {
            Identifier ownerModel = Identifier.tryParse(instance.get(InstanceModel.GENERATED_FOR_MODEL));
            Integer ownerId = instance.get(InstanceModel.GENERATED_FOR_ID);
            if (ownerId != null && (DatabaseEngineModel.MODEL_ID.equals(ownerModel)
                    || DatabaseModel.MODEL_ID.equals(ownerModel))) {
                owners.computeIfAbsent(ownerModel, model -> new LinkedHashSet<>()).add(ownerId);
            }
        }
        Map<Integer, String> servers = new HashMap<>();
        if (owners.containsKey(DatabaseEngineModel.MODEL_ID)) {
            for (Row server : Models.get(DatabaseEngineModel.class).find()
                    .where(DatabaseEngineModel.ID.in(owners.get(DatabaseEngineModel.MODEL_ID))).all()) {
                servers.put(server.get(DatabaseEngineModel.ID), String.valueOf((Object) server.get(
                    DatabaseEngineModel.NAME)));
            }
        }
        Map<Integer, String> databases = new HashMap<>();
        if (owners.containsKey(DatabaseModel.MODEL_ID)) {
            for (Row database : Models.get(DatabaseModel.class).find()
                    .where(DatabaseModel.ID.in(owners.get(DatabaseModel.MODEL_ID))).all()) {
                databases.put(database.get(DatabaseModel.ID),
                    String.valueOf((Object) database.get(DatabaseModel.NAME)));
            }
        }
        List<Known> known = new ArrayList<>(instances.size());
        for (Row instance : instances) {
            Identifier ownerModel = Identifier.tryParse(instance.get(InstanceModel.GENERATED_FOR_MODEL));
            Integer ownerId = instance.get(InstanceModel.GENERATED_FOR_ID);
            Map<Integer, String> names = ownerId == null ? null : DatabaseEngineModel.MODEL_ID.equals(ownerModel)
                ? servers : DatabaseModel.MODEL_ID.equals(ownerModel) ? databases : null;
            known.add(names == null
                ? new Known(InstanceModel.MODEL_ID, instance.get(InstanceModel.ID),
                    String.valueOf((Object) instance.get(InstanceModel.NAME)))
                : new Known(Objects.requireNonNull(ownerModel), ownerId,
                    names.getOrDefault(ownerId, String.valueOf(ownerId))));
        }
        return known;
    }

    /**
     * The managed databases each database engine among these apps serves: a dedicated engine its one database, a
     * database server's engine every database on that server; an app that is no engine is absent. Read in one
     * statement for them all.
     *
     * @return per app id, its databases, by name
     */
    public static @NonNull Map<Integer, List<Row>> databasesServedBy(@NonNull Collection<Row> instances) {
        Map<Integer, Integer> dedicated = new HashMap<>();
        Map<Integer, Integer> servers = new HashMap<>();
        for (Row instance : instances) {
            Identifier ownerModel = Identifier.tryParse(instance.get(InstanceModel.GENERATED_FOR_MODEL));
            Integer ownerId = instance.get(InstanceModel.GENERATED_FOR_ID);
            if (ownerId == null) {
                continue;
            }
            if (DatabaseModel.MODEL_ID.equals(ownerModel)) {
                dedicated.put(instance.get(InstanceModel.ID), ownerId);
            } else if (DatabaseEngineModel.MODEL_ID.equals(ownerModel)) {
                servers.put(instance.get(InstanceModel.ID), ownerId);
            }
        }
        if (dedicated.isEmpty() && servers.isEmpty()) {
            return Map.of();
        }
        List<Criteria> either = new ArrayList<>();
        if (!dedicated.isEmpty()) {
            either.add(DatabaseModel.ID.in(dedicated.values()));
        }
        if (!servers.isEmpty()) {
            either.add(Criteria.and(DatabaseModel.ENGINE_ID.in(servers.values()),
                DatabaseModel.PLACEMENT.eq(DatabaseModel.PLACEMENT_SHARED)));
        }
        List<Row> databases = Models.get(DatabaseModel.class).find().where(Criteria.or(either.toArray(Criteria[]::new)))
            .orderBy(DatabaseModel.NAME, SortOrder.ASC).all();
        Map<Integer, List<Row>> served = new LinkedHashMap<>();
        dedicated.forEach((app, database) -> served.put(app, databases.stream()
            .filter(row -> database.equals(row.get(DatabaseModel.ID))).toList()));
        servers.forEach((app, server) -> served.put(app, databases.stream()
            .filter(row -> DatabaseModel.isShared(row) && server.equals(row.get(DatabaseModel.ENGINE_ID))).toList()));
        return served;
    }

    /**
     * Whether this workload answers to a TENANT rather than to the operator -- the
     * question every posture and placement gate is actually about.
     *
     * AIDEV-NOTE: this is NOT {@code handler.tenantAuthored()}, and the difference is the
     * defect it was written for. tenantAuthored is a property of the KIND (may a tenant
     * write this record at all); a database engine, a site release container and a stack
     * service are all operator-authored kinds that a TENANT owns through the product
     * record above them. Gating the deploy-time posture check on the kind meant those
     * workloads were posture-checked once at placement and never again -- so a host whose
     * posture regressed, or whose shared-kernel acknowledgement was withdrawn, kept
     * redeploying tenant workloads onto itself. The posture doctrine is about the RISK a
     * tenant is exposed to, which the authoring tier does not change.
     *
     * Fails CLOSED: unreadable grants count as tenant-attributed, so an unreadable answer
     * runs the gate rather than skipping it.
     */
    public static boolean isTenantAttributed(@NonNull Row instance) {
        return attributed(ownerSubjectsOf(instance));
    }

    /** @return whether these owner subjects attribute a workload to a tenant: any, or unreadable (fail closed) */
    private static boolean attributed(@Nullable Set<String> owner) {
        return owner == null || !owner.isEmpty();
    }

    /**
     * Whether deploying this workload runs the host placement gate.
     *
     * AIDEV-NOTE: the gate asks whether the WORKLOAD is tenant-attributed, never whether
     * the KIND is tenant-authored, and the difference was a real hole. A managed database's
     * engine, a site's release container and a stack service are operator-AUTHORED kinds
     * that a TENANT owns through the product record above them ({@link #isTenantAttributed}
     * reads that ownership from grants). They are posture-checked once, at placement, and
     * gating the redeploy on tenantAuthored() meant they were never checked again -- so a
     * host whose posture regressed, whose shared-kernel acknowledgement was withdrawn or
     * whose kernel lane stopped proving itself kept taking tenant workloads back. An
     * operator-OWNED workload still skips it, which is the exemption the flag was for.
     *
     * It lives here rather than on the kind SPI so the grants dependency stays out of it,
     * and it is shared so the deploy lane and the page EXPLAINING that lane cannot disagree
     * about which workloads are even gated.
     */
    public static boolean isPlacementGated(@NonNull InstanceKindHandler handler,
                                           @NonNull Row instance) {
        return placementGated(handler, () -> isTenantAttributed(instance));
    }

    /** {@link #isPlacementGated} asking the ownership only of a kind no tenant authors. */
    private static boolean placementGated(@NonNull InstanceKindHandler handler,
                                          @NonNull BooleanSupplier tenantAttributed) {
        return handler.tenantAuthored() || tenantAttributed.getAsBoolean();
    }

    /**
     * Why this instance's next start or deploy will be refused by its host, or null: the deploy lane's OWN gate
     * (HostAdmission.instancePlacementRefusal) behind the deploy lane's OWN predicate ({@link #isPlacementGated}), so
     * the overview's notice, the power buttons' availability and the refusal itself cannot drift.
     *
     * AIDEV-NOTE: it explains DECLARED preconditions only; controller contention is a runtime event and stays a toast.
     * The catch is not decoration: InstanceMigrations records that ONE unaddressable host used to 500 the whole
     * migrate page, and a bad host record must never kill an instance's landing page or a list of its buttons.
     */
    public static @Nullable Microcopy placementRefusal(@NonNull Row instance) {
        return Placements.of(List.of(instance)).refusalOf(instance);
    }

    /**
     * The placement answers of one page of instances: every host they name read once, the workloads on the dedicated
     * ones among those hosts read once for all of them (the only hosts whose answer reads them), and each host's answer
     * asked once per isolation and bucket (everything the gate reads), so a page reads as many statements for one
     * host as for many.
     */
    public static final class Placements {

        private final List<Row> instances;
        private final Map<String, Optional<Microcopy>> asked = new HashMap<>();
        private @Nullable Map<Integer, Row> hosts;
        private @Nullable Map<Integer, List<Row>> residents;
        private @Nullable Set<Integer> residentsAsked;
        private @Nullable Map<Row, @Nullable Set<String>> owners;

        private Placements(@NonNull List<Row> instances) {
            this.instances = instances;
        }

        /** @param instances the page's instances, whose hosts are read together on the first question */
        public static @NonNull Placements of(@NonNull Collection<Row> instances) {
            return new Placements(List.copyOf(instances));
        }

        /** {@link OwnedInstances#placementRefusal(Row)} of one of the page's instances, a bad host record read as none. */
        public @Nullable Microcopy refusalOf(@NonNull Row instance) {
            try {
                InstanceKindHandler handler = InstanceKinds.handlerOf(instance);
                // An unknown kind is its own story, and resolving it would throw here.
                if (handler == null || !placementGated(handler, () -> this.tenantAttributed(instance))) {
                    return null;
                }
                String bucket = instance.get(InstanceModel.QUOTA_BUCKET);
                String key = instance.get(InstanceModel.HOST_ID) + "|" + handler.isolation() + "|" + bucket;
                return this.asked.computeIfAbsent(key, ignored -> {
                    Row server = this.serverOf(instance);
                    int serverId = server.get(HostModel.ID);
                    return Optional.ofNullable(HostAdmission.instancePlacementRefusal(server, handler.isolation(),
                        bucket, () -> this.residentsOn(serverId)));
                }).orElse(null);
            } catch (RuntimeException failed) {
                return null;
            }
        }

        /**
         * {@link #isTenantAttributed} of one of the page's instances, the owners of every one read on the first
         * question; one beyond the page alone.
         */
        private boolean tenantAttributed(@NonNull Row instance) {
            if (this.owners == null) {
                this.owners = ownerSubjectsOfAll(this.instances);
            }
            return attributed(this.owners.containsKey(instance) ? this.owners.get(instance)
                : ownerSubjectsOf(instance));
        }

        /**
         * {@link OwnedInstances#placementHost} of one of the page's instances.
         *
         * @throws IllegalArgumentException when the instance names a host that does not exist
         */
        public int hostOf(@NonNull Row instance) {
            return this.serverOf(instance).get(HostModel.ID);
        }

        /** @return the server record of one of the page's instances, null when it names one that does not exist */
        public @Nullable Row serverRowOf(@NonNull Row instance) {
            try {
                return this.serverOf(instance);
            } catch (IllegalArgumentException gone) {
                return null;
            }
        }

        /** @throws IllegalArgumentException when the instance names a host that does not exist */
        private @NonNull Row serverOf(@NonNull Row instance) {
            Integer stored = instance.get(InstanceModel.HOST_ID);
            if (this.hosts == null) {
                Set<Integer> ids = new HashSet<>();
                for (Row row : this.instances) {
                    ids.add(row.get(InstanceModel.HOST_ID));
                }
                ids.add(stored);
                this.hosts = new HashMap<>(HostModel.hostsByStoredId(ids));
            } else if (!this.hosts.containsKey(stored)) {
                // An instance beyond the page's own: its host alone.
                this.hosts.putAll(HostModel.hostsByStoredId(Collections.singletonList(stored)));
            }
            Row server = this.hosts.get(stored);
            if (server == null) {
                throw new IllegalArgumentException("No server with id " + stored);
            }
            return server;
        }

        /** @return the workloads on this host, read for every dedicated host of the page at once */
        private @NonNull List<Row> residentsOn(int serverId) {
            if (this.residents == null) {
                this.residentsAsked = new HashSet<>();
                for (Row server : Objects.requireNonNull(this.hosts).values()) {
                    if (HostModel.POSTURE_DEDICATED.equals(server.get(HostModel.POSTURE))) {
                        this.residentsAsked.add(server.get(HostModel.ID));
                    }
                }
                this.residentsAsked.add(serverId);
                this.residents = KeyedRows.byAsked(Models.get(InstanceModel.class).find(), InstanceModel.HOST_ID,
                    this.residentsAsked);
            }
            return Objects.requireNonNull(this.residentsAsked).contains(serverId)
                ? this.residents.getOrDefault(serverId, List.of()) : HostAdmission.residentsOn(serverId);
        }
    }

    /**
     * The host {@link #placementRefusal} asks, so a refusal can name where it comes from.
     *
     * @throws IllegalArgumentException when the instance names a host that does not exist
     */
    public static int placementHost(@NonNull Row instance) {
        return HostModel.canonicalHostId(instance.get(InstanceModel.HOST_ID));
    }

    /**
     * Why this instance's host refuses its next start, in its reader's words: the app verdict's detail and every power
     * button's disabled reason.
     *
     * @param delegated whether the reader is on a surface where hosts are operator inventory (the tenant panel)
     * @param viewer    who reads it, null when nobody can be named (which reads as a tenant)
     * @return the refusal as the reader may see it, null when the host takes the instance
     */
    public static @Nullable Microcopy placementReasonOf(@NonNull Row instance, boolean delegated,
                                                        @Nullable AccessContext viewer) {
        return placementReasonOf(instance, delegated, viewer, Placements.of(List.of(instance)));
    }

    /**
     * {@link #placementReasonOf(Row, boolean, AccessContext)} for one of a page of instances, the hosts' answers read
     * once for the page.
     */
    public static @Nullable Microcopy placementReasonOf(@NonNull Row instance, boolean delegated,
                                                        @Nullable AccessContext viewer,
                                                        @NonNull Placements placements) {
        // A workload another server holds is placed there: that server judges its placement when the call arrives.
        if (instance instanceof HeldRow) {
            return null;
        }
        Microcopy refusal = placements.refusalOf(instance);
        return refusal == null ? null : placementReason(refusal, delegated, viewer);
    }

    /**
     * The words of a placement refusal for its reader: the gate's own on the operator surface, and on a surface where
     * hosts are operator inventory a host-free sentence that names the fix to whoever may clear it (the operator, who
     * may run Check and admit) and the operator to everyone else.
     */
    private static @NonNull Microcopy placementReason(@NonNull Microcopy refusal, boolean delegated,
                                                      @Nullable AccessContext viewer) {
        if (!delegated) {
            return refusal;
        }
        return HohenheimMicrocopy.INSTANCE_OVERVIEW.of(viewer != null && mayClearPlacement(viewer)
            ? "deploy_blocked_operator" : "deploy_blocked_delegated");
    }

    /** Whether this viewer may clear a placement refusal: run Check and admit on the host, an operator act. */
    public static boolean mayClearPlacement(@NonNull AccessContext viewer) {
        return HohenheimAccess.isAdmin(viewer);
    }

    /**
     * Every live instance each of many records of one product model owns, newest first, in one grouped read: what a
     * caller choosing among an owner's instances (the database tier's serving one, by its server) reads.
     *
     * @return record id to its live instances, newest first; a record that owns none is absent
     */
    public static @NonNull Map<Integer, List<Row>> allOwnedAmong(@NonNull Identifier model,
                                                                 @NonNull Collection<Integer> recordIds) {
        return KeyedRows.byAsked(Models.get(InstanceModel.class).find()
            .where(InstanceModel.GENERATED_FOR_MODEL.eq(model.toString()))
            .orderBy(InstanceModel.ID, SortOrder.DESC), InstanceModel.GENERATED_FOR_ID, recordIds);
    }
}
