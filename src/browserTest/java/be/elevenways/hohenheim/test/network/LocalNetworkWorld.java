package be.elevenways.hohenheim.test.network;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.network.LocalNetworkListener;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.common.util.Cleanups;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A server on this machine whose kernel a fake host shell answers (its local network 127.0.0.0/30 on {@link #PARENT},
 * the server at 127.0.0.1, the router 127.0.0.2, every read counted, silent on demand) and the name service's port
 * moved to a free one, for every test that switches a local network's names on in the shared JVM.
 *
 * AIDEV-NOTE: closing it removes the servers it made, gives the port back and lets the listener follow, so no
 * {@code LocalNetworkListener} socket outlives the test that opened one; every undo runs even when an earlier one
 * throws, and a world that fails while opening undoes what it set before it throws.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LocalNetworkWorld implements AutoCloseable {

    /** The {@code lan_parent} the fake kernel answers for. */
    public static final String PARENT = "n1test0";

    /** The route table and address table the fake shell answers for the server's kernel. */
    private static final String KERNEL = String.join("\n",
        "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT",
        PARENT + "\t00000000\t0200007F\t0003\t0\t0\t0\t00000000\t0\t0\t0",
        PARENT + "\t0000007F\t00000000\t0001\t0\t0\t0\tFCFFFFFF\t0\t0\t0",
        "--hohenheim-addresses--",
        "7: " + PARENT + "    inet 127.0.0.1/30 brd 127.0.0.3 scope host " + PARENT,
        "");

    private final AtomicInteger hostReads = new AtomicInteger();
    private final AtomicBoolean hostSilent = new AtomicBoolean();
    private final Cleanups undo = new Cleanups();
    private final int port;

    private LocalNetworkWorld() {
        try {
            Integer before = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dns.PORT);
            this.undo.add(() -> {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, before);
                LocalNetworkListener.follow();
            });
            HostShell.Shells shellsBefore = HostShell.SHELLS.installed();
            HostShell.Shells real = HostShell.SHELLS.require();
            HostShell.SHELLS.install(row -> {
                HostShell shell = real.of(row);
                return (script, timeout) -> {
                    if (!script.contains("/proc/net/route")) {
                        return shell.run(script, timeout);
                    }
                    this.hostReads.incrementAndGet();
                    return this.hostSilent.get() ? new HostShell.Result(1, "Device \"" + PARENT
                        + "\" does not exist.") : new HostShell.Result(0, KERNEL);
                };
            });
            this.undo.add(() -> HostShell.SHELLS.restoreInstalled(shellsBefore));
            try (DatagramSocket probe = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
                this.port = probe.getLocalPort();
            } catch (IOException none) {
                throw new UncheckedIOException(none);
            }
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Dns.PORT, this.port);
        } catch (RuntimeException failed) {
            try {
                this.close();
            } catch (RuntimeException alsoFailed) {
                failed.addSuppressed(alsoFailed);
            }
            throw failed;
        }
    }

    /** @return a new world: the fake kernel installed, the name service's port a free one */
    public static @NonNull LocalNetworkWorld open() {
        return new LocalNetworkWorld();
    }

    /** @return the free port the name service answers on while the world stands */
    public int port() {
        return this.port;
    }

    /** @return how many times a server's kernel was read */
    public int hostReads() {
        return this.hostReads.get();
    }

    /** Makes the fake kernel answer as a server whose {@link #PARENT} is gone, or answer again. */
    public void silent(boolean silent) {
        this.hostSilent.set(silent);
    }

    /**
     * @param incusUrl the daemon it is enrolled on, null for the fixture's own
     * @return a new admitted Incus server running on this machine, without a {@code lan_parent} yet
     */
    public int server(@NonNull String name, @Nullable String incusUrl) {
        int serverId = HostFixtures.admittedIncusHost(name);
        this.undo.add(() -> HostFixtures.remove(serverId));
        Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
        server.set(HostModel.MODE, HostModel.MODE_LOCAL);
        if (incusUrl != null) {
            server.set(HostModel.INCUS_URL, incusUrl);
        }
        Models.get(HostModel.class).save(server);
        return serverId;
    }

    /**
     * A server's local network as an operator finds it before switching names on: read from the fake kernel and
     * given name servers to ask, names off.
     *
     * @return the network's id
     */
    public int network(@NonNull String serverName, @NonNull String resolvers) {
        int serverId = server(serverName, null);
        Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(serverId));
        server.set(HostModel.LAN_PARENT, PARENT);
        Models.get(HostModel.class).save(server);
        Row network = Objects.requireNonNull(Models.get(LocalNetworkModel.class).findOfServer(serverId));
        LocalNetworks.read(network, server);
        Row read = Objects.requireNonNull(Models.get(LocalNetworkModel.class)
            .findById(network.get(LocalNetworkModel.ID)));
        read.set(LocalNetworkModel.RESOLVERS, resolvers);
        Models.get(LocalNetworkModel.class).save(read);
        return read.get(LocalNetworkModel.ID);
    }

    /** Undoes everything the world set, newest first; the first failure is thrown once every undo ran. */
    @Override
    public void close() {
        this.undo.runReversed();
    }
}
