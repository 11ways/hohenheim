package be.elevenways.hohenheim.server.traffic;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.protoblast.common.util.BlastCollection;
import be.elevenways.zenit.common.orm.OrmConstants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The apps whose usage a server's figures are counted under, and their names.
 *
 * AIDEV-NOTE: each workload counts under its owner app (ApplicationReleases.linkOwnerOf), as the minute sampler keeps
 * an app's levels; the screens (UsageReads) and the trouble rules (UsageTrouble) read through here alike.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class UsageApps {

    private UsageApps() {
    }

    /** @return per server, the owner apps of the workloads that run on it */
    public static @NonNull Map<Integer, Set<Integer>> ownersOn(@NonNull Collection<Integer> serverIds) {
        Map<Integer, Set<Integer>> apps = new HashMap<>();
        for (List<Integer> chunk : BlastCollection.batches(List.copyOf(serverIds), OrmConstants.KEY_CHUNK)) {
            for (Row instance : Models.get(InstanceModel.class).find().where(InstanceModel.HOST_ID.in(chunk)).all()) {
                apps.computeIfAbsent(instance.get(InstanceModel.HOST_ID), unused -> new LinkedHashSet<>())
                    .add(ApplicationReleases.linkOwnerOf(instance));
            }
        }
        return apps;
    }

    /** @return each app's name, a person's words */
    public static @NonNull Map<Integer, String> namesOf(@NonNull Collection<Integer> appIds) {
        Map<Integer, String> names = new HashMap<>();
        for (List<Integer> chunk : BlastCollection.batches(List.copyOf(appIds), OrmConstants.KEY_CHUNK)) {
            for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(chunk)).all()) {
                names.put(app.get(InstanceModel.ID), Objects.requireNonNullElse(app.get(InstanceModel.NAME), ""));
            }
        }
        return names;
    }
}
