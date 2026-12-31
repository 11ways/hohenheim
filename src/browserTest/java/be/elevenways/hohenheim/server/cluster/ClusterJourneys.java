package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.server.cms.LinkedServerParts;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.zenit.auth.AuthKeys;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.test.TestSessions;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.session.Session;
import be.elevenways.zenit.common.session.SessionToken;
import be.elevenways.zenit.server.http.SessionCookies;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.peer.PeerWire;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedRowsPage;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.OutboundTlsStub;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The steps every journey between this JVM's master and a forked Hohenheim ({@link ForkedHohenheim}) takes: waiting
 * for their syncs, reading the child's answers, asking the master's pages, planting a server that never answers.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ClusterJourneys {

    private ClusterJourneys() {
    }

    /**
     * Waits until the child told its master of every change, and a sync of it that STARTED after each telling ended:
     * a sync already under way when the child told may have read before the change.
     */
    static void settle(@NonNull ForkedHohenheim child) throws Exception {
        assertThat(child.ask("settle")).as("the child told its master").isEqualTo("settled true");
        assertThat(ClusterRecords.awaitAsked(Duration.ofSeconds(60))).as("a sync started after it ended").isTrue();
        awaitSyncs();
    }

    /** Waits, the framework's way, until every sync this master asked ended. */
    static void awaitSyncs() {
        assertThat(ClusterRecords.awaitIdle(Duration.ofSeconds(60))).as("the master's syncs ended").isTrue();
    }

    /** @return what a child's answer says after its word */
    static @NonNull String after(@NonNull String word, @NonNull String answer) {
        assertThat(answer).as("the child answered %s", word.trim()).startsWith(word);
        return answer.substring(word.length());
    }

    /** @return the master's answer on {@code port} to a page its administrator's browser asks, no redirect followed */
    static @NonNull HttpResponse<String> asAdministrator(int port, @NonNull String path) {
        return as(TenantConduits.operatorUser().get(UserModel.ID), port, path);
    }

    /** @return the master's answer on {@code port} to a page the browser of {@code account} asks, no redirect followed */
    static @NonNull HttpResponse<String> as(@NonNull UUID account, int port, @NonNull String path) {
        return sent(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)), sessionOf(account),
            HttpClient.Redirect.NEVER);
    }

    /**
     * Posts a button of the master on {@code port} to the address its page drew it with, confirmed, as its
     * administrator's browser does.
     *
     * @return the page the browser stands on afterwards, what the button answered told on it
     */
    static @NonNull HttpResponse<String> pressed(int port, @NonNull String address) {
        return pressed(TenantConduits.operatorUser().get(UserModel.ID), port, address);
    }

    /** {@link #pressed(int, String)} by the browser of {@code account}. */
    static @NonNull HttpResponse<String> pressed(@NonNull UUID account, int port, @NonNull String address) {
        return posted(account, port, address, CmsConfirmation.FIELD + "=" + CmsConfirmation.PLAIN_PROOF);
    }

    /** @return the page the browser of {@code account} stands on after posting this form body to {@code address} */
    static @NonNull HttpResponse<String> posted(@NonNull UUID account, int port, @NonNull String address,
                                                @NonNull String body) {
        Session session = sessionOf(account);
        return sent(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + address))
            .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "text/html")
            .header("X-Csrf-Token", session.get(AuthKeys.CSRF_TOKEN))
            .POST(HttpRequest.BodyPublishers.ofString(body)), session, HttpClient.Redirect.NORMAL);
    }

    static @NonNull Session sessionOf(@NonNull UUID account) {
        return Zenit.getSessionStore().get(SessionToken.of(TestSessions.signedIn(account)));
    }

    private static @NonNull HttpResponse<String> sent(HttpRequest.@NonNull Builder request, @NonNull Session session,
                                                      HttpClient.@NonNull Redirect redirects) {
        request.header("Cookie", SessionCookies.requestHeaderValue(session));
        try (HttpClient client = HttpClient.newBuilder().followRedirects(redirects).build()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    /**
     * Plants a confirmed server this master manages at {@code address}, as an add leaves it before its first check.
     *
     * @return its id
     */
    public static @NonNull UUID plant(@NonNull String name, @NonNull String address) {
        UUID id = Uuids.v7();
        Row row = Models.get(LinkedServerModel.class).createEmptyRow();
        row.set(LinkedServerModel.ID, id);
        row.set(LinkedServerModel.NAME, name);
        row.set(LinkedServerModel.ROLE, LinkRole.MANAGES.token());
        row.set(LinkedServerModel.BASE_URL, address);
        row.set(LinkedServerModel.LINK_KEY, SecureTokens.randomToken(32));
        row.set(LinkedServerModel.REMOTE_TOKEN, "silent-" + name);
        row.set(LinkedServerModel.CONFIRMED_AT, Now.instant());
        Models.get(LinkedServerModel.class).insert(row, Change.PLAIN);
        return id;
    }

    /** A server that tells of exactly these apps, as a sync of it takes them in at that number. */
    static @NonNull PeerWire telling(long generation, @NonNull SharedRow... apps) {
        return new PeerWire() {
            @Override
            public @NonNull Map<Identifier, Long> generations() {
                return Map.of(InstanceModel.MODEL_ID, generation);
            }

            @Override
            public @NonNull SharedRowsPage rows(@NonNull Identifier asked, @Nullable String after, int limit) {
                return new SharedRowsPage(generation, generation, List.of(apps), null);
            }
        };
    }

    /** @return an app a server tells of ({@link #telling}) */
    static @NonNull SharedRow toldApp(@NonNull String key, @NonNull String code) {
        return new SharedRow(key, code, "app " + code, "{}");
    }

    /** @return a loopback port nothing listens on: the address of a server that answers nothing */
    static int closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    /** Links the forked server to the master by a join code it offers, under {@code name} at https://{@code host}. */
    static void link(@NonNull String name, @NonNull String host, @NonNull ForkedHohenheim fork) throws Exception {
        String code = after("code ", fork.ask("offer"));
        OperationPipeline.invoke(OperationRequest.of(LinkedServerParts.ADD, CmsPlacementSurface.ADMIN_ACTION)
            .caller(TenantConduits.operator())
            .form(Map.of("name", name, "address", "https://" + host, "join_code", code, "who_sees", "everyone")));
    }

    /**
     * Boots a forked server the master reaches at https://{@code host}; it, its relay and its stub are pushed on
     * {@code opened}, to be closed newest first.
     */
    static @NonNull ForkedHohenheim fork(@NonNull Path directory, @NonNull String name, @NonNull String host,
                                         @NonNull String masterHost, int masterPort,
                                         @NonNull Deque<AutoCloseable> opened) throws Exception {
        Path home = Files.createDirectories(directory.resolve(name.toLowerCase(Locale.ROOT)));
        TlsRelay relay = TlsRelay.open();
        opened.push(relay);
        OutboundTlsStub stub = OutboundFixture.routeTls(host, relay.port());
        opened.push(stub);
        relay.start(stub.serverContext(), closedPort());
        ForkedHohenheim fork = ForkedHohenheim.start(home, home.resolve(name.toLowerCase(Locale.ROOT) + ".db"), name,
            masterHost, masterPort, true);
        opened.push(fork);
        relay.retarget(fork.port());
        return fork;
    }
}
