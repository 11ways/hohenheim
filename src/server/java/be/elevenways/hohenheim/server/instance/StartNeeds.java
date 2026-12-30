package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.database.DatabaseInstances;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * THE one home of what must run before a record starts: the engines serving the managed databases attached to it, and
 * the app it takes its image from.
 *
 * AIDEV-NOTE: two readers, one answer. A deploy starts the engines it finds down before it brings the app up
 * (InstanceService.startAttachedDatabases), and a server's ordered start brings both kinds of need back in the app's
 * own turn, before it (ServerStarts), so an engine nothing ordered needs keeps its place among the unordered apps.
 * A stack's own dependency order stays StackRuntime.inDependencyOrder's; this answers only what lies outside the record.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StartNeeds {

    private StartNeeds() {
    }

    /**
     * What one record needs running before it starts.
     *
     * @param engines  the ids of the instances serving the databases attached to it (its own excluded), in link order
     * @param imageApp the id of the app it takes its image from, null for none
     */
    public record Needs(@NonNull Set<Integer> engines, @Nullable Integer imageApp) {

        /** A record that needs nothing. */
        public static final Needs NONE = new Needs(Set.of(), null);
    }

    /** @return what one record needs ({@link #of(Collection)}) */
    public static @NonNull Needs of(@NonNull Row instance) {
        return of(List.of(instance)).getOrDefault(idOf(instance), Needs.NONE);
    }

    /**
     * What each of these records needs, in the same few statements whatever their number: the attachments of each
     * one's link owner (a release's are its application's), their databases, and the instances serving those
     * (DatabaseInstances.ownedAmong).
     *
     * @return record id to its needs; a record that needs nothing is absent
     */
    public static @NonNull Map<Integer, Needs> of(@NonNull Collection<Row> instances) {
        Map<Integer, Integer> ownerOf = new LinkedHashMap<>();
        for (Row instance : instances) {
            Integer id = idOf(instance);
            if (id != null) {
                ownerOf.put(id, ApplicationReleases.linkOwnerOf(instance));
            }
        }
        Map<Integer, List<Row>> linksByOwner = ownerOf.isEmpty() ? Map.of()
            : KeyedRows.byAsked(Models.get(InstanceDatabaseModel.class).find(), InstanceDatabaseModel.INSTANCE_ID,
                new LinkedHashSet<>(ownerOf.values()));
        Set<Integer> databaseIds = new LinkedHashSet<>();
        linksByOwner.values().forEach(links -> links.forEach(link -> {
            Integer databaseId = link.get(InstanceDatabaseModel.DATABASE_ID);
            if (databaseId != null) {
                databaseIds.add(databaseId);
            }
        }));
        Map<Integer, Row> servingByDatabase = new HashMap<>();
        if (!databaseIds.isEmpty()) {
            List<Row> databases = new ArrayList<>(Models.get(DatabaseModel.class).find()
                .where(DatabaseModel.ID.in(List.copyOf(databaseIds))).all());
            servingByDatabase.putAll(DatabaseInstances.ownedAmong(databases));
        }
        Map<Integer, Needs> needs = new LinkedHashMap<>();
        for (Row instance : instances) {
            Integer id = idOf(instance);
            if (id == null) {
                continue;
            }
            Set<Integer> engines = new LinkedHashSet<>();
            for (Row link : linksByOwner.getOrDefault(ownerOf.get(id), List.of())) {
                Row serving = servingByDatabase.get((Integer) link.get(InstanceDatabaseModel.DATABASE_ID));
                Integer servingId = serving == null ? null : serving.get(InstanceModel.ID);
                if (servingId != null && !servingId.equals(id)) {
                    engines.add(servingId);
                }
            }
            Integer imageApp = instance.get(InstanceModel.IMAGE_APP_ID);
            if (!engines.isEmpty() || imageApp != null) {
                needs.put(id, new Needs(Collections.unmodifiableSet(engines), imageApp));
            }
        }
        return needs;
    }

    /**
     * @return the records in the order a server's apps are brought back beside each other: the database servers others
     *         need, then the apps others take their image from, then the rest, each part in the order given
     */
    public static @NonNull List<Row> neededFirst(@NonNull List<Row> records) {
        Set<Integer> engines = new LinkedHashSet<>();
        Set<Integer> imageApps = new LinkedHashSet<>();
        for (Needs needs : of(records).values()) {
            engines.addAll(needs.engines());
            if (needs.imageApp() != null) {
                imageApps.add(needs.imageApp());
            }
        }
        List<Row> ordered = new ArrayList<>(records);
        ordered.sort(Comparator.comparingInt(record -> engines.contains(idOf(record)) ? 0
            : imageApps.contains(ApplicationReleases.linkOwnerOf(record)) ? 1 : 2));
        return ordered;
    }

    private static @Nullable Integer idOf(@NonNull Row instance) {
        return instance.get(InstanceModel.ID);
    }
}
