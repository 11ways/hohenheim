package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.runtime.GuestAddressSupport;
import be.elevenways.hohenheim.server.runtime.WorkloadLane;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * THE address of an app: the interfaces its guest holds and their addresses, as its server's daemon reports them right
 * now, read once for the app's page (its Network card) and for its read.
 *
 * AIDEV-NOTE: an Incus guest's addresses come from its guest agent, else from the lease its managed network handed it
 * (measured on daystrom 2026-12-05: a VM with no agent reads its eth0 with the lease's address in
 * /1.0/instances/NAME/state, as `incus list` shows it); the daemon merges both into one state, so this reads the one
 * state and names no source. A guest on the local network without an agent has no lease Incus knows: no address, and
 * nothing else of its system either (AP18 on Gobelijn, 2026-12-16: a Windows guest spun a core for hours behind
 * "no address"), so such a guest says that its system reports nothing and that its console shows it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class GuestAddresses {

    /** How long a read waits for the host; past it the reading says the host did not answer. */
    public static final long READ_TIMEOUT_MS = 3_000;

    private GuestAddresses() {
    }

    /**
     * What one read found: the guest's interfaces, or the {@code instance_overview} key saying why there are none.
     *
     * @param missing null when {@code interfaces} is the answer, else the key saying why they give no address
     */
    public record Reading(@NonNull List<GuestAddressSupport.GuestInterface> interfaces, @Nullable String missing) {
    }

    /** @return whether the app is an addressable guest whose driver reads its addresses */
    public static boolean readable(@NonNull Row instance) {
        return InstanceKinds.offers(instance, WorkloadLane.GUEST_ADDRESSES);
    }

    /** @return the addresses of the app's guest, read from its server now; one bounded daemon read, never throws */
    public static @NonNull Reading of(@NonNull Row instance) {
        if (!InstanceModel.STATUS_RUNNING.equals(instance.get(InstanceModel.STATUS))) {
            return new Reading(List.of(), "network_not_running");
        }
        try {
            InstanceService.Resolved resolved = new InstanceService().resolve(instance.get(InstanceModel.ID));
            if (!(resolved.runtime() instanceof GuestAddressSupport support)) {
                return new Reading(List.of(), null);
            }
            return reading(support.guestAddresses(resolved.spec().handle(), READ_TIMEOUT_MS));
        } catch (Exception unreadable) {
            Blast.log("GUEST ADDRESSES: addresses of instance", instance.get(InstanceModel.ID), "unreadable:",
                unreadable.getMessage());
            return new Reading(List.of(), "network_unreachable");
        }
    }

    /** @return what a report says: its interfaces, or that a guest without one address reports nothing at all */
    private static @NonNull Reading reading(GuestAddressSupport.@NonNull GuestReport report) {
        boolean addressed = report.interfaces().stream().anyMatch(nic -> !nic.addresses().isEmpty());
        return report.silent() && !addressed ? new Reading(report.interfaces(), "network_guest_silent")
            : new Reading(report.interfaces(), null);
    }

    /**
     * The addresses of the guests of several apps on one server, each read as {@link #of} reads one, the driver of a
     * kind built once for them all, so a page listing them asks the database the same whatever their number.
     *
     * AIDEV-NOTE: a guest's handle is its id's controller-scoped handle ({@code InstanceSpec.forInstance}), as every
     * guest kind names its workload, so no spec is resolved per app.
     *
     * @param serverName the name of the server every app runs on
     * @return each app's reading by its id; never throws
     */
    public static @NonNull Map<Integer, Reading> ofAll(@NonNull String serverName, @NonNull List<Row> apps) {
        Map<Integer, Reading> readings = new LinkedHashMap<>();
        Map<String, Object> drivers = new HashMap<>();
        for (Row app : apps) {
            Integer id = app.get(InstanceModel.ID);
            if (!InstanceModel.STATUS_RUNNING.equals(app.get(InstanceModel.STATUS))) {
                readings.put(id, new Reading(List.of(), "network_not_running"));
                continue;
            }
            InstanceKindHandler handler = InstanceKinds.handlerOf(app);
            if (handler == null) {
                readings.put(id, new Reading(List.of(), null));
                continue;
            }
            try {
                Object driver = drivers.computeIfAbsent(String.valueOf((Object) app.get(InstanceModel.KIND)),
                    kind -> handler.runtimeFor(serverName));
                readings.put(id, driver instanceof GuestAddressSupport support ? reading(support.guestAddresses(
                    ControllerScope.handle(ControllerScope.KIND_INSTANCE, id), READ_TIMEOUT_MS))
                    : new Reading(List.of(), null));
            } catch (Exception unreadable) {
                Blast.log("GUEST ADDRESSES: addresses of instance", id, "unreadable:", unreadable.getMessage());
                readings.put(id, new Reading(List.of(), "network_unreachable"));
            }
        }
        return readings;
    }

    /** @return how one interface is named: with the network it is on when the daemon names one */
    public static @NonNull Microcopy interfaceName(GuestAddressSupport.@NonNull GuestInterface nic) {
        return nic.network().isEmpty() ? Microcopy.literal(nic.name())
            : HohenheimMicrocopy.INSTANCE_OVERVIEW.of("network_interface").withArg("name", nic.name())
                .withArg("network", nic.network());
    }

    /**
     * One line a reading says.
     *
     * @param name the interface it is about; null for the one line saying why there is no address
     */
    public record Line(@Nullable Microcopy name, @NonNull Microcopy value) {
    }

    /** @return what a reading says: a line per interface, or the one line saying why there is none; never empty */
    public static @NonNull List<Line> lines(@NonNull Reading reading) {
        String missing = reading.missing();
        if (missing != null) {
            return List.of(new Line(null, HohenheimMicrocopy.INSTANCE_OVERVIEW.of(missing)));
        }
        List<Line> lines = new ArrayList<>();
        for (GuestAddressSupport.GuestInterface nic : reading.interfaces()) {
            lines.add(new Line(interfaceName(nic), nic.addresses().isEmpty()
                ? HohenheimMicrocopy.INSTANCE_OVERVIEW.of("network_no_address")
                : Microcopy.literal(String.join(", ", nic.addresses()))));
        }
        return lines.isEmpty() ? List.of(new Line(null, HohenheimMicrocopy.INSTANCE_OVERVIEW.of("network_no_address")))
            : lines;
    }

    /** @return the reading in one sentence for an app's read: each interface with its addresses, or why there are none */
    public static @NonNull Microcopy said(@NonNull Reading reading) {
        List<Microcopy> said = new ArrayList<>();
        for (Line line : lines(reading)) {
            Microcopy name = line.name();
            said.add(name == null ? line.value() : HohenheimMicrocopy.INSTANCE_OVERVIEW.of("read_interface_addresses")
                .withArg("interface", name).withArg("addresses", line.value()));
        }
        return said.size() == 1 ? said.getFirst() : Microcopy.list(said);
    }
}
