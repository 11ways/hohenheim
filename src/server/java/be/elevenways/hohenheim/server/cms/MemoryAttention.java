package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.AttentionSubject;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.hohenheim.server.instance.InstanceCapacity;
import be.elevenways.hohenheim.server.instance.MemoryHealth;
import be.elevenways.hohenheim.server.traffic.UsageMemory;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;
import static be.elevenways.hohenheim.server.cms.AttentionItems.item;

/**
 * The memory health checks as dashboard attention items: an app's use against what it reserves and may grow to, an
 * app the kernel killed for memory, and a host itself short of memory.
 *
 * Every projection reads kept or stored facts (each app's kept memory in the apps' store ({@link UsageMemory}), the
 * status reconciler's {@code workload_killed_at}, the host's stored judgement ({@link UsageTrouble})), never a daemon,
 * by the attention surface's no-per-render-probe rule.
 *
 * AIDEV-NOTE: a release's memory is its application's: an item names and opens the application, where the amounts
 * are set. The rows behind the items are read in one query per kind of row, however many apps are sampled.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MemoryAttention {

    /** The memory an app's running workloads reserve and may grow to together, in MB. */
    private record Declared(long reservedMb, long maximumMb) {

        @NonNull Declared plus(@NonNull Declared other) {
            return new Declared(this.reservedMb + other.reservedMb, this.maximumMb + other.maximumMb);
        }
    }

    private MemoryAttention() {
    }

    /** Every finding the running apps' kept memory holds ({@link MemoryHealth}), one item each. */
    public static void appMemory(@NonNull List<AttentionItem> items) {
        appMemory(items, MemoryHealth.Thresholds.current(), Now.instant());
    }

    /**
     * {@link #appMemory(List)} judged by these thresholds at {@code now}.
     *
     * AIDEV-NOTE: an app is judged as its store keeps it, its running workloads (its releases while it deploys)
     * added up: what they hold together against what they reserve and may grow to together.
     */
    public static void appMemory(@NonNull List<AttentionItem> items, MemoryHealth.@NonNull Thresholds thresholds,
                                 @NonNull Instant now) {
        List<Row> workloads = Models.get(InstanceModel.class).find()
            .where(InstanceModel.STATUS.eq(InstanceModel.STATUS_RUNNING)).all();
        if (workloads.isEmpty()) {
            return;
        }
        Map<Integer, Declared> declared = new LinkedHashMap<>();
        for (Row workload : workloads) {
            declared.merge(ApplicationReleases.linkOwnerOf(workload), new Declared(
                InstanceCapacity.reservedMbOf(workload), InstanceCapacity.maximumMbOf(workload)), Declared::plus);
        }
        Map<Integer, MemoryHealth.Kept> kept = UsageMemory.of(declared.keySet(), thresholds, now);
        if (kept.isEmpty()) {
            return;
        }
        Map<Integer, Row> apps = appsOf(workloads);
        declared.forEach((owner, amounts) -> {
            long reservedMb = amounts.reservedMb();
            long maximumMb = amounts.maximumMb();
            for (MemoryHealth.Judgement judgement : MemoryHealth.judge(kept.get(owner), reservedMb, maximumMb,
                    thresholds, now)) {
                String key = judgement.finding().key();
                long maximumBytes = ByteUnit.MEGABYTE.bytes(maximumMb);
                items.add(appItem(judgement.finding().severity(), key, apps.get(owner),
                    HohenheimMicrocopy.ATTENTION_DETAIL.of(key)
                        .withArg("used", judgement.usedBytes())
                        .withArg("reserved", ByteUnit.MEGABYTE.bytes(reservedMb))
                        .withArg("maximum", maximumBytes)
                        .withArg("suggested", ByteUnit.MEGABYTE.bytes(judgement.suggestedMb()))
                        .withArg("percent", maximumBytes > 0 ? Percent.share(judgement.usedBytes(), maximumBytes, 0)
                            : Percent.of(0))
                        .withArg("window", thresholds.sustained())
                        .withArg("days", thresholds.farBelow().toDays())));
            }
        });
    }

    /**
     * Every app the kernel killed for memory inside its still-running container, as the status reconciler stored it:
     * an alert naming the app and the moment the kill was first seen.
     *
     * AIDEV-NOTE: a database's engine is that database's own item first ({@code database_out_of_memory}): the item
     * names the database as its cause, so the dashboard folds it under that one while it is shown.
     */
    public static void killedForMemory(@NonNull List<AttentionItem> items) {
        List<Row> killed = Models.get(InstanceModel.class).find()
            .where(InstanceModel.WORKLOAD_KILLED_AT.isNotNull()).all();
        if (killed.isEmpty()) {
            return;
        }
        Map<Integer, Row> apps = appsOf(killed);
        String databases = DatabaseModel.MODEL_ID.toString();
        for (Row workload : killed) {
            Row app = apps.get(ApplicationReleases.linkOwnerOf(workload));
            Integer owner = workload.get(InstanceModel.GENERATED_FOR_ID);
            AttentionSubject cause = owner != null && databases.equals(workload.get(InstanceModel.GENERATED_FOR_MODEL))
                ? AttentionSubject.database(owner) : null;
            items.add(appItem(AttentionSeverity.ERROR, "app_memory_killed", app,
                HohenheimMicrocopy.ATTENTION_DETAIL.of("app_memory_killed")
                    .withArg("at", workload.get(InstanceModel.WORKLOAD_KILLED_AT)))
                .causedBy(cause));
        }
    }

    /**
     * Every host short of memory by its stored judgement ({@link UsageTrouble.Rule#MEMORY}): what is available under
     * its share, or its swap past its share, during the whole window, never one reading. One item per host.
     */
    public static void hostsShortOfMemory(@NonNull List<AttentionItem> items) {
        HostAttention.usageTrouble(items, UsageTrouble.Rule.MEMORY);
    }

    /** @return an item about one app, titled {@code key} with its name, that opens the app */
    private static @NonNull AttentionItem appItem(@NonNull AttentionSeverity severity, @NonNull String key,
                                                  @NonNull Row app, @NonNull Microcopy detail) {
        String name = app.get(InstanceModel.NAME);
        return item(severity, "memory", HohenheimMicrocopy.ATTENTION_TITLE.of(key).withArg("name", name), detail,
            InstanceParts.recordRoute(ADMIN, app, null),
            HohenheimMicrocopy.ATTENTION_ACTION.of("act_open_app").withArg("name", name));
    }

    /** @return each row's app by id, read in one query: a release's application, any other row itself */
    private static @NonNull Map<Integer, Row> appsOf(@NonNull List<Row> workloads) {
        Map<Integer, Row> apps = new HashMap<>();
        Set<Integer> owners = new HashSet<>();
        for (Row workload : workloads) {
            int owner = ApplicationReleases.linkOwnerOf(workload);
            if (Integer.valueOf(owner).equals(workload.get(InstanceModel.ID))) {
                apps.put(owner, workload);
            } else {
                owners.add(owner);
            }
        }
        if (!owners.isEmpty()) {
            for (Row app : Models.get(InstanceModel.class).find()
                    .where(InstanceModel.ID.in(List.copyOf(owners))).all()) {
                apps.put(app.get(InstanceModel.ID), app);
            }
        }
        for (Row workload : workloads) {
            apps.putIfAbsent(ApplicationReleases.linkOwnerOf(workload), workload);
        }
        return apps;
    }
}
