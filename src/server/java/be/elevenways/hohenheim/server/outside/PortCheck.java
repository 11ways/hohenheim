package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.server.net.OutboundNetwork;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedFetcher;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;

/**
 * A TCP port: a connection to one of the host's addresses of the family, which says "it is there" and nothing more.
 *
 * AIDEV-NOTE: a stream site's public port has no address of its own: it is asked at its server's declared public
 * address of each family (none declared: not asked over it), and by its own server at the loopback, where the relay
 * listens on every address. A family the host has no address of is not asked over.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PortCheck implements CheckKind {

    PortCheck() {
    }

    @Override
    public @NonNull String token() {
        return "port";
    }

    @Override
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("kind_port");
    }

    @Override
    public boolean perFamily() {
        return true;
    }

    @Override
    public boolean askedByOwnerOnly() {
        return false;
    }

    @Override
    public @NonNull CheckAnswer ask(@NonNull CheckTarget target, @Nullable CheckFamily family,
                                    @NonNull CheckAsker asker) {
        Integer port = target.port();
        if (port == null) {
            return CheckAnswer.NOT_ASKED;
        }
        Now.Stopwatch watch = Now.stopwatch();
        if (asker.asksItself(target)) {
            try (Socket ignored = PinnedFetcher.DIRECT.connect(InetAddress.getLoopbackAddress(), port,
                    (int) CheckAsker.CONNECT.toMillis())) {
                return new CheckAnswer.Answered(CheckFailure.ANSWERED, watch.realNanos() / 1000);
            } catch (IOException refused) {
                return new CheckAnswer.Failed(CheckFailure.NO_ANSWER, null);
            }
        }
        String host = target.address() != null ? target.address() : declared(target, family);
        if (host == null) {
            return CheckAnswer.NOT_ASKED;
        }
        CheckAnswer unasked = CheckAsker.named(host, family).answer();
        if (unasked != null) {
            return unasked;
        }
        OutboundUrlGuard.Verdict verdict = asker.guard(family, "tcp")
            .check("tcp://" + bracketed(host) + ":" + port, CheckAsker.CONNECT);
        if (verdict instanceof OutboundUrlGuard.Refused refused) {
            return refused.kind() == OutboundUrlGuard.RefusalKind.POLICY ? CheckAnswer.REFUSED
                : new CheckAnswer.Failed(CheckFailure.NO_NAME, null);
        }
        for (InetAddress address : ((OutboundUrlGuard.Allowed) verdict).addresses()) {
            try (Socket ignored = OutboundNetwork.connect(address, port, (int) CheckAsker.CONNECT.toMillis())) {
                return new CheckAnswer.Answered(CheckFailure.ANSWERED, watch.realNanos() / 1000);
            } catch (IOException | RuntimeException refused) {
                // The next address of the family is tried.
            }
        }
        return new CheckAnswer.Failed(CheckFailure.NO_ANSWER, null);
    }

    /** @return the first public address the target's server declares of the family (any for none), null for none */
    private static @Nullable String declared(@NonNull CheckTarget target, @Nullable CheckFamily family) {
        for (String address : target.ownerAddresses()) {
            try {
                if (family == null || family.admits(InetAddress.ofLiteral(address))) {
                    return address;
                }
            } catch (IllegalArgumentException unreadable) {
                // A declared address this build cannot read is passed over.
            }
        }
        return null;
    }

    /**
     * A watched port with a name of its own is called by that name alone ("Mail stopped answering"), the port standing
     * in the text; a stream site's port is called by its site and its port, as the site names no single port.
     */
    @Override
    public @NonNull Microcopy down(@NonNull CheckTarget target, @Nullable CheckFamily family) {
        return namedAlone(target)
            ? HohenheimMicrocopy.OUTSIDE_CHECK.of("named_down_subject").withArg("name", target.name())
            : HohenheimMicrocopy.OUTSIDE_CHECK.of("port_down_subject").withArg("name", target.name())
                .withArg("port", String.valueOf(target.port()));
    }

    @Override
    public @NonNull Microcopy again(@NonNull CheckTarget target) {
        return namedAlone(target)
            ? HohenheimMicrocopy.OUTSIDE_CHECK.of("named_again_subject").withArg("name", target.name())
            : HohenheimMicrocopy.OUTSIDE_CHECK.of("port_again_subject").withArg("name", target.name())
                .withArg("port", String.valueOf(target.port()));
    }

    /** @return whether it is a watched port a person named, whose name alone says which port it is */
    private static boolean namedAlone(@NonNull CheckTarget target) {
        return target.siteId() == null && target.named();
    }

    /** @return an IPv6 literal in brackets, anything else as it is */
    static @NonNull String bracketed(@NonNull String host) {
        return host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host;
    }
}
