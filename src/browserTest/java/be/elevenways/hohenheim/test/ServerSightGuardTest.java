package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.notification.NotificationEvents;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who reads every linked server, or what this server keeps of one or sent about one, without asking who is looking.
 *
 * AIDEV-NOTE: a red here means a new such read. One that draws, counts or names a server for a person asks
 * {@code ServerSight} (or {@code ClusterLists.servers()}, or core's {@code HeldRows}) instead, and one that lists what
 * was sent reads zenit-delivery's sources or carries {@code DeliverySources.TOLD}, which ServerSight answers; only the
 * link's own machinery, or a read whose rows are then judged by one of those, is added below with its count and its
 * reason.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ServerSightGuardTest {

    private static final Path SERVER = Path.of("src/server/java/be/elevenways/hohenheim/server");

    private static final Pattern READ = Pattern.compile(
        "LinkedServers\\.(?:all|byId)\\(|PeerRecords\\.[a-z][A-Za-z]*\\("
        // The name of the server a record moved to, as kept: a reader is told it by ServerSight.told alone.
        + "|\\.MOVE_TO_NAME\\b|movedToName\\("
        // What was sent: alerts say a server's name in their words.
        + "|(?:Models\\.get|RecordSource\\.of)\\((?:DeliveryModel|DeliveryAttemptModel|NotificationInboxModel)\\.");

    /** An alert about linked servers and the event it is sent as. */
    private static final Pattern SENT_OF_SERVERS = Pattern.compile(
        "Alerts\\.trySendOf\\([^;]*?NotificationEvents\\.([A-Z_]+)");

    /** Per file, how many unjudged reads it holds. */
    private static final Map<String, Integer> KNOWN = Map.ofEntries(
        // The link's own machinery: joins, syncs, carried calls (judged by ClusterCalls.refusal), moves, hand-overs.
        Map.entry("cluster/AppMoveOrders.java", 17),
        Map.entry("cluster/AppMoves.java", 3),
        Map.entry("cluster/ClusterCalls.java", 5),
        Map.entry("cluster/ClusterRecords.java", 9),
        Map.entry("cluster/ConnectionHandOvers.java", 7),
        Map.entry("cluster/LinkedChallenges.java", 2),
        // What a server answers another in the minute's status; a kept one is left out of it (SiblingServers.toldTo),
        // and its bare address goes without a word of whose it is.
        Map.entry("cluster/HeldNetworks.java", 1),
        Map.entry("cluster/SiblingServers.java", 1),
        Map.entry("cluster/MoveSubject.java", 6),
        Map.entry("cluster/ServerPeople.java", 2),
        // The last: whose things a person's grants reach (reached), narrowed to the servers they give something on.
        Map.entry("cluster/ServerSight.java", 10),
        // The system finds where a thing that left a server stands, by its code: its grants follow, no reader is told.
        Map.entry("cluster/MovedGrants.java", 3),
        // A person's page: what is kept is read through core HeldRights for the reader before it is named.
        Map.entry("cms/PersonReachFacts.java", 1),
        Map.entry("outside/CheckRounds.java", 1),
        Map.entry("outside/CheckTargets.java", 1),
        Map.entry("security/LinkedServerHostnames.java", 2),
        Map.entry("vpn/VpnDeviceNames.java", 1),
        // Names whose address signed in, a kept server left out for every reader.
        Map.entry("security/SshSignIns.java", 1),
        // Whether a model may be given what was started on a kept server; it says nothing of it.
        Map.entry("security/SshChecks.java", 1),
        Map.entry("cluster/SshRecordLink.java", 2),
        // Whether the server that hands over is still linked; it says nothing of it.
        Map.entry("security/SshRecords.java", 1),
        // Takes a reader's own items back.
        Map.entry("notification/Alerts.java", 1),
        // Kept entries joined to the servers ServerSight shows, or of one server whose row was loaded through it.
        Map.entry("cms/AppStates.java", 3),
        // Whether the holder of an app this reader is already shown lets its master only look.
        Map.entry("cms/AppOverview.java", 1),
        Map.entry("cms/ClusterLists.java", 2),
        Map.entry("cms/GitConnectionHolds.java", 1),
        Map.entry("cms/LinkedServerPage.java", 1),
        Map.entry("cms/RememberedReads.java", 2),
        Map.entry("instance/InstanceKinds.java", 2),
        // The move's own stamp on an app, and the one reader that tells it through ServerSight.
        Map.entry("instance/InstanceOperationGuard.java", 2),
        Map.entry("instance/MoveWork.java", 1),
        Map.entry("speed/SpeedMachines.java", 3));

    @Test
    void everyReaderOfAllLinksIsKnown() throws IOException {
        Map<String, Integer> found = new TreeMap<>();
        for (Path source : sources()) {
            int reads = 0;
            for (String line : Files.readAllLines(source)) {
                String code = line.strip();
                if (code.startsWith("*") || code.startsWith("/*") || code.startsWith("//")) {
                    continue;
                }
                Matcher matcher = READ.matcher(line);
                while (matcher.find()) {
                    reads++;
                }
            }
            if (reads > 0) {
                found.put(SERVER.relativize(source).toString(), reads);
            }
        }
        assertThat(found).as("unjudged reads of linked servers and of what is kept of them, by file")
            .isEqualTo(new TreeMap<>(KNOWN));
    }

    /** What is left of an alert whose words are gone is still kept from who may not know of the server: its event says so. */
    @Test
    void everyEventSentOfAServerSaysItIsAboutOne() throws IOException {
        Set<String> sent = new TreeSet<>();
        for (Path source : sources()) {
            Matcher matcher = SENT_OF_SERVERS.matcher(Files.readString(source));
            while (matcher.find()) {
                sent.add(matcher.group(1));
            }
        }
        sent.add(NotificationEvents.LINKED_SERVER_PEOPLE.name());
        assertThat(Arrays.stream(NotificationEvents.values()).filter(NotificationEvents::aboutLinkedServers)
            .map(Enum::name)).containsExactlyInAnyOrderElementsOf(sent);
    }

    private static List<Path> sources() throws IOException {
        try (Stream<Path> files = Files.walk(SERVER)) {
            return files.filter(file -> file.toString().endsWith(".java")).toList();
        }
    }
}
