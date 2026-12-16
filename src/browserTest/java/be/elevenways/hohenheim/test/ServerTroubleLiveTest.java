package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.model.StorageAreaModel;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.host.LiveTestServer;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.OutgoingMessage;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.test.support.FakeTransport;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The rules of trouble against a REAL kernel: a Debian Incus container on the shared test machine, limited to 256 MB,
 * read by the minute script through {@code incus exec}; a storage area filled past 85% with a file and emptied, and its
 * memory held down by a file in memory and let go, each raising one mail and clearing with one.
 *
 * AIDEV-NOTE: Debian, not Alpine: the script's df is GNU's ({@code --output}), which busybox lacks, as every server has
 * it. The minutes are compressed: one real reading is observed at each stamped minute of the window, two days ahead
 * (as ServerTroubleJourneyTest), so memory's 15 minutes take seconds. The container is named n3-, made and deleted by
 * the test; the machine is shared, so nothing else on it is touched.
 */
@Tag("slow")
class ServerTroubleLiveTest extends HohenheimHttpTestBase {

    private static final String ADDRESS = "ops@server-trouble-live.example.test";

    @Test
    void aRealFilesystemAndARealMemoryShortageEachAlertOnceEachWay() throws Exception {
        // The machine the container runs on: -Dhohenheim.live.trouble.host=user@host, else the enrolled test server.
        LiveTestServer.Reached live = LiveTestServer.overSsh("hohenheim.live.trouble.host");
        HostShell machine = live.shell();
        String host = live.target();
        HostShell.Result reachable = machine.run("incus list -f csv -c n >/dev/null && echo ok");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, reachable.ok(), "no Incus over ssh at " + host + ": "
            + reachable.text());
        String tag = McpCalls.letters().toLowerCase();
        String container = "n3-trouble-" + tag;
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        FakeTransport.install();
        FakeTransport.reset();
        Notifications.install(new NotificationDispatcher(Map.of(DeliveryChannel.MAIL,
            List.of(TransportTypes.create("fake://ok", DsnOrigin.OPERATOR))), 1, true));
        cleanUp.push(() -> {
            Notifications.install(null);
            FakeTransport.reset();
        });
        try {
            cleanUp.push(() -> machine.run("incus delete -f " + container));
            // Debian's systemd answers incus exec only once it booted ("running", or "degraded" in a container).
            HostShell.Result launched = machine.run("incus launch images:debian/13 " + container
                + " -c limits.memory=256MiB && for try in $(seq 60); do state=$(incus exec " + container
                + " -- systemctl is-system-running --wait 2>/dev/null); case \"$state\" in running|degraded) break;;"
                + " esac; sleep 1; done && incus exec " + container + " -- sh -c "
                + HostShell.quote("mkdir -p /srv/n3area /srv/n3hold && mount -t tmpfs -o size=64m tmpfs /srv/n3area"
                    + " && mount -t tmpfs -o size=256m tmpfs /srv/n3hold && echo mounted"), 120);
            assertThat(launched.text()).as("the container runs with its two filesystems in memory").contains("mounted");
            HostShell inside = (script, timeoutSeconds) -> machine.run("incus exec " + container + " -- sh -c "
                + HostShell.quote(script), timeoutSeconds);

            TrafficFixtures.countUnder(cleanUp, "trouble-live-" + tag);
            Row channel = Models.get(NotificationChannelModel.class).createEmptyRow();
            channel.set(NotificationChannelModel.NAME, container);
            channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_MAIL);
            channel.set(NotificationChannelModel.ADDRESS, ADDRESS);
            channel.set(NotificationChannelModel.LOCALE, "en");
            Models.get(NotificationChannelModel.class).save(channel);
            cleanUp.push(() -> HardDeletes.row(Models.get(NotificationChannelModel.class), channel));
            int server = HostFixtures.admittedIncusHost(container);
            cleanUp.push(() -> HostFixtures.remove(server));
            cleanUp.push(() -> UsageCounting.retain(Set.of(), Set.of()));
            // Its row has no ssh target, so this test server's own sampler never reads it: the readings are ours.
            Row row = Models.get(HostModel.class).findById(server);
            row.set(HostModel.MODE, HostModel.MODE_SSH);
            Models.get(HostModel.class).save(row);
            int area = HostFixtures.plantArea(server, "Scratch", "/srv/n3area", HostFixtures.xfs());
            cleanUp.push(() -> HardDeletes.byId(Models.get(StorageAreaModel.class), area));
            Instant base = Now.instant().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofDays(2));

            // 1. A calm reading of the real kernel mails nothing, and reads its area and its 256 MB.
            HostReadings.Usage calm = observe(server, read(server, inside), base, 0);
            System.out.println("TROUBLE LIVE: calm " + calm.availableBytes() + " of " + calm.totalBytes()
                + " bytes available, filesystems " + calm.filesystems());
            assertThat(calm.totalBytes()).as("step 1: lxcfs gives the container its own 256 MB")
                .isEqualTo(256L * 1024 * 1024);
            assertThat(calm.filesystems()).as("step 1: its area is read")
                .extracting(HostReadings.Filesystem::mount).contains("/", "/srv/n3area");
            assertThat(mails()).as("step 1: nothing mailed").isEmpty();

            // 2. A file fills the area to 91%: one mail; emptied, one more.
            String filled = inside.run("dd if=/dev/zero of=/srv/n3area/n3-fill bs=1M count=58 2>&1 | tail -1").text();
            System.out.println("TROUBLE LIVE: " + filled);
            observe(server, read(server, inside), base, 1);
            assertThat(mails()).as("step 2: one mail, the area filling").singleElement().asString()
                .startsWith(ADDRESS + " | Scratch of " + container + " is 91% full | 6 MB of 64 MB is left.");
            observe(server, read(server, inside), base, 2);
            assertThat(mails()).as("step 2: staying is quiet").isEmpty();
            inside.run("rm -f /srv/n3area/n3-fill");
            observe(server, read(server, inside), base, 3);
            assertThat(subjects()).as("step 2: one mail, room again")
                .containsExactly("Scratch of " + container + " has room again: 0% full");

            // 3. All but 16 MB of what is available held in memory leaves under 10% of 256 MB: nothing until 15 minutes
            //    have no gap, then one mail; let go, one more.
            String held = inside.run("hold=$(( $(awk '/MemAvailable/ {print int($2 / 1024)}' /proc/meminfo) - 16 ))"
                + " && dd if=/dev/zero of=/srv/n3hold/n3-hold bs=1M count=$hold 2>&1 | tail -1").text();
            System.out.println("TROUBLE LIVE: " + held);
            HostReadings.Reading heldDown = read(server, inside);
            for (int k = 4; k <= 17; k++) {
                observe(server, heldDown, base, k);
            }
            assertThat(mails()).as("step 3: short for 14 of its 15 minutes").isEmpty();
            HostReadings.Usage shortest = observe(server, heldDown, base, 18);
            System.out.println("TROUBLE LIVE: held down " + shortest.availableBytes() + " of "
                + shortest.totalBytes() + " bytes available");
            assertThat(mails()).as("step 3: one mail, memory short").singleElement().asString()
                .startsWith(ADDRESS + " | " + container + " is short of memory | Less than 10% has been free for 15m: ")
                .endsWith(" of 256 MB now.");
            inside.run("rm -f /srv/n3hold/n3-hold");
            observe(server, read(server, inside), base, 19);
            assertThat(subjects()).as("step 3: one mail, room again")
                .containsExactly(container + " has memory to spare again");
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
            System.out.println("TROUBLE LIVE: left on " + host + ": "
                + machine.run("incus list -f csv -c n | grep -c '^" + container + "$' || true").text().trim()
                + " container named " + container);
        }
    }

    private static HostReadings.Reading read(int server, HostShell inside) {
        return Objects.requireNonNull(HostReadings.read(Models.get(HostModel.class).findById(server), inside),
            "the minute script read the container");
    }

    /** Observes the reading at minute {@code k} after {@code base} and judges it, as the minute sampler does. */
    private static HostReadings.Usage observe(int server, HostReadings.Reading reading, Instant base, int k) {
        return Objects.requireNonNull(UsageTrouble.settle(server, reading, base.plus(Duration.ofMinutes(k))
            .plusSeconds(10)), "the server is there");
    }

    private static List<String> mails() {
        List<String> mails = new ArrayList<>();
        for (OutgoingMessage sent : FakeTransport.sent()) {
            MailEnvelope mail = sent.messageAs(MailEnvelope.class);
            String text = mail.getTextBody() == null ? "" : mail.getTextBody().strip();
            mails.add(sent.route() + " | " + mail.getSubject() + (text.isEmpty() ? "" : " | " + text));
        }
        FakeTransport.reset();
        return mails;
    }

    private static List<String> subjects() {
        List<String> subjects = new ArrayList<>();
        for (OutgoingMessage sent : FakeTransport.sent()) {
            subjects.add(sent.messageAs(MailEnvelope.class).getSubject());
        }
        FakeTransport.reset();
        return subjects;
    }
}
