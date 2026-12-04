package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.InetAddress;
import java.time.Duration;

/**
 * A machine that answers nothing but a ping: the system's ping program, once, to the first address of the family the
 * guard admits.
 *
 * AIDEV-NOTE: Java cannot send an ICMP echo without raw sockets, so the program runs through Subprocess. Such a thing
 * usually sits on a home network, so only the server that holds it asks it, under its own guard (private networks
 * only where its host declares checks_private_networks). The ping dials the vetted address itself, never through the
 * installed network's router, so no test fixture can stand in for it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PingCheck implements CheckKind {

    /** How long the program may run in all. */
    private static final Duration LIMIT = Duration.ofSeconds(5);

    PingCheck() {
    }

    @Override
    public @NonNull String token() {
        return "ping";
    }

    @Override
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("kind_ping");
    }

    @Override
    public boolean perFamily() {
        return true;
    }

    @Override
    public boolean askedByOwnerOnly() {
        return true;
    }

    @Override
    public @NonNull CheckAnswer ask(@NonNull CheckTarget target, @Nullable CheckFamily family,
                                    @NonNull CheckAsker asker) {
        if (target.address() == null || family == null) {
            return CheckAnswer.NOT_ASKED;
        }
        OutboundUrlGuard.Verdict verdict = asker.guard(family, "ping")
            .check("ping://" + PortCheck.bracketed(target.address()), CheckAsker.CONNECT);
        if (verdict instanceof OutboundUrlGuard.Refused refused) {
            return refused.kind() == OutboundUrlGuard.RefusalKind.POLICY ? CheckAnswer.REFUSED
                : new CheckAnswer.Failed(CheckFailure.NO_NAME, null);
        }
        InetAddress address = ((OutboundUrlGuard.Allowed) verdict).addresses().getFirst();
        if (ServerPrograms.missing(HostShell.local(), ServerPrograms.PING)) {
            return new CheckAnswer.NotAsked(CheckUnasked.PING_MISSING);
        }
        ProcessOutcome outcome = Subprocess.of(ServerPrograms.PING.command(), "-n", "-c", "1", "-W", "2",
                family == CheckFamily.IPV6 ? "-6" : "-4", address.getHostAddress())
            .timeout(LIMIT)
            .run();
        return outcome.succeeded()
            ? new CheckAnswer.Answered(CheckFailure.ANSWERED, outcome.elapsed().toNanos() / 1000)
            : new CheckAnswer.Failed(CheckFailure.NO_ANSWER, null);
    }
}
