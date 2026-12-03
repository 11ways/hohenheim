package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.mcp.HohenheimMcpModule;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServers;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static be.elevenways.hohenheim.test.DestinationKernel.counted;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Where an app sends data, read through the real MCP endpoint, from a fake of the host's counter listing read by the
 * real reader into the real store: the internet by address, another app of the server by its container's address
 * (named only to who may view it), the server's proxy through its own address, the app's database link as an
 * internal line; a customer reads his own app's and is refused another's. AppDestinationsCardTest draws the same.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class AppDestinationsJourneyTest extends HohenheimHttpTestBase {

    @Test
    void anAssistantReadsWhereAnAppSendsDataAndACustomerOnlyHisOwn() throws Exception {
        String tag = McpCalls.letters();
        Deque<Runnable> cleanUp = new ArrayDeque<>();
        try {
            TrafficFixtures.countUnder(cleanUp, "destinations-" + tag);
            int app = FixtureRows.application(cleanUp, "sender-" + tag);
            int neighbour = FixtureRows.application(cleanUp, "neighbour-" + tag);
            int foreign = FixtureRows.application(cleanUp, "elsewhere-" + tag);
            counted(cleanUp, app, neighbour);

            // 1. An administrator reads the app's destinations by tool: the internet by address, the other app by
            //    name, the proxy, the database link as an internal line; the most sent first.
            URI endpoint = URI.create(baseUrl() + "/zn/mcp/" + HohenheimMcpModule.SERVER_NAME);
            McpHostServer server = Objects.requireNonNull(McpHostServers.routed(HohenheimMcpModule.SERVER_NAME));
            McpHttpSession admin = McpCalls.presetSession(server, endpoint,
                TenantConduits.operatorUser().get(UserModel.ID), "Test Admin");
            AccessContext operator = TenantConduits.operator();
            String appCode = McpCalls.code(InstanceModel.MODEL_ID, app, operator);
            String foreignCode = McpCalls.code(InstanceModel.MODEL_ID, foreign, operator);
            McpHttpSession.Answer read = admin.call("app_network_read", Map.of("code", appCode, "top",
                "destinations"));
            assertThat(read.error()).as("step 1: " + read.text()).isFalse();
            assertThat(read.text()).as("step 1: THE ASSERTION, each destination as the kernel counted it")
                .contains("2 1500 9000 ").contains("internet 93.184.216.34 443/tcp")
                .contains("app neighbour-" + tag + " " + DestinationKernel.NEIGHBOUR_ADDRESS + " 8080/tcp")
                .contains("proxy 203.0.113.10 443/tcp")
                .contains("database internal 172.31.9.3 5432/tcp");
            assertThat(read.text().indexOf("93.184.216.34")).as("step 1: the most sent first")
                .isLessThan(read.text().indexOf("203.0.113.10"));
            McpHttpSession.Answer plain = admin.call("app_network_read", Map.of("code", appCode));
            assertThat(plain.text()).as("step 1: no top, no destinations").doesNotContain("destinations,");

            // 2. A wrong table is refused by the argument it names.
            McpHttpSession.Answer pages = admin.call("app_network_read", Map.of("code", appCode, "top", "pages"));
            assertThat(pages.error()).as("step 2: " + pages.text()).isTrue();
            assertThat(pages.text()).as("step 2: the refusal names it").contains("top");

            // 3. A customer who manages the app reads its destinations, the other customer's app by its address
            //    alone, and is refused an app that is not his.
            UUID customer = ApiSupport.user("destinations-" + tag + "@hohenheim.local", "Destinations customer");
            cleanUp.push(() -> Models.get(UserModel.class).delete(customer));
            RecordGrants.grant(GrantSubjectType.USER, customer, InstanceModel.MODEL_ID, app,
                HohenheimCapabilities.MANAGE, true);
            McpHttpSession own = McpCalls.presetSession(server, endpoint, customer, "Destinations customer");
            McpHttpSession.Answer his = own.call("app_network_read", Map.of("code", appCode, "top", "destinations"));
            assertThat(his.error()).as("step 3: " + his.text()).isFalse();
            assertThat(his.text()).as("step 3: his app's destinations").contains("internet 93.184.216.34 443/tcp")
                .contains("app " + DestinationKernel.NEIGHBOUR_ADDRESS + " 8080/tcp")
                .doesNotContain("neighbour-" + tag);
            McpHttpSession.Answer theirs = own.call("app_network_read", Map.of("code", foreignCode, "top",
                "destinations"));
            assertThat(theirs.error()).as("step 3: " + theirs.text()).isTrue();
            assertThat(theirs.text()).as("step 3: nothing of it").doesNotContain("destinations,");
        } finally {
            while (!cleanUp.isEmpty()) cleanUp.pop().run();
        }
    }
}
