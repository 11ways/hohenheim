package be.elevenways.hohenheim.server.mcp;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.cms.VpnOperations;
import be.elevenways.hohenheim.server.vpn.NetbirdSubject;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.ai.server.mcp.host.McpCodeTool;
import be.elevenways.zenit.ai.server.mcp.host.McpHostTool;
import be.elevenways.zenit.ai.server.mcp.host.McpResponse;
import be.elevenways.zenit.ai.server.mcp.host.McpToolContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Hohenheim's tools over the VPN (NetBird), replacing mcp-netbird: the one stored connection's save and test, and the
 * read, change and delete of what the VPN keeps, each subject chosen by {@code about}, each route the operation the
 * VPN subjects declare ({@link VpnOperations}).
 *
 * AIDEV-NOTE: declarations only: a gate, a check or a writer here is its operation's. The subjects come from the one
 * vocabulary ({@link NetbirdSubject#all()}), so a new subject is a new {@code about} value with no edit here.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class HohenheimVpnTools {

    private static final String ABOUT = "about";

    /** The {@code about} of vpn_read naming the stored connection itself. */
    private static final String CONNECTION = "connection";

    private HohenheimVpnTools() {
    }

    /** @return every tool of this class, in the order an assistant is offered them */
    static @NonNull List<McpHostTool> declared() {
        VpnOperations.init();
        McpHostTool connectionSet = McpCodeTool.single("vpn_connection_set", words("mcp_tool_connection_set"),
            HohenheimTools.writes(), VpnOperations.CONNECTION_SET, HohenheimMcpAnswers::said);
        McpHostTool connectionTest = McpCodeTool.single("vpn_connection_test", words("mcp_tool_connection_test"),
            HohenheimTools.writes(), VpnOperations.CONNECTION_TEST, HohenheimMcpAnswers::said);

        List<String> readable = new ArrayList<>();
        readable.add(CONNECTION);
        VpnOperations.reads().keySet().forEach(subject -> readable.add(subject.token()));
        McpCodeTool.Builder read = McpCodeTool.builder("vpn_read", words("mcp_tool_read"),
                McpHostTool.Annotations.ofReadOnly())
            .choice(ABOUT, words("mcp_about_read"), readable, null)
            .routeWithoutRecord(VpnOperations.CONNECTION_READ, HohenheimVpnTools::read, ABOUT, CONNECTION);
        VpnOperations.reads().forEach((subject, operation) ->
            read.routeWithoutRecord(operation, HohenheimVpnTools::read, ABOUT, subject.token()));

        McpCodeTool.Builder set = McpCodeTool.builder("vpn_set", words("mcp_tool_set"), HohenheimTools.writes())
            .choice(ABOUT, words("mcp_about_set"), tokens(VpnOperations.sets().keySet()), null);
        VpnOperations.sets().forEach((subject, operation) ->
            set.routeWithoutRecord(operation, HohenheimMcpAnswers::said, ABOUT, subject.token()));

        McpCodeTool.Builder delete = McpCodeTool.builder("vpn_delete", words("mcp_tool_delete"),
                HohenheimTools.destroys())
            .choice(ABOUT, words("mcp_about_delete"), tokens(VpnOperations.deletes().keySet()), null);
        VpnOperations.deletes().forEach((subject, operation) ->
            delete.routeWithoutRecord(operation, HohenheimMcpAnswers::said, ABOUT, subject.token()));

        return List.of(connectionSet, connectionTest, read.build(), set.build(), delete.build());
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.VPN.of("vpn_" + key);
    }

    private static @NonNull List<String> tokens(@NonNull Iterable<NetbirdSubject> subjects) {
        List<String> tokens = new ArrayList<>();
        for (NetbirdSubject subject : subjects) tokens.add(subject.token());
        return tokens;
    }

    /** @return the heading, Hohenheim's notes, then NetBird's facts one per line */
    private static @NonNull McpResponse read(@NonNull McpToolContext context,
                                             VpnOperations.@Nullable VpnRead found) {
        McpResponse response = McpResponse.create();
        if (found == null) return response.line("done");
        response.line(context.access().text(found.heading()));
        for (Microcopy note : found.notes()) response.line(context.access().text(note));
        for (String line : found.lines()) response.line(line);
        return response;
    }
}
