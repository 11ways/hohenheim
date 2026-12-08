package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.instance.GuestMacAddress;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.instance.InstanceService.Resolved;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.server.runtime.ImagePublishSupport;
import be.elevenways.hohenheim.server.sandbox.Computers;
import be.elevenways.hohenheim.server.util.UtcStamp;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.zenit.common.orm.RecordRef;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Capture a STOPPED instance's current state as a PREPARED template: publish the
 * rootfs as an image in the host daemon's own store ({@code incus publish}) and mint
 * an UNAPPROVED template row whose settings clone the instance's with the image
 * repointed at the published alias. The capture half of install-once/clone-many;
 * approval stays a separate deliberate act (the uniform template gate).
 *
 * The published image lives on ONE host, so the minted template is HOST-PINNED in
 * effect: placement's prepared-alias preflight refuses every other host by name until
 * an operator exports/imports the image there under the same alias (the
 * prepare-windows-template step 7 procedure). The template's {@code source} column
 * records where it came from so that fact is readable.
 */
public final class InstanceTemplateCapture {

    private final @NonNull InstanceService instances;

    public InstanceTemplateCapture() {
        this(new InstanceService());
    }

    InstanceTemplateCapture(@NonNull InstanceService instances) {
        this.instances = instances;
    }

    /**
     * @return the minted template row id
     * @throws Violations {@code instance_not_permitted},
     *         {@code template_capture_unsupported},
     *         {@code template_capture_requires_stopped}, {@code template_capture_failed}
     */
    public int capture(int instanceId) {
        HohenheimAccess.requireOperatorOperation();
        // Under the record's claim, like every other verb on it: a capture beside a deploy would publish a workload
        // the deploy is replacing.
        return this.instances.operations().exclusive(instanceId, InstanceOperationLock.Contention.REFUSE,
            () -> this.captureHeld(instanceId));
    }

    private int captureHeld(int instanceId) {
        Resolved resolved = this.instances.resolve(instanceId);
        // A template of a computer would hand its disk to every guest made from it (Computers.copyRefusal).
        Microcopy computer = Computers.copyRefusal(resolved.row());
        if (computer != null) {
            throw Violations.ofForm(computer);
        }
        InstanceOperationGuard.requireOperable(resolved.row());
        if (!resolved.handler().supportsTemplateCapture()
                || !(resolved.runtime() instanceof ImagePublishSupport publisher)) {
            throw HohenheimViolations.instanceRefusal("template_capture_unsupported", resolved.row(), null);
        }
        if (!InstanceModel.STATUS_STOPPED.equals(resolved.row().get(InstanceModel.STATUS))) {
            // The DRIVER also refuses a non-stopped publish on daemon truth; this is the
            // record-status twin so the refusal happens before any status is stamped.
            throw HohenheimViolations.instanceRefusal("template_capture_requires_stopped", resolved.row(), null);
        }

        String alias = aliasFor(resolved.row());
        this.instances.leases().requireFence(resolved.serverId());
        InstanceOperationGuard.stamp(this.instances.leases(), instanceId,
            resolved.serverId(), InstanceModel.STATUS_CAPTURING,
            InstanceModel.nameOf(resolved.row()));
        try {
            String description = "Captured from instance '" + InstanceModel.nameOf(resolved.row())
                + "' (#" + instanceId + ")";
            publisher.publishImage(resolved.spec(), alias, description);
        } catch (IOException e) {
            throw HohenheimViolations.instanceRefusal("template_capture_failed", resolved.row(), e);
        } finally {
            // A publish READS the stopped workload and never changes it; both outcomes
            // settle the record back to the state the capture started from.
            InstanceOperationGuard.stamp(this.instances.leases(), instanceId,
                resolved.serverId(), InstanceModel.STATUS_STOPPED,
                InstanceModel.nameOf(resolved.row()));
        }

        int templateId = mintTemplate(resolved, instanceId, alias);
        History.event(Models.get(InstanceModel.class), instanceId, Change.fact(
            HohenheimActivityAction.TEMPLATE_CAPTURED, Map.of(HohenheimActivityAction.TEMPLATE_KEY,
                new RecordRef(InstanceTemplateModel.MODEL_ID, String.valueOf(templateId)))));
        Blast.log("TEMPLATE: captured instance", InstanceModel.nameOf(resolved.row()), "as alias",
            alias, "-> template", templateId, "(unapproved)");
        return templateId;
    }

    /** The minted row: instance settings cloned, image repointed, UNAPPROVED. */
    private static int mintTemplate(@NonNull Resolved resolved, int instanceId,
                                    @NonNull String alias) {
        Map<String, Object> settings = new LinkedHashMap<>();
        if (resolved.row().get(InstanceModel.SETTINGS) instanceof Map<?, ?> current) {
            current.forEach((key, value) -> settings.put(String.valueOf(key), value));
        }
        settings.put(InstanceKindFields.IMAGE, alias);
        settings.put(ImageOrigin.SETTING, ImageOrigin.PREPARED.key());
        // An address names one guest on its LAN; every guest made from the template takes its own.
        settings.remove(GuestMacAddress.SETTING);
        String host = HostModel.nameOf(resolved.serverId());

        InstanceTemplateModel templates = Models.get(InstanceTemplateModel.class);
        Row template = templates.createEmptyRow();
        template.set(InstanceTemplateModel.NAME, InstanceModel.nameOf(resolved.row())
            + " (" + UtcStamp.now() + ")");
        template.set(InstanceTemplateModel.KIND, resolved.row().get(InstanceModel.KIND));
        template.set(InstanceTemplateModel.SETTINGS, settings);
        template.set(InstanceTemplateModel.SOURCE, "captured from instance #" + instanceId
            + " (" + InstanceModel.nameOf(resolved.row()) + ") on host " + host);
        // APPROVED_AT stays null by construction: capture and approval are two acts.
        templates.save(template);
        int templateId = template.get(InstanceTemplateModel.ID);
        return templateId;
    }

    /** A daemon-safe alias derived from the instance: {@code tpl-<slug>-<stamp>}. */
    static @NonNull String aliasFor(@NonNull Row instance) {
        String slug = SlugText.slugify(InstanceModel.nameOf(instance));
        if (slug.isEmpty()) {
            slug = "instance";
        }
        if (slug.length() > 40) {
            slug = slug.substring(0, 40);
        }
        return "tpl-" + slug + "-" + UtcStamp.now();
    }

}
