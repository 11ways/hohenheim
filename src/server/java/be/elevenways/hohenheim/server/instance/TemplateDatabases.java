package be.elevenways.hohenheim.server.instance;

import be.elevenways.zenit.common.text.Texts;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The create-from-template half of a template's DECLARED databases: one managed database
 * allocated per declaration on the instance's own host (the link network exists only on
 * the daemon both share) and attached under the declared env prefix.
 *
 * AIDEV-NOTE: allocation rides {@link TenantDatabases#allocate}, THE database-allocation
 * funnel, so a template-created database is named, owned, placed, quota-charged and
 * granted exactly like one a tenant allocates by hand -- there is no second lane and the
 * declared image is the only thing the funnel takes from the template that a hand
 * allocation could not choose.
 */
public final class TemplateDatabases {

    /** One allocated database and the prefix it will be attached under. */
    public record Allocation(@NonNull Row database, @NonNull String prefix) {
    }

    /** {@link TenantDatabases}' label ceiling, applied after the prefix suffix is added. */
    private static final int MAX_LABEL_LENGTH = 32;

    private TemplateDatabases() {
    }

    /** The template's declarations, prefix-ordered. */
    public static @NonNull List<Row> declared(int templateId) {
        return Models.get(InstanceTemplateDatabaseModel.class).findByTemplateId(templateId);
    }

    /**
     * What can be refused about the declarations BEFORE any instance row exists: an
     * unknown engine, a kind without link networks, and a database label already taken
     * -- so the create never has to compensate for the common refusals.
     *
     * @throws Violations {@code unknown_engine}, {@code instance_kind_no_injection},
     *         {@code database_name_taken}
     */
    public static void precheck(@NonNull Row template, @NonNull String instanceName,
                                @Nullable AccessContext ctx) {
        List<Row> declarations = declared(template.get(InstanceTemplateModel.ID));
        if (declarations.isEmpty()) {
            return;
        }
        String kind = template.get(InstanceTemplateModel.KIND);
        InstanceKindHandler handler = InstanceKinds.getHandler(kind);
        if (handler == null || !handler.supportedRuntimes().contains(HostModel.RUNTIME_DOCKER)) {
            throw Violations.ofField("kind", kind,
                HohenheimMicrocopy.VIOLATIONS.of("instance_kind_no_injection")
                    .withArg("kind", String.valueOf(kind)));
        }
        DatabaseModel databases = Models.get(DatabaseModel.class);
        for (Row declaration : declarations) {
            String engine = declaration.get(InstanceTemplateDatabaseModel.ENGINE);
            if (ManagedDatabase.Engine.forToken(engine) == null) {
                throw Violations.ofField("engine", engine,
                    HohenheimMicrocopy.VIOLATIONS.of("unknown_engine").withArg("engine", engine));
            }
            String label = labelFor(instanceName, prefixOf(declaration));
            String stored = TenantDatabases.storedNameFor(ctx, label);
            if (databases.nameHolder(stored) != null) {
                throw Violations.ofField(DatabaseModel.NAME.getName(), stored,
                    HohenheimMicrocopy.VIOLATIONS.of("database_name_taken")
                        .withArg("name", TenantDatabases.shownNameFor(ctx, label)));
            }
        }
    }

    /**
     * Allocate every declared database for an instance placed on {@code serverId}.
     *
     * @throws Violations every allocation refusal of the funnel, plus
     *         {@code template_database_host_mismatch} when the chooser lands a tenant's
     *         database on a host other than the instance's
     */
    public static @NonNull List<Allocation> allocate(@NonNull Row template,
                                                     @NonNull String instanceName,
                                                     int serverId,
                                                     @Nullable AccessContext ctx) {
        List<Allocation> allocations = new ArrayList<>();
        for (Row declaration : declared(template.get(InstanceTemplateModel.ID))) {
            String prefix = prefixOf(declaration);
            String image = declaration.get(InstanceTemplateDatabaseModel.IMAGE);
            Row database = TenantDatabases.allocate(ctx, labelFor(instanceName, prefix),
                declaration.get(InstanceTemplateDatabaseModel.ENGINE),
                Texts.trimmedOrNull(image), serverId);
            int placed = HostModel.canonicalHostId(database.get(DatabaseModel.HOST_ID));
            if (placed != serverId) {
                // Injection dials the engine over a link network that only exists on the
                // instance's daemon: a database elsewhere would be credentials for a host
                // the workload cannot reach, which is the silent-success shape.
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("template_database_host_mismatch")
                    .withArg("name", String.valueOf(TenantDatabases.shownName(database)))
                    .withArg("server", HostModel.nameOf(placed))
                    .withArg("instance_server", HostModel.nameOf(serverId)));
            }
            allocations.add(new Allocation(database, prefix));
        }
        return allocations;
    }

    /**
     * Allocates every declared database for the created instance and attaches each under its prefix, in one
     * transaction.
     *
     * AIDEV-NOTE: the create's own first link is part of the create: it is written in the transaction that writes the
     * database's row, so the database's background provisioning (scheduled after that commit, TenantDatabases.create)
     * starts only once the link stands and never holds the content lease the link guard of later, foreign writers
     * reads. Written apart, outside any transaction, the provisioning started first and the guard refused the
     * create's own link as busy (WordPressTemplateSeedTest, flaky).
     *
     * @throws Violations every refusal of {@link #allocate}; nothing of the databases is left then
     */
    public static void allocateAndLink(@NonNull Row template, @NonNull String instanceName, int instanceId,
                                       int serverId, @Nullable AccessContext ctx) {
        Models.get(DatabaseModel.class).getResolvedDatasource().inTransaction(() -> {
            link(instanceId, allocate(template, instanceName, serverId, ctx));
            return null;
        });
    }

    /** Attach every allocation to the created instance under its prefix. */
    private static void link(int instanceId, @NonNull List<Allocation> allocations) {
        InstanceDatabaseModel links = Models.get(InstanceDatabaseModel.class);
        for (Allocation allocation : allocations) {
            Row link = links.createEmptyRow();
            link.set(InstanceDatabaseModel.INSTANCE_ID, instanceId);
            link.set(InstanceDatabaseModel.DATABASE_ID, allocation.database().get(DatabaseModel.ID));
            link.set(InstanceDatabaseModel.ENV_PREFIX, allocation.prefix());
            links.save(link);
        }
    }

    /**
     * THE label of a template-created database: the instance name slugged, then the
     * prefix, inside the funnel's own label ceiling ("anymedia-wordpress-db").
     */
    public static @NonNull String labelFor(@NonNull String instanceName, @NonNull String prefix) {
        String suffix = "-" + SlugText.slugify(prefix);
        String head = SlugText.slugify(instanceName);
        int room = MAX_LABEL_LENGTH - suffix.length();
        if (head.length() > room) {
            head = head.substring(0, room);
            while (head.endsWith("-")) {
                head = head.substring(0, head.length() - 1);
            }
        }
        return (head.isEmpty() ? "db" : head) + suffix;
    }

    private static @NonNull String prefixOf(@NonNull Row declaration) {
        String prefix = declaration.get(InstanceTemplateDatabaseModel.ENV_PREFIX);
        return prefix == null || prefix.isBlank()
            ? InstanceDatabaseModel.DEFAULT_PREFIX : prefix.trim().toUpperCase(Locale.ROOT);
    }
}
