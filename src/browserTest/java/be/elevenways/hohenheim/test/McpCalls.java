package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.ai.server.mcp.host.McpHostServer;
import be.elevenways.zenit.ai.server.mcp.host.McpHttpSession;
import be.elevenways.zenit.ai.server.mcp.host.McpScopes;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.ApiKeyService;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.operation.OperationRunStatus;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CredentialPresets;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationRunOperations;
import be.elevenways.zenit.server.operation.RecordCodeOperations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the assistant journeys share: sessions of preset keys, record codes and reads, and runs followed to their end.
 *
 * AIDEV-NOTE: a helper another test class calls lives on a class like this one, never on a test class: protoblast's
 * ClasspathReload refuses to reload an edited test class that another class file names.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class McpCalls {

    /** The prefix of the names the assistant journeys give their keys and records. */
    public static final String PREFIX = "mcp-journey-";

    private McpCalls() {
    }

    /**
     * A session of a key the account mints from the "Hohenheim assistant" preset, as its API keys page does, holding
     * the scopes named beside it too ("Choose access myself" beside the preset).
     */
    public static McpHttpSession presetSession(McpHostServer server, URI endpoint, UUID accountId, String name,
                                               String... extraScopes) {
        AccessContext account = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(accountId, name)));
        CredentialPresets.Preset preset = server.credentialPreset(account);
        assertThat(preset).as(name + " is offered the preset").isNotNull();
        List<String> scopes = new ArrayList<>(ApiKeyService.presetScopes(account, preset));
        assertThat(scopes).as("the preset admits the server").contains(McpScopes.server("hohenheim"));
        scopes.addAll(List.of(extraScopes));
        String key = ApiKeyService.create(account, accountId, PREFIX + letters(), scopes, null).plaintext();
        return McpHttpSession.open(endpoint, bearer(key));
    }

    /**
     * A session of a key an administrator issues a service account from the "Hohenheim assistant" preset its account
     * is offered, as Gobelijn's "Host assistant" holds one.
     */
    public static McpHttpSession servicePresetSession(McpHostServer server, URI endpoint, UUID serviceId,
                                                      String name) {
        AccessContext account = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(serviceId, name)));
        CredentialPresets.Preset preset = server.credentialPreset(account);
        assertThat(preset).as(name + " is offered the preset").isNotNull();
        String key = ApiKeyService.issueToService(serviceId, PREFIX + letters(),
            ApiKeyService.presetScopes(account, preset), null).plaintext();
        return McpHttpSession.open(endpoint, bearer(key));
    }

    /** @return the header pair that presents an API key */
    public static String[] bearer(String key) {
        return new String[] {"Authorization", "Bearer " + key};
    }

    /** @return what the run's read tool tells of the run once it is no longer running */
    public static McpHttpSession.Answer followed(McpHttpSession session, String run, String step) {
        String read = Objects.requireNonNull(OperationRunOperations.READ.assistantName());
        String running = "status: " + OperationRunStatus.RUNNING.storageKey();
        McpHttpSession.Answer ended = Poll.value(step + ": " + run + " ends", Duration.ofSeconds(20),
            Duration.ofMillis(50), () -> {
                McpHttpSession.Answer answer = session.call(read, Map.of("code", run));
                return answer.text().contains(running) ? null : answer;
            });
        assertThat(ended.error()).as(step + ": " + ended.text()).isFalse();
        return ended;
    }

    /** Deploys the app by its tool and follows the run to a good end, then lets its drain settle. */
    public static void deployed(McpHttpSession admin, String appCode, String step) {
        McpHttpSession.Answer started = admin.call("deploy", Map.of("code", appCode));
        assertThat(started.error()).as(step + ": " + started.text()).isFalse();
        String run = codeIn(started.text(), "RUN");
        assertThat(followed(admin, run, step).text()).as(step + ": the deploy ends well")
            .contains("status: " + OperationRunStatus.SUCCEEDED.storageKey());
        assertThat(ReleaseEngine.awaitDrainsIdle(Duration.ofSeconds(20))).as(step + ": the drains settled").isTrue();
        assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(20))).as(step + ": the background settled")
            .isTrue();
    }

    /** @return the code the reader sees for the record */
    public static String code(Identifier model, int id, AccessContext reader) {
        String code = RecordCodes.codes(model, List.of(String.valueOf(id)), reader).get(String.valueOf(id));
        assertThat(code).as(model + " " + id + " has a code").isNotNull();
        return code;
    }

    /** @return what a read of the record by its code says beside its fields, line name to value, as a tool's read */
    public static Map<String, String> readLines(Identifier model, int id, AccessContext reader) {
        Map<String, String> lines = new LinkedHashMap<>();
        for (RecordReadLines.Line line : readLineList(model, id, reader)) {
            lines.put(line.name(), line.value());
        }
        return lines;
    }

    /** @return every value a read of the record by its code says under {@code name}, in the order it says them */
    public static List<String> readLinesNamed(Identifier model, int id, AccessContext reader, String name) {
        return readLineList(model, id, reader).stream().filter(line -> line.name().equals(name))
            .map(RecordReadLines.Line::value).toList();
    }

    private static List<RecordReadLines.Line> readLineList(Identifier model, int id, AccessContext reader) {
        RecordCodeOperations.Reading reading = OperationPipeline.invoke(OperationRequest.of(RecordCodeOperations.READ,
                CmsPlacementSurface.ADMIN_ACTION).caller(reader)
            .form(Map.of("ids", List.of(code(model, id, reader))))).value();
        return List.copyOf(reading.records().getFirst().lines());
    }

    /** @return the first code of the kind an answer names */
    public static String codeIn(String text, String prefix) {
        Matcher code = Pattern.compile("\\b" + prefix + "\\d+\\b").matcher(text);
        assertThat(code.find()).as("a " + prefix + " code in: " + text).isTrue();
        return code.group();
    }

    /** @return the key of the record a code names */
    public static int keyOf(Identifier model, String code) {
        return Integer.parseInt(Objects.requireNonNull(RecordCodes.keyOfCode(model, code), code));
    }

    /** The length of {@link #letters()}: a name it ends stays within the tightest name ceiling a tool applies. */
    private static final int LETTERS = 12;

    /**
     * Twelve random letters, so a name says no number an answer could be suspected of.
     *
     * AIDEV-NOTE: a fixed length, never a UUID's letters (0 to 32 of them): a database label of "mcp-db-cramped" and
     * nineteen of them passed TenantDatabases' 32-character ceiling and was refused by its name, not by its host.
     */
    public static String letters() {
        StringBuilder letters = new StringBuilder(LETTERS);
        for (int at = 0; at < LETTERS; at++) {
            letters.append((char) ('a' + ThreadLocalRandom.current().nextInt(26)));
        }
        return letters.toString();
    }
}
