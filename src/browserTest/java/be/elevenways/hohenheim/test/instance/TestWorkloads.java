package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Docker container app rows for the suites that judge stored memory amounts, built and never deployed; an app made
 * from an approved template of a real image with one volume, for the live journeys that put files into it; and the
 * volumes such an app or template declares, as the container kind keeps them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class TestWorkloads {

    public static final String DOCKER_KIND = "hohenheim:docker_container";

    private TestWorkloads() {
    }

    /**
     * Builds an unsaved Docker container app on {@code serverId}.
     *
     * @param memoryLimitMb its {@code memory_limit_mb}, null for its kind's default
     */
    public static @NonNull Row dockerContainer(@NonNull String name, int serverId, @Nullable Integer memoryLimitMb) {
        return dockerContainer(name, serverId, memoryLimitMb, null);
    }

    /**
     * Builds an unsaved Docker container app on {@code serverId} that reserves less than its maximum.
     *
     * @param memoryLimitMb    its {@code memory_limit_mb} (the maximum), null for its kind's default
     * @param memoryReservedMb its {@code memory_reserved_mb}, null to reserve its maximum
     */
    public static @NonNull Row dockerContainer(@NonNull String name, int serverId, @Nullable Integer memoryLimitMb,
                                               @Nullable Integer memoryReservedMb) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, DOCKER_KIND);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "fake/image");
        if (memoryLimitMb != null) {
            settings.put(InstanceKindFields.MEMORY_LIMIT_MB, memoryLimitMb);
        }
        if (memoryReservedMb != null) {
            settings.put(InstanceKindFields.MEMORY_RESERVED_MB, memoryReservedMb);
        }
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.HOST_ID, serverId);
        return row;
    }

    /**
     * Makes a Docker app on this host from a new approved template of the image ({@code latest}), its one volume
     * {@code data} at {@code /data}; never started.
     *
     * @return the app's id
     */
    public static int fromApprovedTemplate(@NonNull String image, @NonNull String name) {
        HostFixtures.admitLocal();
        Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
        template.set(InstanceTemplateModel.NAME, name + "-" + image);
        template.set(InstanceTemplateModel.KIND, DOCKER_KIND);
        template.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(Map.of("image", image, "tag", "latest")));
        template.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
        Models.get(InstanceTemplateModel.class).save(template);
        declareTemplateVolumes(template.get(InstanceTemplateModel.ID), Map.of("data", "/data"));
        return new InstanceTemplates().createFromTemplate(template, name, null, Map.of(), null);
    }

    /** Declares an app's volumes, name to container path: a Hohenheim folder each, with no size limit. */
    public static void declareVolumes(int appId, @NonNull Map<String, String> volumes) {
        volumes.forEach((volume, path) -> InstanceVolumes.declare(appId, volume, path, null, false));
    }

    /** Declares a template's volumes, name to container path: each app made from it gets a folder of each. */
    public static void declareTemplateVolumes(int templateId, @NonNull Map<String, String> volumes) {
        volumes.forEach((volume, path) -> InstanceTemplates.declareVolume(templateId, volume, path, null, false));
    }
}
