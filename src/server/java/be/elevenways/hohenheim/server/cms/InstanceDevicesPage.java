package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.instance.DeviceDetail;
import be.elevenways.hohenheim.instance.DeviceHolder;
import be.elevenways.hohenheim.instance.DeviceRowView;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.InstanceAttachmentOperations;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.cms.common.render.table.SynthesizedRowActions;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.cms.server.panel.PanelActionOffers;
import be.elevenways.zenit.cms.server.render.action.RowOffer;
import be.elevenways.zenit.cms.server.render.table.TableStateTranslator;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.host.HostDevices;
import be.elevenways.hohenheim.server.instance.InstanceDevices;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.routing.ReturnPath;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.time.Instant;
import java.util.function.Function;

/**
 * Devices tab on an instance: its attached disks and extra NICs, linking into the
 * (nav-hidden) device resource forms. This tab plus that resource are the whole reason
 * InstanceDevices is reachable by a human at all.
 */
public final class InstanceDevicesPage implements RecordTab.Rendered<Row> {

    /** Install media into this tab's own record, its form the ISO pick of the record's host. */
    private static final PanelAction<Row> ATTACH_MEDIA = PanelAction.<Row, Void>places(
            InstanceOperations.ATTACH_INSTALL_MEDIA, ActionPlacement.PAGE,
            (request, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE_DEVICE
                .of("media_attached").withArg("name", request.subject().get(InstanceModel.NAME))))
        .confirmation(ConfirmationSpec.of(HohenheimMicrocopy.INSTANCE_DEVICE.of("add_media"),
            HohenheimMicrocopy.INSTANCE_DEVICE.of("attach_media"),
            HohenheimMicrocopy.INSTANCE_DEVICE.of("attach_media_lead"), ActionStyle.DEFAULT))
        .selectedByRoute(instance -> String.valueOf((Object) instance.get(InstanceModel.ID)))
        .build();

    /** Every ISO out of this tab's own record: offered while a drive holds one. */
    private static final PanelAction<Row> DETACH_MEDIA = PanelAction.<Row, Void>places(
            InstanceOperations.DETACH_INSTALL_MEDIA, ActionPlacement.PAGE,
            (request, result) -> CmsActionResult.refreshWithToast(HohenheimMicrocopy.INSTANCE_DEVICE
                .of("media_detached").withArg("name", request.subject().get(InstanceModel.NAME))))
        .confirmation(ConfirmationSpec.of(HohenheimMicrocopy.INSTANCE_DEVICE.of("remove_media"),
            HohenheimMicrocopy.INSTANCE_DEVICE.of("detach_media"),
            HohenheimMicrocopy.INSTANCE_DEVICE.of("detach_media_lead"), ActionStyle.DEFAULT))
        .selectedByRoute(instance -> String.valueOf((Object) instance.get(InstanceModel.ID)))
        .build();

    @Override public @NonNull Identifier id() { return HohenheimIds.id("instance_devices"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.INSTANCE_DEVICE.of("plural"); }
    /**
     * Housekeeping, not an everyday destination: the tab lives in the strip's "More"
     * menu so the visible strip stays the handful of tabs an operator opens daily.
     */
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.DEVICES; }
    @Override public @NonNull Icon icon() { return Icon.of("hard-drive"); }
    @Override public @NonNull Microcopy lead() { return HohenheimMicrocopy.INSTANCE_DEVICE.of("lead"); }

