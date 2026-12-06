package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.hohenheim.server.traffic.UsageCounting;
import be.elevenways.hohenheim.server.traffic.UsageLevel;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.live.LiveLane;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The minute reading against a REAL server's kernel, to an assistant's answer: the script runs there in time and
 * parses whole, two cores kept busy between two readings show as cores busy, and usage_read answers it through the
 * real MCP endpoint. What ServerUsageJourneyTest's recorded output cannot prove. It leaves nothing behind: the load
 * is two shell loops its own timeout ends before the call returns.
 *
 * AIDEV-NOTE: the machine is shared, so its own load adds to the two busy cores; the bound asserted is what two cores
 * alone give over the burn's share of the interval, never an exact figure. Prints the read's time and size for the
 * landing's report.
 */
@Tag("slow")
class ServerUsageLiveTest extends HohenheimHttpTestBase {

    /** The server read; override with {@code -Dhohenheim.live.usage.host=user@host}. */
    private static final String HOST = System.getProperty("hohenheim.live.usage.host", "root@10.47.1.99");

    private static final Pattern PROCESSOR = Pattern.compile("processor: average ([0-9.]+) cores");

    @Test
    void aRealServersReadingShowsItsBusyCoresAndAToolSaysSo() throws Exception {
        HostShell shell = HostFixtures.plainSsh(HOST);
        HostShell.Result reachable = shell.run("echo ok");
        LiveLane.require(LiveLane.Need.REMOTE_HOST, reachable.ok(), "no ssh to " + HOST + ": " + reachable.text());
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try {
            TrafficFixtures.countUnder(cleanUp, "usage-live-" + tag);
            int server = HostFixtures.admittedIncusHost("n1-usage-" + tag);
            cleanUp.push(() -> HostFixtures.remove(server));
            // Its row has no ssh target, so this test server's own sampler never reads it: the readings are ours.
            Row row = Models.get(HostModel.class).findById(server);
            row.set(HostModel.MODE, HostModel.MODE_SSH);
            Models.get(HostModel.class).save(row);

            // 1. The script runs there to its end in time, and its output parses whole.
            String script = HostReadings.script(HostReadings.pathsThatMatter(row));
            Instant began = Now.instant();
            HostShell.Result raw = shell.run(script);
            long took = Duration.between(began, Now.instant()).toMillis();
            assertThat(raw.ok()).as("step 1: the script ran on " + HOST + ": " + raw.text()).isTrue();
            HostReadings.Reading first = HostReadings.parse(raw.text());
            System.out.println("USAGE LIVE: one read over ssh took " + took + " ms, its output "
                + raw.text().length() + " characters");
            assertThat(first).as("step 1: parsed").isNotNull();
            assertThat(first.cores()).as("step 1: its cores").isPositive();
            assertThat(first.processor()).as("step 1: its counters").isNotNull();
            assertThat(first.load()).as("step 1: its load").isNotNull();
            assertThat(first.memory().totalBytes()).as("step 1: its memory").isPositive();
            assertThat(first.filesystems()).as("step 1: the root filesystem").extracting(HostReadings.Filesystem::mount)
                .contains("/");
            assertThat(first.uptimeSeconds()).as("step 1: its uptime").isPositive();
            System.out.println("USAGE LIVE: cores " + first.cores() + ", cards " + first.cards() + ", sensors "
                + first.sensors() + ", waiting disk " + first.waitingDisk() + ", waiting memory "
                + first.waitingMemory() + ", ZFS cache " + first.zfsCacheBytes());
            UsageCounting.observe(server, first, Now.instant());

            // 2. Two cores kept busy for 6 seconds between two readings show as cores busy.
            HostShell.Result burn = shell.run("timeout 6 sh -c 'while :; do :; done' & "
                + "timeout 6 sh -c 'while :; do :; done' & wait; echo burnt");
            assertThat(burn.text()).as("step 2: the load ran and ended").contains("burnt");
            HostReadings.Reading second = Objects.requireNonNull(HostReadings.read(row, shell), "step 2: read");
            HostReadings.Usage usage = UsageCounting.observe(server, second, Now.instant());
            System.out.println("USAGE LIVE: cores busy over the burn " + usage.processorCores() + " of "
                + usage.cores());
            assertThat(usage.processorCores()).as("step 2: two cores busy for most of the interval")
                .isNotNull().isGreaterThan(1.2);
            row = Models.get(HostModel.class).findById(server);
            HostReadings.record(row, usage);
            Models.get(HostModel.class).save(row);

            // 3. An assistant asks what used the processor; the tool answers from the kept levels.
            URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
            McpHostServer mcp = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(mcp, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            String code = McpCalls.code(HostModel.MODEL_ID, server, TenantConduits.operator());
            McpHttpSession.Answer answer = admin.call("usage_read", Map.of("code", code, "period", "hour",
                "top", "apps"));
            System.out.println("USAGE LIVE: usage_read answered\n" + answer.text());
            assertThat(answer.error()).as("step 3: " + answer.text()).isFalse();
            Matcher processor = PROCESSOR.matcher(answer.text());
            assertThat(processor.find()).as("step 3: the processor line " + answer.text()).isTrue();
            assertThat(processor.group(1)).as("step 3: the burn's cores busy, as kept, at 2 decimals")
                .isEqualTo(UsageLevel.Unit.CORES.shown(Objects.requireNonNull(usage.processorCores())).toString());
            assertThat(answer.text()).as("step 3: its cores and the busiest step")
                .contains("cores: " + second.cores() + ";").contains("processor highest moment: the step of ")
                .contains("filesystem /: used average ");
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
        }
    }
}
