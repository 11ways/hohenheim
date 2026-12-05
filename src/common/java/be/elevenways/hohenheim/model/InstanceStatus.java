package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * THE instance status vocabulary: every stored {@code instances.status} token with the facts
 * the rest of the code classifies it by.
 *
 * AIDEV-NOTE: the tokens stay the {@code InstanceModel.STATUS_*} string constants (stored
 * data and compile-time constants callers already use); each member DECLARES its token from
 * that constant, the ManagedDatabase.Engine binding. What moved here are the three
 * hand-kept lists that used to sit beside them: {@code isOperable} was a DENYLIST (a status
 * added later became operable by default) and the live-guest list that gates the isolation
 * sweeps failed OPEN the same way. Every fact is now an exhaustive switch without a default,
 * so a new member does not compile until it is classified, and an unknown stored token
 * resolves to no member at all and every predicate reads false (fail closed).
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public enum InstanceStatus {

    CREATED(InstanceModel.STATUS_CREATED, "Created", "circle", ColorHue.GRAY),
    STARTING(InstanceModel.STATUS_STARTING, "Starting", "hourglass-half", ColorHue.BLUE),
    RUNNING(InstanceModel.STATUS_RUNNING, "Running", "circle-play", ColorHue.GREEN),
    STOPPED(InstanceModel.STATUS_STOPPED, "Stopped", "circle-stop", ColorHue.ORANGE),
    ERROR(InstanceModel.STATUS_ERROR, "Error", "circle-exclamation", ColorHue.RED),
    CAPTURING(InstanceModel.STATUS_CAPTURING, "Capturing", "camera", ColorHue.BLUE),
    RESTORING(InstanceModel.STATUS_RESTORING, "Restoring", "clock-rotate-left", ColorHue.BLUE),
    MIGRATING(InstanceModel.STATUS_MIGRATING, "Migrating", "arrow-right-arrow-left", ColorHue.BLUE),
    DESTROYING(InstanceModel.STATUS_DESTROYING, "Destroying", "trash-can", ColorHue.BLUE);

    private final String token;
    private final String displayName;
    private final String icon;
    private final BadgeColor color;

    InstanceStatus(String token, String displayName, String icon, BadgeColor color) {
        this.token = token;
        this.displayName = displayName;
        this.icon = icon;
        this.color = color;
    }

    /** The stored token. */
    public @NonNull String token() {
        return this.token;
    }

    /** The English display name the status field declares beside its label. */
    public @NonNull String displayName() {
        return this.displayName;
    }

    /** The badge icon name. */
    public @NonNull String icon() {
        return this.icon;
    }

    /** The badge colour token. */
    public @NonNull BadgeColor color() {
        return this.color;
    }

    /** The translated label of the status badge. */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.INSTANCE_STATUS.of(this.token);
    }

    /**
     * Whether another operator operation may start on a record in this status: false for
     * the in-flight statuses whose operation must finish first (capture, restore,
     * migration, a destroy), which {@code InstanceOperationGuard.requireOperable} refuses on and the
     * admin surfaces ask to explain a dead control.
     */
    public boolean operable() {
        return switch (this) {
            case CREATED, STARTING, RUNNING, STOPPED, ERROR -> true;
            case CAPTURING, RESTORING, MIGRATING, DESTROYING -> false;
        };
    }

    /**
     * Whether a record in this status is being destroyed: its cleanup is done and only its end (stopped, trashed)
     * remains, so whoever claims it next FINISHES the destroy and never runs or resumes it.
     *
     * AIDEV-NOTE: the durable half of a destroy whose end is written once its claim was let go: a rival controller
     * that claims the record before that publication drops the end, and this status is what tells it to write the end
     * itself (InstanceOperationLock, InstanceStatusReconciler, InstanceService.recoverInterrupted).
     */
    public boolean terminating() {
        return switch (this) {
            case DESTROYING -> true;
            case CREATED, STARTING, RUNNING, STOPPED, ERROR, CAPTURING, RESTORING, MIGRATING -> false;
        };
    }

    /**
     * Whether a workload in this status may be ON THE BRIDGE and must therefore be
     * kernel-verified by the isolation sweeps.
     *
     * AIDEV-NOTE: {@code error} is IN: a readiness timeout stamps error and stops nothing,
     * so the guest keeps running with its record claiming failure. The three protected
     * statuses are deliberately OUT although their guests can be live: a sweep's terminal
     * action is a stop, and stop is exactly what their declared contract refuses; their
     * exposure is bounded by the operation's own lifetime and the next sweep after it.
     * {@code created} and {@code stopped} name no guest at all, and neither does
     * {@code destroying}: its workload was removed before the status was written.
     */
    public boolean liveGuest() {
        return switch (this) {
            case STARTING, RUNNING, ERROR -> true;
            case CREATED, STOPPED, CAPTURING, RESTORING, MIGRATING, DESTROYING -> false;
        };
    }

    /**
     * Whether the RECORD still leaves something traffic could reach, so a site's
     * {@code instance} upstream resolves an address for it.
     *
     * AIDEV-NOTE: wider than {@link #liveGuest}: the protected statuses keep their
     * container running (a backup must not 503 the site it protects) and {@code error}'s
     * own words are "the daemon may disagree". Only the statuses that claim no workload
     * are out, which is what lets the status reconciler's correction reach the proxy;
     * {@code destroying}'s workload and exposing sites are gone before it is written.
     */
    public boolean servable() {
        return switch (this) {
            case STARTING, RUNNING, ERROR, CAPTURING, RESTORING, MIGRATING -> true;
            case CREATED, STOPPED, DESTROYING -> false;
        };
    }

    /**
     * Whether the record was ever deployed: {@code created} is the status of a record nobody deployed yet, so there is
     * nothing to restart and its verdict is "not deployed yet", never a stopped workload.
     */
    public boolean deployed() {
        return switch (this) {
            case STARTING, RUNNING, STOPPED, ERROR, CAPTURING, RESTORING, MIGRATING, DESTROYING -> true;
            case CREATED -> false;
        };
    }

    /**
     * Whether starting a record in this status would bring something up: false while it already runs or is starting,
     * and while another operation holds it or it is being destroyed. A machine offers Start only here; a code deploy is
     * offered regardless, because deploying again ships its code again.
     */
    public boolean startable() {
        return switch (this) {
            case CREATED, STOPPED, ERROR -> true;
            case STARTING, RUNNING, CAPTURING, RESTORING, MIGRATING, DESTROYING -> false;
        };
    }

    /**
     * Whether something runs that a stop or a restart takes down: a record starting, running or running after an
     * error. Stop and Restart are offered only here; a record another operation holds waits for it.
     */
    public boolean stoppable() {
        return switch (this) {
            case STARTING, RUNNING, ERROR -> true;
            case CREATED, STOPPED, CAPTURING, RESTORING, MIGRATING, DESTROYING -> false;
        };
    }

    /**
     * Whether a record that reaches this status leaves its stored stoppage behind: it runs again, starts, or was
     * stopped or never deployed, so what stopped it with an error is history, Recent's to tell. False for ERROR, which
     * the stoppage describes, and for the in-flight statuses, whose operation puts back the status it found (an ERROR
     * with its cause) or names its own.
     */
    public boolean endsStoppage() {
        return switch (this) {
            case CREATED, STARTING, RUNNING, STOPPED -> true;
            case ERROR, CAPTURING, RESTORING, MIGRATING, DESTROYING -> false;
        };
    }

    /**
     * THE token-to-member lookup.
     *
     * @return the member storing exactly this token, or null for an unknown token
     */
    public static @Nullable InstanceStatus forToken(@Nullable String token) {
        for (InstanceStatus status : values()) {
            if (status.token.equals(token)) {
                return status;
            }
        }
        return null;
    }

    /** The tokens of every member the predicate accepts, in declaration order. */
    public static @NonNull List<String> tokensWhere(@NonNull Predicate<InstanceStatus> fact) {
        List<String> tokens = new ArrayList<>();
        for (InstanceStatus status : values()) {
            if (fact.test(status)) {
                tokens.add(status.token);
            }
        }
        return List.copyOf(tokens);
    }
}
