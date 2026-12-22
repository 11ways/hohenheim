package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.instance.ReadinessKind;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.runtime.ConsoleStreamSupport;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.runtime.PortPublication;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import java.io.IOException;
import java.time.Duration;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import static be.elevenways.hohenheim.RawValues.trimmed;


/**
 * WHEN a freshly started workload counts as ready, per its template's
 * {@link ReadinessKind} -- the enforcement half of a vocabulary that until now only
 * existed as a stored column.
 *
 * AIDEV-NOTE: two of the three kinds live here and one does not, and that split is
 * deliberate rather than an omission. {@code console_line} needs the console attached
 * BETWEEN create and start (a line printed in the first instant must not be missed), which
 * is why {@code InstanceConsoles} owns it and stamps {@code starting} until the line
 * appears. {@code port} and {@code http} can only be answered after the workload is up and
 * its host port is known, so they are a blocking probe at the end of the deploy. Putting
 * all three in one place would mean either attaching a console to every workload or
 * probing before the port exists.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class InstanceReadiness {

    /** How long a port or http probe waits before the deploy is refused. */
    static final long WINDOW_MS = 90 * 1000;

    private static final long INTERVAL_MS = 500;

    /** How much of a run's first output is looked through for its readiness line. */
    private static final Duration LINE_WITHIN = Duration.ofMinutes(10);

    private InstanceReadiness() {
    }

    /**
     * The readiness kind this record's template declares.
     *
     * @return null when the record has no template, or when the template's stored value is
     *         not a member -- unknown fails CLOSED to "nothing to wait for" rather than to
     *         a guess about which probe was meant
     */
    public static @Nullable ReadinessKind declaredKind(@NonNull Row instance) {
        Integer templateId = instance.get(InstanceModel.TEMPLATE_ID);
        Row template = Models.get(InstanceTemplateModel.class).findById(templateId);
        return template == null
            ? null : ReadinessKind.forToken(template.get(InstanceTemplateModel.READINESS_KIND));
    }

    /** @return the console line a start of this record waits for, null when its template asks for none */
    static @Nullable String awaitedLine(@NonNull Row instance) {
        Row template = Models.get(InstanceTemplateModel.class).findById(instance.get(InstanceModel.TEMPLATE_ID));
        return template == null || ReadinessKind.forToken(template.get(InstanceTemplateModel.READINESS_KIND))
            != ReadinessKind.CONSOLE_LINE ? null
            : Texts.trimmedOrNull(template.get(InstanceTemplateModel.READINESS_LINE));
    }

    /**
     * Whether a running workload whose start nobody watches any more answers now that it is ready: one look at each of
     * its health check, what its console printed in this run and, once the line had its whole window, its port.
     *
     * AIDEV-NOTE: false is "nothing says so", never "not ready". The port waits for the window because the template asked
     * for a line rather than for the port: until then the line may still come.
     */
    static boolean answersReady(InstanceService.@NonNull Resolved resolved, @NonNull InstanceStatus live) {
        if (!live.runningStill()) {
            return false;
        }
        if (live.health() == InstanceStatus.HealthState.HEALTHY) {
            return true;
        }
        Row instance = resolved.row();
        String line = awaitedLine(instance);
        if (line != null) {
            if (printed(resolved, line)) {
                return true;
            }
            if (InstanceConsoles.readinessWindowOpen(instance.get(InstanceModel.STARTED_AT))) {
                return false;
            }
        }
        Integer port = publishedPortOf(live);
        // A template edited since asks for no line, and without a port a start of it now would read running at once.
        return port == null ? line == null : PublishedPortProbe.forHost(resolved.serverId()).serves(port);
    }

    private static boolean printed(InstanceService.@NonNull Resolved resolved, @NonNull String line) {
        if (!(resolved.runtime() instanceof ConsoleStreamSupport console)) {
            return false;
        }
        try {
            return console.printedThisRun(resolved.spec().handle(), line, LINE_WITHIN);
        } catch (IOException unread) {
            Blast.log("READINESS: could not read what", resolved.spec().handle(), "printed -", unread.getMessage());
            return false;
        }
    }

    /** The template's {@code readiness_target}: an http path, or blank. */
    static @NonNull String declaredTarget(@NonNull Row instance) {
        Integer templateId = instance.get(InstanceModel.TEMPLATE_ID);
        Row template = templateId == null
            ? null : Models.get(InstanceTemplateModel.class).findById(templateId);
        String target = template == null
            ? null : template.get(InstanceTemplateModel.READINESS_TARGET);
        return trimmed(target);
    }

    /**
     * Block until the workload answers its declared readiness probe.
     *
     * @throws Violations {@code readiness_timed_out} -- a workload that never answered must
     *         not be stamped running, because the surface would then say "up" about
     *         something nothing has ever reached
     */
    public static void await(@NonNull Row instance, @NonNull InstanceStatus status) {
        await(instance, status, PublishedPortProbe.local());
    }

    /**
     * {@link #await(Row, InstanceStatus)} through the probe lane of the workload's host;
     * a deploy passes {@code PublishedPortProbe.forHost(serverId)}, because the port is
     * published on THAT host's loopback.
     *
     * @throws Violations {@code readiness_timed_out} or {@code readiness_needs_port}
     */
    public static void await(@NonNull Row instance, @NonNull InstanceStatus status,
                             @NonNull PublishedPortProbe lane) {

        ReadinessKind kind = declaredKind(instance);

        if (kind == null || kind == ReadinessKind.CONSOLE_LINE) {
            // console_line is the console hub's; see the class note.
            return;
        }

        Integer port = publishedPortOf(status);

        if (port == null) {
            // AIDEV-NOTE: the two kinds differ HERE, and deliberately. A workload that
            // publishes no port has nothing for a PORT probe to connect to, and refusing
            // would gate every templated workload that simply is not a service (the stored
            // column's default is `port`, so "declared" and "meant it" cannot be told
            // apart) -- it is logged instead. HTTP is different: it names a PATH the
            // operator wrote down, and there is no honest way to answer it without a port,
            // so it refuses rather than reporting a probe it never ran.
            if (kind == ReadinessKind.HTTP) {
                throw Violations.ofForm(HohenheimViolations.instanceRefusalText("readiness_needs_port", instance, null)
                    .withArg("kind", kind.label()).withArg("reason", ""));
            }
            Blast.log("READINESS:", instance.get(InstanceModel.NAME),
                "declares port readiness but publishes no port; nothing to wait for");
            return;
        }

        switch (kind) {
            case PORT -> awaitPort(instance, port, lane);
            case HTTP -> ReleaseEngine.probe(port, declaredTarget(instance), lane);
            case CONSOLE_LINE -> { }
        }
    }

    /** Wait for a TCP connect to succeed on the published host port. */
    private static void awaitPort(@NonNull Row instance, int port,
                                  @NonNull PublishedPortProbe lane) {

        long deadline = Now.millis() + WINDOW_MS;
        String lastReason = "";

        while (Now.millis() < deadline) {
            if (lane.accepts(port)) {
                return;
            }
            lastReason = "connection refused";
            try {
                Pace.sleep(Duration.ofMillis(INTERVAL_MS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        Blast.log("READINESS: port", port, "never opened -", lastReason);
        throw Violations.ofForm(HohenheimViolations.instanceRefusalText("readiness_timed_out", instance, null)
            .withArg("kind", ReadinessKind.PORT.label()).withArg("reason", lastReason));
    }

    /** @return the first TCP port the workload publishes, null for none: a UDP port takes no connection to probe */
    private static @Nullable Integer publishedPortOf(@NonNull InstanceStatus status) {
        return status.publishedPorts().stream()
            .filter(published -> PortPublication.TCP.equals(published.protocol()))
            .map(InstanceStatus.PublishedPort::hostPort).findFirst().orElse(null);
    }
}