    /**
     * Kinds that hold devices only (their own disks and network cards, or devices of their server); the tab hides AND
     * 404s for the rest.
     *
     * AIDEV-NOTE: the InstanceFramebufferPage shape, for the same reason. Without it a
     * DOCKER instance rendered this tab plus Add-disk and Add-NIC buttons whose every POST
     * could only ever answer {@code devices_unsupported} -- DockerInstanceRuntime does not
     * implement {@code DeviceAttachSupport} and {@code InstanceDevices.requireSupport}
     * refuses before anything else runs. An affordance that can only refuse is worse than
     * an absent one: it reads as a broken product rather than as a tier that does not have
     * the feature. The predicates are DECLARED on the kind ({@code supportsDevices} for a kind that attaches disks and
     * network cards, {@code InstanceKindHandler.deviceHolder} for a kind given devices of its server alone) rather
     * than spelled as a kind list here, so a later kind answers for itself: a Docker container app shows the tab to an
     * administrator, who may give it one, and to anyone once it holds one.
     */
    @Override
    public boolean visibleFor(@NonNull Row record, @NonNull AccessContext access) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(record);
        if (handler == null) {
            return false;
        }
        return handler.supportsDevices() || handler.deviceHolder() != null && (HohenheimAccess.isAdmin(access)
            || !new InstanceDevices().rowsFor(record.get(InstanceModel.ID)).isEmpty());
    }

    /** @return whether the instance's kind attaches disks and NICs, which its backups then carry as data disks */
    static boolean attachesDevices(@NonNull Row instance) {
        InstanceKindHandler handler = InstanceKinds.handlerOf(instance);
        return handler != null && handler.supportsDevices();
    }

    /** The tab's Add a device; one instance, so the invoke route binds the action this page drew. */
    private static final PanelAction<Row> ADD = AddDevice.action();

    @Override
    public @NonNull List<PanelAction<Row>> actions() {
        return List.of(ATTACH_MEDIA, DETACH_MEDIA, ADD);
    }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row instance) {
        Conduit conduit = request.conduit();
        AccessContext accessContext = request.access();
        Integer instanceId = instance.get(InstanceModel.ID);
        String panel = request.panelSlug();
        String pageUrl = CmsRoutes.subpage(panel, HohenheimSlugs.INSTANCES, instanceId, this.slug()).toUrl();
        String appName = String.valueOf((Object) instance.get(InstanceModel.NAME));

        List<Row> rows = new InstanceDevices().rowsFor(instanceId);
        Integer hostId = instance.get(InstanceModel.HOST_ID);
        Row server = hostId == null ? null : Models.get(HostModel.class).findById(hostId);
        String serverName = server == null ? "-" : String.valueOf((Object) server.get(HostModel.NAME));
        HostDevices.Reading reading = server == null ? null : HostDevices.storedOf(server);
        RouteTarget serverTarget = server != null && CmsSupport.opens(accessContext, HohenheimSlugs.HOSTS, hostId, null)
            ? CmsRoutes.detail(panel, HohenheimSlugs.HOSTS, hostId) : null;
        boolean canEdit = HohenheimAccess.isAdmin(accessContext)
            || HohenheimAccess.hasInstanceCapability(accessContext, instanceId, HohenheimCapabilities.CONFIG);
        // A given row's Take back is the device resource's own delete, offered and confirmed as its list offers it.
        @SuppressWarnings("unchecked")
        PanelResource<Row> deviceEntry = (PanelResource<Row>) request.panel().entryBySlug(
            HohenheimSlugs.INSTANCE_DEVICES);
        Function<Row, List<RowOffer>> offers = deviceEntry == null || rows.isEmpty() ? row -> List.of()
            : PanelActionOffers.rowsForRender(request, deviceEntry, null, rows, accessContext, ReturnPath.of(pageUrl));
        Instant started = instance.get(InstanceModel.STARTED_AT);
        InstanceKindHandler handler = InstanceKinds.handlerOf(instance);
        DeviceHolder holder = handler == null ? null : handler.deviceHolder();

        List<DeviceRowView> devices = new ArrayList<>();
        Microcopy goneTitle = null;
        Microcopy goneBody = null;
        boolean holdsGiven = false;
        Microcopy waitTitle = null;
        for (Row device : rows) {
            DeviceType type = DeviceType.parse(device.get(InstanceDeviceModel.TYPE));
            if (type == null) {
                continue;
            }
            if (!type.fromServer()) {
                String name = String.valueOf((Object) device.get(InstanceDeviceModel.NAME));
                String rest = type == DeviceType.DISK ? ", " + detailText(type, DeviceDetail.SIZE_GB, device, conduit)
                    : type == DeviceType.CDROM ? ", " + detailText(type, DeviceDetail.SOURCE_MEDIA, device, conduit) : "";
                devices.add(new DeviceRowView(type.words().asString(conduit), name, canEdit
                    ? CmsRoutes.detail(panel, HohenheimSlugs.INSTANCE_DEVICES, device.get(InstanceDeviceModel.ID))
                    : null, rest, null, null, null, null, null, null));
                continue;
            }
            holdsGiven = true;
            String identity = String.valueOf((Object) device.get(InstanceDeviceModel.HOST_DEVICE));
            HostDevices.Listed listed = reading == null ? null : reading.known(identity);
            String kind = (listed == null ? type.words() : HostDevices.kindWords(listed)).asString(conduit);
            Instant gone = reading == null ? null : reading.gone().get(identity);
            String state = null;
            String badge = null;
            if (gone != null && type.optional()) {
                state = HohenheimMicrocopy.INSTANCE_DEVICE.of("row_unplugged").withArg("since", gone).asString(conduit);
            } else if (gone != null) {
                badge = HohenheimMicrocopy.INSTANCE_DEVICE.of("row_gone").asString(conduit);
                if (goneTitle == null) {
                    goneTitle = HohenheimMicrocopy.INSTANCE_DEVICE.of("gone_title").withArg("app", appName)
                        .withArg("kind", kind).withArg("server", serverName);
                    goneBody = HohenheimMicrocopy.INSTANCE_DEVICE.of("gone_body").withArg("app", appName)
                        .withArg("since", gone).withArg("server", serverName);
                }
            } else if (listed != null && reading.waits(listed)) {
                // A card its server leaves alone only from its next start reaches the app after that restart: its row
                // says so, and the band above the list says where the restart is asked (board FO157 screen 3).
                state = HohenheimMicrocopy.INSTANCE_DEVICE.of("row_after_restart").withArg("server", serverName)
                    .asString(conduit);
                if (waitTitle == null) {
                    waitTitle = HohenheimMicrocopy.INSTANCE_DEVICE.of(type == DeviceType.GPU ? "wait_title_graphics"
                        : "wait_title").withArg("server", serverName);
                }
            } else if (waits(device, type, holder, started)) {
                // Given while it ran, it reaches the app at the start or restart its kind takes it at.
                state = type.arrives(Objects.requireNonNull(holder)).waitWords().asString(conduit);
            }
            InvokeActionState takeBack = null;
            for (RowOffer offer : offers.apply(device)) {
                if (offer.invoke() != null && takesBack(offer)) {
                    takeBack = CmsSupport.relabelled(offer.invoke(), HohenheimMicrocopy.INSTANCE_DEVICE.of("take_back"));
                }
            }
            // A shared graphics card that also computes says so, in the words the server's page says it in.
            String computing = HostDevices.computes(device) ? " " + HohenheimMicrocopy.SERVER_OVERVIEW
                .of("device_holder_computing_note").asString(conduit) : "";
            devices.add(new DeviceRowView(kind, null, null, computing, (listed == null ? Microcopy.literal(identity)
                : listed.modelWords()).asString(conduit), serverName, serverTarget, state, badge, takeBack));
        }
        Map<String, Object> vars = new HashMap<>();
        vars.put("title", CmsSupport.pageTitle(conduit, HohenheimMicrocopy.INSTANCE_DEVICE, appName));
        vars.put("instanceId", instanceId);
        vars.put("instanceName", appName);
        vars.put("devices", devices);
        vars.put("canEdit", canEdit);
        vars.put("goneTitle", goneTitle == null ? null : goneTitle.asString(conduit));
        vars.put("goneBody", goneBody == null ? null : goneBody.asString(conduit));
        vars.put("waitTitle", waitTitle == null ? null : waitTitle.asString(conduit));
        vars.put("waitBody", waitTitle == null ? null : HohenheimMicrocopy.INSTANCE_DEVICE.of("wait_body")
            .withArg("app", appName).asString(conduit));
        vars.put("waitLink", waitTitle == null ? null : HohenheimMicrocopy.INSTANCE_DEVICE.of("wait_link")
            .withArg("server", serverName).asString(conduit));
        vars.put("serverTarget", serverTarget);
        // A device is not data: the one line under the list says so, only while the app holds one.
        vars.put("notData", holdsGiven ? HohenheimMicrocopy.INSTANCE_DEVICE.of("not_data").withArg("app", appName)
            .withArg("server", serverName).asString(conduit) : null);
        vars.put("add", canEdit ? addDevice(request, instance, pageUrl) : null);
        // Install media is OPERATOR-ONLY and VM-only, one ISO per drive: the attach puts one more in a drive of its own
        // (its form the ISO pick of this record's host), a drive holding one offers the detach too. Each is drawn
        // exactly where its handler applies and authorizes, so the section shows only to whom may change the drives.
        PageFormState attachForm = InstanceOperationHandlers.offered(InstanceOperations.ATTACH_INSTALL_MEDIA,
            accessContext, instance) && PageActions.open(request, this, instance, ATTACH_MEDIA.id())
            instanceof PageActions.Form form ? form.state() : null;
        PageFormState detachForm = InstanceOperationHandlers.offered(InstanceOperations.DETACH_INSTALL_MEDIA,
            accessContext, instance) && PageActions.open(request, this, instance, DETACH_MEDIA.id())
            instanceof PageActions.Form form ? form.state() : null;
        boolean mediaSection = attachForm != null || detachForm != null;
        vars.put("mediaSection", mediaSection);
        vars.put("mediaForm", attachForm);
        vars.put("detachMediaForm", detachForm);
        List<String> inDrive = InstanceDevices.installMediaOf(instanceId);
        vars.put("mediaLead", !mediaSection ? "" : (inDrive.isEmpty()
            ? HohenheimMicrocopy.INSTANCE_DEVICE.of("media_drive_empty")
            : HohenheimMicrocopy.INSTANCE_DEVICE.of("media_in_drive").withArg("media", String.join(", ", inDrive)))
            .asString(conduit));
        vars.put("mediaHostTarget", mediaSection && hostId != null
            ? CmsRoutes.subpage(panel, HohenheimSlugs.HOSTS, hostId, HohenheimSlugs.Tab.INSTALL_MEDIA) : null);
        vars.put("mediaHostLabel", mediaSection && hostId != null
            ? HohenheimMicrocopy.INSTANCE_DEVICE.of("manage_media").withArg("host", HostModel.labelOf(hostId))
                .asString(conduit) : "");
        vars.put("head", recordHead(conduit));
        return new RenderTemplateResult(HohenheimTemplateIds.INSTANCE_DEVICES, vars);
    }

    /** @return whether an offered row action is the device's delete: for a device of the server, its Take back */
    private static boolean takesBack(@NonNull RowOffer offer) {
        InvokeActionState action = Objects.requireNonNull(offer.invoke());
        return offer.destructive() || SynthesizedRowActions.DELETE.equals(action.id())
            || InstanceAttachmentOperations.DETACH_DEVICE.id().equals(action.id());
    }

    /** @return the tab's Add a device as this reader is offered it, null where it offers no choice */
    private @Nullable InvokeActionState addDevice(@NonNull PanelRequest request, @NonNull Row instance,
                                                  @NonNull String pageUrl) {
        if (!AddDevice.offersAny(instance, EditContext.of(request.access()))) {
            return null;
        }
        return CmsSupport.tabAction(request, ADD, HohenheimSlugs.INSTANCES, instance, this.slug(), pageUrl);
    }

    /**
     * @return whether a given device waits for the app's next start or restart: it reaches its kind of app only then,
     *         and was given after the app's last start
     */
    private static boolean waits(@NonNull Row device, @NonNull DeviceType type, @Nullable DeviceHolder holder,
                                 @Nullable Instant started) {
        if (holder == null || started == null || type.arrives(holder) == DeviceType.Arrival.AT_ONCE) {
            return false;
        }
        Instant given = device.get(InstanceDeviceModel.CREATED_AT);
        return given != null && given.isAfter(started);
    }

    /**
     * @return the detail's text for the device, with the unit its field declares as a list cell reads it, "-" where it
     *         holds no value
     */
    private static @NonNull String detailText(@NonNull DeviceType type, @NonNull DeviceDetail detail,
                                              @NonNull Row device, @NonNull Conduit conduit) {
        Object value = type.details().contains(detail) ? device.get(detail.field().getName()) : null;
        if (value == null) {
            return "-";
        }
        Object worded = TableStateTranslator.withDeclaredUnit(detail.field(), value, value);
        return worded instanceof Microcopy words ? words.asString(conduit) : String.valueOf(value);
    }
}
