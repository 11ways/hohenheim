package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.server.RecordNames;
import be.elevenways.hohenheim.server.host.system.MachineServices;
import be.elevenways.hohenheim.server.host.system.SystemStarts;
import be.elevenways.hohenheim.server.instance.ServerStarts;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A restart of a server, asked by an operator and never implied by anything else: what it means for the apps that run
 * there (they stop and come back in their start order, {@link ServerStarts}), and the restart itself through the
 * server's privileged helper ({@link PrivilegedHelper.Verb#SERVER_RESTART}).
 *
 * AIDEV-NOTE: Hohenheim stops no app itself: the machine's own shutdown stops its Incus and Docker daemons and their
 * guests, and what ran comes back as after any start of the server (ServerStarts, InstanceStatusReconciler). The helper
 * schedules the restart ten seconds on, so the answer reaches whoever asked before the machine goes; on the server this
 * Hohenheim runs on that is its own answer too, given before it goes with the machine.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerRestart {

    private ServerRestart() {
    }

    /**
     * The apps of a server a restart stops, as they come back.
     *
     * @param ordered  the names of those with a start order, in it
     * @param together the names of those without one, which come back together after them
     */
    public record Returning(@NonNull List<String> ordered, @NonNull List<String> together) {

        /** @return how many apps a restart stops */
        public int count() {
            return this.ordered.size() + this.together.size();
        }

        /** @return the order they come back in, in words: "Windows test, Build runner, then together: Status page" */
        public @NonNull Microcopy order() {
            Microcopy ordered = Microcopy.list(this.ordered.stream().map(Microcopy::literal).toList());
            Microcopy together = Microcopy.list(this.together.stream().map(Microcopy::literal).toList());
            if (this.together.isEmpty()) {
                return ordered;
            }
            return this.ordered.isEmpty() ? together : HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_order_then")
                .withArg("ordered", ordered).withArg("together", together);
        }
    }

    /**
     * @return the apps running on the server, named as the Apps list names them (a release by its application, a
     *         stack's service by its stack), in the order a start of the server brings them back; at most six reads
     */
    public static @NonNull Returning returning(@NonNull Row server) {
        List<Row> running = new ArrayList<>();
        for (Row instance : Models.get(InstanceModel.class).find()
                .where(InstanceModel.HOST_ID.eq(server.get(HostModel.ID))).all()) {
            Object status = instance.get(InstanceModel.STATUS);
            if (!InstanceModel.SOFT_DELETE.isTrashed(instance) && (InstanceModel.STATUS_RUNNING.equals(status)
                    || InstanceModel.STATUS_STARTING.equals(status))) {
                running.add(instance);
            }
        }
        List<StartOrder.Place> places = ServerStarts.placesOf(running);
        Set<Integer> appIds = new LinkedHashSet<>();
        Set<Integer> stackIds = new LinkedHashSet<>();
        for (StartOrder.Place place : places) {
            Integer instanceId = idOf(place, "instance:");
            Integer stackId = idOf(place, "stack:");
            if (instanceId != null) {
                appIds.add(instanceId);
            } else if (stackId != null) {
                stackIds.add(stackId);
            }
        }
        Map<Integer, String> apps = RecordNames.byId(InstanceModel.class, InstanceModel.ID, InstanceModel.NAME, appIds);
        Map<Integer, String> stacks = RecordNames.byId(StackModel.class, StackModel.ID, StackModel.NAME, stackIds);
        Map<String, StartOrder.Place> named = new LinkedHashMap<>();
        for (StartOrder.Place place : places) {
            Integer instanceId = idOf(place, "instance:");
            Integer stackId = idOf(place, "stack:");
            String name = instanceId != null ? apps.get(instanceId) : stackId != null ? stacks.get(stackId) : null;
            // A workload made for another record (a managed database's engine) comes back as its server's start brings
            // it, and is no app the operator named.
            if (name != null) {
                named.putIfAbsent(name, place);
            }
        }
        List<Map.Entry<String, StartOrder.Place>> sorted = new ArrayList<>(named.entrySet());
        sorted.sort(Map.Entry.comparingByValue(StartOrder.STARTS_FIRST));
        List<String> ordered = new ArrayList<>();
        List<String> together = new ArrayList<>();
        for (Map.Entry<String, StartOrder.Place> entry : sorted) {
            (entry.getValue().ordered() ? ordered : together).add(entry.getKey());
        }
        return new Returning(List.copyOf(ordered), List.copyOf(together));
    }

    /**
     * @return what a restart of the server means, as its dialog asks it: the apps that stop and the order they come
     *         back in, that the server and its apps cannot be reached meanwhile,
     *         and which services of the machine itself stay away after it
     */
    public static @NonNull Microcopy question(@NonNull Row server) {
        String name = ServerPrograms.nameOf(server);
        Returning returning = returning(server);
        Microcopy apps = returning.count() == 0
            ? HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_nothing_runs").withArg("server", name)
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_apps_return").withArg("server", name)
                .withArg("count", returning.count()).withArg("order", returning.order());
        return MachineServices.added(HohenheimMicrocopy.SERVER_OVERVIEW.of(ServerPrograms.isController(server)
                ? "restart_question_controller" : "restart_question").withArg("server", name).withArg("apps", apps),
            name, MachineServices.of(server));
    }

    /**
     * Restarts the server through its helper, ten seconds on. While one ordered before is under way nothing more is.
     *
     * @return what was started, in words: the server restarts, and the apps that stop come back in their order; or
     *         that it is restarting already
     * @throws DomainRefusal {@code server_restart_refused} in the helper's words
     */
    public static @NonNull Microcopy restart(@NonNull Row server) {
        String name = ServerPrograms.nameOf(server);
        Returning returning = returning(server);
        if (!SystemStarts.ordered(server)) {
            return HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_going").withArg("server", name);
        }
        HostShell shell = HostShell.forHost(server);
        // Asked at the press: the minute's reading may be older than what somebody just started by hand.
        MachineServices.Found services = MachineServices.ask(shell);
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell,
            PrivilegedHelper.Verb.SERVER_RESTART));
        if (!result.ok()) {
            SystemStarts.notRestarting(server);
            // A helper older than the restart refuses it: asked once again, the refusal says what it is now.
            Microcopy older = PrivilegedHelperCheck.verbRefusal(PrivilegedHelperCheck.askedNow(server),
                PrivilegedHelper.Verb.SERVER_RESTART);
            if (older != null) {
                throw new DomainRefusal(HohenheimRefusalReason.SERVER_RESTART_REFUSED, "server-restart refused on "
                    + name + " by an older helper: " + result.text(), older);
            }
            String last = "";
            for (String line : result.text().split("\n")) {
                if (!line.isBlank()) {
                    last = line.trim().replaceFirst("^hohenheim-helper: refused: ", "");
                }
            }
            throw new DomainRefusal(HohenheimRefusalReason.SERVER_RESTART_REFUSED, "server-restart refused on " + name
                + ": " + result.text(), HohenheimMicrocopy.VIOLATIONS.of("server_restart_refused_said")
                .withArg("server", name).withArg("said", last));
        }
        return MachineServices.added(returning.count() == 0
            ? HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_started_empty").withArg("server", name)
            : HohenheimMicrocopy.SERVER_OVERVIEW.of("restart_started").withArg("server", name)
                .withArg("count", returning.count()).withArg("order", returning.order()),
            name, services == null ? MachineServices.of(server) : services.stays());
    }

    /** @return the record id a start order's group names after {@code prefix}, null for another group */
    private static @Nullable Integer idOf(StartOrder.@NonNull Place place, @NonNull String prefix) {
        return place.group().startsWith(prefix) ? RawValues.parsedInt(place.group().substring(prefix.length()))
            : null;
    }
}
