package be.elevenways.hohenheim.server.proxy;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.SystemUserModel;
import be.elevenways.hohenheim.ports.StreamProtocol;
import be.elevenways.hohenheim.server.util.LoopbackPeers;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Retry;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.setting.SettingDefinition;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.BindException;
import java.net.UnknownHostException;
import java.time.Duration;

/**
 * A listener port the kernel refused, in the words of what an operator changes: the port, the setting that moves it,
 * and for a privileged port the capability that allows it.
 *
 * AIDEV-NOTE: the JDK carries a bind's errno only as its message text ("Permission denied" is EACCES, "Address already
 * in use" is EADDRINUSE); every other failure keeps its raw message.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class ListenerBindFailures {

    private static final String PERMISSION_DENIED = "Permission denied";
    private static final String ADDRESS_IN_USE = "Address already in use";
    private static final String NOT_HERE = "Cannot assign requested address";

    /** The bind refusals this explains, each the suffix of its sentence's key. */
    private static final String PRIVILEGED = "port_privileged";
    private static final String IN_USE = "port_in_use";

    /**
     * How long a listener waits for its port while a predecessor still holds it: the process a restart replaces lets
     * go of it while it shuts down.
     */
    static final Duration HOLD_BUDGET = Duration.ofSeconds(20);

    /** The waits between binds of a port a predecessor holds. */
    private static final Backoff HOLD_PACE = Backoff.exponential(Duration.ofMillis(250), 2, Duration.ofSeconds(2));

    private ListenerBindFailures() {}

    /**
     * Binds a listener port, holding on while a predecessor still has it: another process of this process's own
     * account ({@link LoopbackPeers#heldByOwnAccountElsewhere}). A port another account or this process itself holds,
     * any other refusal, and one still held after {@link #HOLD_BUDGET} are thrown as they came. The wait is said in the
     * log once.
     *
     * @param listener the listener's name in the log ("HTTP", "HTTPS")
     * @param bind     one bind attempt, releasing whatever it opened when it fails
     * @return what the bind answered
     */
    static <T> T holding(@NonNull String listener, int port, Retry.@NonNull Attempt<T, Exception> bind)
            throws Exception {
        return Retry.of(HOLD_PACE, Integer.MAX_VALUE).within(HOLD_BUDGET)
            .judgedBy(failure -> IN_USE.equals(refusalOf(failure)) && LoopbackPeers.heldByOwnAccountElsewhere(port)
                ? Retry.Verdict.AGAIN : Retry.Verdict.FINAL)
            .run(new Retry.Observer() {
                private boolean said;

                @Override
                public void retrying(int attempt, @NonNull Duration wait) {
                    if (!this.said) {
                        this.said = true;
                        Blast.log("Proxy " + listener + " port " + port + " is still held by the process before this"
                            + " one; trying again for up to " + HOLD_BUDGET.toSeconds() + "s while it lets go");
                    }
                }
            }, bind);
    }

    /**
     * @param failure the listener's start failure, its bind refusal anywhere in its cause chain
     * @param port    the port it tried to listen on
     * @param setting the setting naming that port
     * @return what to change, null when the failure is no bind refusal this knows
     */
    static @Nullable Microcopy explain(@NonNull Throwable failure, int port, @NonNull SettingDefinition<Integer> setting) {
        String refusal = refusalOf(failure);
        return refusal == null ? null : HohenheimMicrocopy.ATTENTION_DETAIL.of("listener_" + refusal)
            .withArg("port", String.valueOf(port)).withArg("setting", setting.getPath());
    }

    /**
     * A stream port the proxy could not open: which port, who holds it when the kernel says it is taken, and what to
     * do; a failure this does not know keeps its raw message.
     */
    static @NonNull Microcopy explainStream(@NonNull Throwable failure, @NonNull String name, int port,
                                            @NonNull StreamProtocol protocol) {
        String refusal = refusalOf(failure);
        Microcopy words = HohenheimMicrocopy.ATTENTION_DETAIL.of("stream_" + (refusal == null ? "port_failed" : refusal))
            .withArg("name", name).withArg("port", String.valueOf(port)).withArg("protocol", protocol.token())
            .withArg("reason", String.valueOf(failure.getMessage()));
        if (IN_USE.equals(refusal)) {
            // A UDP-only stream asks the UDP tables; one forwarding TCP fails on its TCP bind first.
            words = words.withArg("holder", holderOf(port, !protocol.forwardsTcp()));
        }
        return words;
    }

    /**
     * A listener bound to one address (the operator's setting, {@code 0.0.0.0} for every address, or one the server
     * holds, as the VPN address) that would not start: the address and port, who holds them when the kernel says they
     * are taken, an address that is not this server's, and the settings that move it. Any other failure is said
     * without its own words, which are English and only the log's.
     *
     * AIDEV-NOTE: measured on daystrom 2026-12-06 with the binds DnsServer makes: systemd-resolved holds 53 on
     * 127.0.0.53 and 127.0.0.54 and Incus's dnsmasq on its bridge's address, so 0.0.0.0:53 (and [::]:53) is refused
     * "Address already in use" over UDP and TCP, while the server's own LAN address binds beside them. The holder is
     * looked up in the tables of the transport whose bind was refused ({@link TransportBind}), unknown without one.
     *
     * @param addressSetting the setting naming the address, null when the address is no setting of its own
     */
    public static @NonNull Microcopy explainAt(@NonNull Throwable failure, @NonNull String address, int port,
                                               @Nullable SettingDefinition<String> addressSetting,
                                               @NonNull SettingDefinition<Integer> portSetting) {
        String refusal = refusalOf(failure);
        if (PRIVILEGED.equals(refusal)) {
            return explain(failure, port, portSetting);
        }
        String what = IN_USE.equals(refusal) ? "in_use" : notHere(failure) && addressSetting != null ? "not_here"
            : "failed";
        Microcopy words = HohenheimMicrocopy.ATTENTION_DETAIL.of((addressSetting == null ? "listener_fixed_"
                : "listener_address_") + what)
            .withArg("address", address).withArg("port", String.valueOf(port))
            .withArg("port_setting", portSetting.getPath());
        if (addressSetting != null) {
            words = words.withArg("address_setting", addressSetting.getPath());
        }
        return IN_USE.equals(refusal) ? words.withArg("holder", holderOfRefused(failure, port)) : words;
    }

    /**
     * A bind the kernel refused on one transport of a listener that binds UDP and TCP on one port, so who holds the
     * port is looked up in that transport's tables.
     */
    public static final class TransportBind extends IOException {

        private final boolean udp;

        /** @param refused the kernel's refusal, kept as the cause and its words */
        public TransportBind(boolean udp, @NonNull IOException refused) {
            super(refused.getMessage(), refused);
            this.udp = udp;
        }

        /** @return whether the refused bind was the UDP one */
        public boolean udp() {
            return this.udp;
        }
    }

    /** @return who holds the port by the tables of the transport refused, unknown when the failure names none */
    private static @NonNull Microcopy holderOfRefused(@NonNull Throwable failure, int port) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof TransportBind refused) {
                return holderOf(port, refused.udp());
            }
        }
        return HohenheimMicrocopy.ATTENTION_DETAIL.of("stream_port_holder_unknown");
    }

    /** @return whether the failure says the address is none of this server's, or names no address at all */
    private static boolean notHere(@NonNull Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException || cause instanceof BindException bind
                    && bind.getMessage() != null && bind.getMessage().contains(NOT_HERE)) {
                return true;
            }
        }
        return false;
    }

    /** @return who holds a port this process could not bind: the account its socket runs as, when the kernel says */
    private static @NonNull Microcopy holderOf(int port, boolean udp) {
        Integer uid = LoopbackPeers.listenerOwnerOf(port, udp);
        if (uid == null) {
            return HohenheimMicrocopy.ATTENTION_DETAIL.of("stream_port_holder_unknown");
        }
        Row user = Models.get(SystemUserModel.class).find().where(SystemUserModel.UID.eq(uid)).first();
        String account = user != null && user.get(SystemUserModel.NAME) instanceof String known ? known
            : "uid " + uid;
        return HohenheimMicrocopy.ATTENTION_DETAIL.of("stream_port_holder_user").withArg("user", account);
    }

    /** @return the known bind refusal anywhere in the cause chain, null when there is none */
    private static @Nullable String refusalOf(@NonNull Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (!(cause instanceof BindException bind) || bind.getMessage() == null) {
                continue;
            }
            String refusal = bind.getMessage().contains(PERMISSION_DENIED) ? PRIVILEGED
                : bind.getMessage().contains(ADDRESS_IN_USE) ? IN_USE : null;
            if (refusal != null) {
                return refusal;
            }
        }
        return null;
    }
}
