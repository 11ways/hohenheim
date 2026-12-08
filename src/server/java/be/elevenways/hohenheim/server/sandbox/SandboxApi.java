package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SandboxModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.runtime.CommandOutput;
import be.elevenways.hohenheim.server.runtime.ExecWriteBound;
import be.elevenways.hohenheim.server.util.Json;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.conduit.ConduitAttributes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.lease.Lease;
import be.elevenways.zenit.common.orm.lease.LeaseKeys;
import be.elevenways.zenit.common.orm.lease.Leases;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.routing.RequestBodyTooLargeException;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.http.EventStreamResult;
import be.elevenways.zenit.server.http.HttpConduit;
import be.elevenways.zenit.server.stream.StreamEvent;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * The sandbox routes of an app ({@code /api/v1/sandboxes}), called with the app's sandbox key: make, list, read, start,
 * stop, run a command in, put a file into, get a file out of and destroy its own sandboxes of every tier.
 *
 * AIDEV-NOTE: each route admits an app's sandbox key alone (SandboxKeys.appOf) and answers every refusal itself, as
 * {@code {status, code, message}} with the refusal's own status: a new wire, so no pre-existing shape is kept. A
 * sandbox of another app answers exactly as one that does not exist (404), so a key learns nothing of other apps.
 * The work runs under the sandboxes' system purpose once the key was admitted, never as the key itself.
 *
 * AIDEV-NOTE: nothing a request holds is taken before its bounds: an app has {@link #IN_FLIGHT_PER_APP} requests at
 * once, each holding a slot lease from before its body is read until its answer (a streamed command's to its end); a
 * file's body is read only under the sandbox's use lease, into memory the framework's body budget reserves, never a
 * spool; a streamed command's reader that does not take a write within the command lanes' write bound
 * ({@link ExecWriteBound}) is cut, and the command's processes end with it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SandboxApi {

    /** The largest JSON body a sandbox route reads: a command's words and its time. */
    private static final long MAX_JSON_BYTES = Sandboxes.MAX_COMMAND_CHARS * 4L + 4096;

    /** How many requests one app's key may have running at once. */
    public static final int IN_FLIGHT_PER_APP = 4;

    /** The header a file download carries when its computer was stopped and started for it. */
    public static final String STARTED_HEADER = "Hohenheim-Sandbox-Started";

    private static final LeaseKeys FLIGHT_LEASES = LeaseKeys.declare(HohenheimIds.id("sandbox_flight"),
        "hohenheim_sandbox_flight_");

    private SandboxApi() {
    }

    public static void init() {
        HohenheimEndpoints.API_V1_SANDBOX_LIST.setHandler(conduit -> admitted(conduit, app -> {
            int appId = app.get(InstanceModel.ID);
            List<Map<String, Object>> listed = new ArrayList<>();
            int charged = 0;
            for (Row sandbox : Sandboxes.of(appId)) {
                listed.add(described(Sandboxes.observed(sandbox)));
                charged += Sandboxes.chargedMb(sandbox);
            }
            SandboxBudget budget = SandboxBudget.of(app);
            SandboxLimits limits = SandboxLimits.fromSettings();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("sandboxes", listed);
            // One figure everywhere: a sandbox is charged its memory plus its working folder, as its server gives it.
            Map<String, Object> answered = new LinkedHashMap<>();
            answered.put("sandboxes", budget.count());
            answered.put("memory_mb", budget.memoryMb());
            answered.put("charged_mb", charged);
            answered.put("work_mb", limits.workMb());
            answered.put("images", budget.images());
            answered.put("tiers", SandboxTiers.allowedBy(budget));
            answered.put("networks", networksOf(budget));
            answered.put("computers", budget.computers());
            answered.put("computer_images", budget.computerImages());
            answered.put("running_memory_mb", budget.runningMemoryMb());
            answered.put("disk_gb", budget.diskGb());
            // An app's own folders: what an operator allows them together, the largest one, and what they hold of it.
            answered.put("folder_mb", budget.folderMb());
            answered.put("folder_largest_mb", budget.largestFolderMb());
            answered.put("folder_used_mb", SandboxFolders.usedMb(appId));
            body.put("budget", answered);
            return HandlerSupport.json(body);
        }));
        HohenheimEndpoints.API_V1_SANDBOX_CREATE.setHandler(conduit -> admitted(conduit, app -> {
            Map<?, ?> sent = jsonOf(conduit);
            SandboxTier tier = tierOf(sent.get("tier"));
            SandboxBudget budget = SandboxBudget.of(app);
            if (!tier.allowedBy(budget)) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_TIER_NOT_ALLOWED, "sandbox_tier_not_allowed",
                    Map.of("tier", tier.token()));
            }
            SandboxNetwork network = SandboxNetworks.resolve(tier, sent.get("network"), budget);
            Object folders = sent.get("folders");
            if (!tier.takesFolders() && folders != null && !(folders instanceof List<?> listed && listed.isEmpty())) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_task_takes_no_folders",
                    null);
            }
            Row made = tier.make(app, sent, network);
            conduit.setResponseStatus(201);
            return HandlerSupport.json(described(made));
        }));
        HohenheimEndpoints.API_V1_SANDBOX_READ.setHandler(conduit -> owned(conduit,
            sandbox -> HandlerSupport.json(described(Sandboxes.observed(sandbox)))));
        HohenheimEndpoints.API_V1_SANDBOX_DESTROY.setHandler(conduit -> owned(conduit, sandbox -> {
            boolean gone = Sandboxes.destroy(sandbox);
            return HandlerSupport.json(Map.of("id", sandbox.get(SandboxModel.ID),
                "status", gone ? "destroyed" : SandboxModel.STATE_REMOVING));
        }));
        HohenheimEndpoints.API_V1_SANDBOX_START.setHandler(conduit -> owned(conduit,
            sandbox -> HandlerSupport.json(described(SandboxTiers.require(sandbox).start(sandbox)))));
        HohenheimEndpoints.API_V1_SANDBOX_STOP.setHandler(conduit -> owned(conduit,
            sandbox -> HandlerSupport.json(described(SandboxTiers.require(sandbox).stop(sandbox)))));
        HohenheimEndpoints.API_V1_SANDBOX_EXEC.setHandler(SandboxApi::exec);
        HohenheimEndpoints.API_V1_SANDBOX_PUT.setHandler(conduit -> owned(conduit, sandbox -> put(conduit, sandbox)));
        HohenheimEndpoints.API_V1_SANDBOX_GET.setHandler(conduit -> owned(conduit, sandbox -> get(conduit, sandbox)));
        HohenheimEndpoints.API_V1_SANDBOX_FOLDERS.setHandler(conduit -> owned(conduit, sandbox -> {
            Map<?, ?> sent = jsonOf(conduit);
            if (!SandboxTiers.require(sandbox).takesFolders()) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_task_takes_no_folders",
                    null);
            }
            Computers.changeFolders(sandbox, sent.get("folders") == null ? List.of() : sent.get("folders"));
            Map<String, Object> body = described(Sandboxes.observed(sandbox));
            if (!SandboxModel.STATE_STOPPED.equals(body.get("state"))) {
                // A workload takes its folders when it is made: a running computer mounts the change once restarted.
                body.put("folders_effective", "next_start");
            }
            return HandlerSupport.json(body);
        }));
        HohenheimEndpoints.API_V1_SANDBOX_FOLDER_LIST.setHandler(conduit -> admitted(conduit,
            app -> HandlerSupport.json(Map.of("folders", SandboxFolders.listed(app.get(InstanceModel.ID))))));
        HohenheimEndpoints.API_V1_SANDBOX_FOLDER_CREATE.setHandler(conduit -> admitted(conduit, app -> {
            Map<String, Object> made = SandboxFolders.make(app, jsonOf(conduit));
            conduit.setResponseStatus(201);
            return HandlerSupport.json(made);
        }));
        HohenheimEndpoints.API_V1_SANDBOX_FOLDER_DESTROY.setHandler(conduit -> admitted(conduit, app -> {
            Row folder = SandboxFolders.ownedBy(app.get(InstanceModel.ID),
                conduit.getParameter(HohenheimEndpoints.SANDBOX_FOLDER_ID));
            if (folder == null) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_FOLDER_NOT_FOUND, "sandbox_folder_not_found",
                    null);
            }
            SandboxFolders.remove(folder);
            return HandlerSupport.json(Map.of("id", conduit.getParameter(HohenheimEndpoints.SANDBOX_FOLDER_ID),
                "status", "destroyed"));
        }));
    }

    /**
     * @return the tier a make names; absent, a task
     * @throws DomainRefusal SANDBOX_INPUT_REFUSED for a tier that is no text or that no build knows
     */
    private static @NonNull SandboxTier tierOf(@Nullable Object asked) {
        if (asked == null) {
            return SandboxTiers.TASK;
        }
        SandboxTier tier = asked instanceof String token ? SandboxTiers.get(token) : null;
        if (tier == null) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED, "sandbox_tier_unknown",
                Map.of("tier", String.valueOf(asked)));
        }
        return tier;
    }

    /** @return the tokens of the networks the budget lets any tier it allows put a sandbox on */
    private static @NonNull List<String> networksOf(@NonNull SandboxBudget budget) {
        List<String> networks = new ArrayList<>();
        for (String token : SandboxTiers.allowedBy(budget)) {
            SandboxTier tier = Objects.requireNonNull(SandboxTiers.get(token), "an allowed tier is registered");
            for (SandboxNetwork network : tier.networks()) {
                if (tier.grants(budget, network) && !networks.contains(network.token())) {
                    networks.add(network.token());
                }
            }
        }
        return networks;
    }

    /** @return whether a call lets a stopped sandbox be started for it: unless it says {@code false} */
    private static boolean mayStart(@Nullable Object start) {
        return !Boolean.FALSE.equals(start) && !"false".equals(start);
    }

    // -- the routes ------------------------------------------------------------

    /**
     * Runs one command: answered at its end as JSON, or with {@code "stream": true} as server-sent events while it
     * runs ({@code stdout} and {@code stderr} pieces, then {@code exit}). A stopped computer is started first unless the
     * call says {@code "start": false}, and the end says {@code started}.
     */
    private static @Nullable ActionResult<Object> exec(@NonNull Conduit conduit) {
        return owned(conduit, sandbox -> {
            Map<?, ?> sent = jsonOf(conduit);
            Sandboxes.Command command = Sandboxes.command(sent.get("command"), sent.get("timeout_seconds"),
                sent.get("user"), sent.get("cwd"));
            boolean mayStart = mayStart(sent.get("start"));
            long limit = SandboxLimits.fromSettings().outputBytes();
            if (!Boolean.TRUE.equals(sent.get("stream"))) {
                CommandOutput output = new CommandOutput(limit, null);
                Sandboxes.ExecOutcome outcome;
                boolean started;
                try (SandboxRun run = SandboxTiers.require(sandbox).begin(sandbox, command, mayStart)) {
                    started = run.started();
                    outcome = run.run(output);
                }
                finish(output);
                Map<String, Object> body = ended(outcome, output, started);
                body.put("stdout", output.stdout());
                body.put("stderr", output.stderr());
                return HandlerSupport.json(body);
            }
            // The use lease and the app's request slot are taken inside the stream, which runs once the handler
            // returned: a stream that never starts holds neither.
            return streamed(conduit, sandbox, command, mayStart, limit);
        });
    }

    /**
     * The command's output as server-sent events while it runs.
     *
     * AIDEV-NOTE: the events are written on the request's own thread (EventStreamResult.Source returns when the
     * stream is over), so the conduit still answers the caller's locale for a refusal's words. A reader that goes
     * away, or does not take a write within {@link ExecWriteBound}, fails the next piece, which ends the
     * command's processes (Sandboxes.Run.run).
     *
     * AIDEV-NOTE: the stream takes one of the app's request slots of its own while it runs: the handler's slot is let
     * go when the handler returns, so a result that is never written (the reader gone before it started) holds
     * none. A stream that finds every slot taken in between answers the in-flight refusal as its one event.
     */
    @SuppressWarnings("unchecked")
    private static @NonNull ActionResult<Object> streamed(@NonNull Conduit conduit, @NonNull Row sandbox,
                                                          Sandboxes.@NonNull Command command, boolean mayStart,
                                                          long limit) {
        int appId = sandbox.get(SandboxModel.INSTANCE_ID);
        return (ActionResult<Object>) (ActionResult<?>) EventStreamResult.of(stream ->
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> {
                Lease slot = slotOf(appId);
                if (slot == null) {
                    stream.send(StreamEvent.of("error", Json.stringify(inFlight(conduit))));
                    return;
                }
                try (slot) {
                    CommandOutput output = new CommandOutput(limit, (stderr, text) -> {
                        if (!stream.send(StreamEvent.of(stderr ? "stderr" : "stdout",
                                Json.stringify(Map.of("text", text))))) {
                            throw new IOException("the reader of the stream went away or stopped reading");
                        }
                    });
                    try (SandboxRun run = SandboxTiers.require(sandbox).begin(sandbox, command, mayStart)) {
                        Sandboxes.ExecOutcome outcome = run.run(output);
                        finish(output);
                        stream.send(StreamEvent.of("exit", Json.stringify(ended(outcome, output, run.started()))));
                    } catch (DomainRefusal refused) {
                        stream.send(StreamEvent.of("error", Json.stringify(Map.of("status", refused.reason().status(),
                            "code", refused.reason().code(), "message", refused.shown().asString(conduit)))));
                    }
                }
            })).writeBound(ExecWriteBound.get());
    }

    /**
     * Puts the request's body into the sandbox at {@code ?path=}, refused past the file limit: a declared length past
     * it before a byte is read, an undeclared one as the read passes it. A stopped computer is started first unless
     * {@code ?start=false}, and the answer says {@code started}.
     */
    private static @NonNull ActionResult<Object> put(@NonNull Conduit conduit, @NonNull Row sandbox) {
        if (!(conduit instanceof HttpConduit http)) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED,
                "sandbox_command_shape", Map.of("max", Sandboxes.MAX_COMMAND_WORDS));
        }
        String path = conduit.getQueryParam("path");
        SandboxTier tier = SandboxTiers.require(sandbox);
        tier.fileNameOf(path);
        long limit = SandboxLimits.fromSettings().fileBytes();
        SandboxTier.Moved moved = tier.put(sandbox, path, () -> {
            try {
                byte[] body = http.getBodyAsBytes(limit);
                return body == null ? new byte[0] : body;
            } catch (RequestBodyTooLargeException tooLarge) {
                throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_FILE_TOO_LARGE,
                    "sandbox_file_too_large", Map.of("bytes", limit));
            }
        }, mayStart(conduit.getQueryParam("start")));
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("id", sandbox.get(SandboxModel.ID));
        answer.put("path", path);
        answer.put("bytes", moved.bytes());
        answer.put("started", moved.started());
        return HandlerSupport.json(answer);
    }

    /**
     * Answers one file of the sandbox at {@code ?path=} as a download, spooled to disk, never the heap; a computer
     * started for it says so in the {@link #STARTED_HEADER} header.
     */
    private static @NonNull ActionResult<Object> get(@NonNull Conduit conduit, @NonNull Row sandbox) {
        String path = conduit.getQueryParam("path");
        SandboxTier tier = SandboxTiers.require(sandbox);
        String name = tier.fileNameOf(path);
        Path spool;
        try {
            spool = Files.createTempFile("hohenheim-sandbox-get", ".part");
        } catch (IOException noSpool) {
            throw serverFailed(noSpool);
        }
        try {
            SandboxTier.Moved moved = tier.get(sandbox, path, spool, mayStart(conduit.getQueryParam("start")));
            InputStream body = new FilterInputStream(Files.newInputStream(spool)) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        FileTrees.deleteQuietly(spool);
                    }
                }
            };
            if (moved.started()) {
                conduit.setResponseHeader(STARTED_HEADER, "true");
            }
            return HandlerSupport.downloadStream("application/octet-stream", name, body, moved.bytes());
        } catch (IOException unreadable) {
            FileTrees.deleteQuietly(spool);
            throw serverFailed(unreadable);
        } catch (RuntimeException refused) {
            FileTrees.deleteQuietly(spool);
            throw refused;
        }
    }

    /** @return the keyed refusal of a failure of this server's own; its words go to the server log alone */
    private static @NonNull DomainRefusal serverFailed(@NonNull IOException failed) {
        Blast.log("SANDBOX: a file could not be spooled:", failed.getMessage());
        return Sandboxes.refused(HohenheimRefusalReason.SANDBOX_UNAVAILABLE, "sandbox_server_failed", null);
    }

    // -- admission and answers -------------------------------------------------

    /** Runs {@code work} for the app whose sandbox key called, in one of its request slots; anybody else is refused. */
    private static @Nullable ActionResult<Object> admitted(@NonNull Conduit conduit,
                                                           @NonNull Function<Row, ActionResult<Object>> work) {
        Row app = SandboxKeys.appOf(conduit.getAttribute(ConduitAttributes.PRINCIPAL));
        if (app == null) {
            HohenheimRefusalReason refused = HohenheimRefusalReason.SANDBOX_KEY_REFUSED;
            return answer(conduit, refused.status(), refused.code(), refused.message().asString(conduit));
        }
        Lease slot = slotOf(app.get(InstanceModel.ID));
        if (slot == null) {
            Map<String, Object> refused = inFlight(conduit);
            return answer(conduit, HohenheimRefusalReason.SANDBOX_IN_FLIGHT.status(),
                HohenheimRefusalReason.SANDBOX_IN_FLIGHT.code(), String.valueOf(refused.get("message")));
        }
        try (slot) {
            return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SANDBOXES, () -> work.apply(app));
        } catch (DomainRefusal refused) {
            return answer(conduit, refused.reason().status(), refused.reason().code(),
                refused.shown().asString(conduit));
        }
    }

    /** @return the in-flight refusal as the app reads it */
    private static @NonNull Map<String, Object> inFlight(@NonNull Conduit conduit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", HohenheimRefusalReason.SANDBOX_IN_FLIGHT.status());
        body.put("code", HohenheimRefusalReason.SANDBOX_IN_FLIGHT.code());
        body.put("message", HohenheimMicrocopy.VIOLATIONS.of("sandbox_in_flight").withArg("max", IN_FLIGHT_PER_APP)
            .asString(conduit));
        return body;
    }

    /** @return a free request slot of the app, null when all {@link #IN_FLIGHT_PER_APP} are taken */
    private static @Nullable Lease slotOf(int appId) {
        Leases leases = Leases.of(Models.get(SandboxModel.class).getResolvedDatasource());
        for (int slot = 0; slot < IN_FLIGHT_PER_APP; slot++) {
            Lease taken = leases.tryAcquire(slotKey(appId, slot));
            if (taken != null) {
                return taken;
            }
        }
        return null;
    }

    /** @return the lease key of one of an app's request slots, 0 up to {@link #IN_FLIGHT_PER_APP} */
    public static @NonNull String slotKey(int appId, int slot) {
        return FLIGHT_LEASES.key(appId + "_" + slot);
    }

    /** {@link #admitted} for the route's own sandbox: one of another app's is not found, as one that is not there. */
    private static @Nullable ActionResult<Object> owned(@NonNull Conduit conduit,
                                                        @NonNull Function<Row, ActionResult<Object>> work) {
        return admitted(conduit, app -> {
            Integer sandboxId = conduit.getParameter(HohenheimEndpoints.SANDBOX_ID);
            Row sandbox = sandboxId == null ? null : Sandboxes.ownedBy(app.get(InstanceModel.ID), sandboxId);
            if (sandbox == null) {
                return answer(conduit, 404, "sandbox_not_found",
                    HohenheimMicrocopy.VIOLATIONS.of("sandbox_not_found").asString(conduit));
            }
            return work.apply(sandbox);
        });
    }

    private static @NonNull ActionResult<Object> answer(@NonNull Conduit conduit, int status, @NonNull String code,
                                                        @NonNull String message) {
        conduit.setResponseStatus(status);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", status);
        body.put("code", code);
        body.put("message", message);
        return HandlerSupport.json(body);
    }

    /** @return a sandbox as the app reads it: a task's members as before, then its tier's */
    private static @NonNull Map<String, Object> described(@NonNull Row sandbox) {
        SandboxTier tier = SandboxTiers.require(sandbox);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", sandbox.get(SandboxModel.ID));
        body.put("image", sandbox.get(SandboxModel.IMAGE));
        body.put("state", sandbox.get(SandboxModel.STATE));
        body.put("memory_mb", sandbox.get(SandboxModel.MEMORY_MB));
        body.put("charged_mb", tier.chargedMb(sandbox));
        body.put("cpu_percent", sandbox.get(SandboxModel.CPU_PERCENT));
        body.put("pids", sandbox.get(SandboxModel.PIDS));
        body.put("work_mb", sandbox.get(SandboxModel.WORK_MB));
        body.put("work_path", tier.workPath());
        Instant used = sandbox.get(SandboxModel.LAST_USED_AT);
        body.put("last_used_at", used == null ? null : used.toString());
        body.put("tier", tier.token());
        SandboxNetwork network = SandboxNetworks.of(sandbox.get(SandboxModel.NETWORK));
        body.put("network", network == null ? sandbox.get(SandboxModel.NETWORK) : network.token());
        tier.describe(sandbox, body);
        return body;
    }

    /** @return the end of a command as the app reads it, and whether its sandbox was started for it */
    private static @NonNull Map<String, Object> ended(Sandboxes.@NonNull ExecOutcome outcome,
                                                      @NonNull CommandOutput output, boolean started) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("exit_code", outcome.exitCode());
        body.put("timed_out", outcome.timedOut());
        body.put("memory_killed", outcome.memoryKilled());
        body.put("destroyed", outcome.destroyed());
        body.put("truncated", output.truncated());
        body.put("stdout_bytes", output.stdoutBytes());
        body.put("stderr_bytes", output.stderrBytes());
        body.put("started", started);
        return body;
    }

    private static void finish(@NonNull CommandOutput output) {
        try {
            output.finish();
        } catch (IOException gone) {
            // Only a streamed answer's reader can fail here; the command already ended.
        }
    }

    /**
     * @return the request's JSON object; refused for anything else
     *
     * AIDEV-NOTE: the body is bounded at {@link #MAX_JSON_BYTES} before it is read, and its nesting by the JSON
     * tree's own bound (Dry.MAX_DEPTH), which refuses a deeper body as invalid JSON, never as a stack overflow.
     */
    private static @NonNull Map<?, ?> jsonOf(@NonNull Conduit conduit) {
        Object parsed;
        try {
            String text = conduit.getBodyAsString(MAX_JSON_BYTES);
            // A JSON tree alone: no typed value of the wire format is revived from what an app sends.
            parsed = text == null || text.isBlank() ? Map.of() : Zenit.DRY.parseJsonTree(text);
        } catch (RuntimeException unreadable) {
            parsed = null;
        }
        if (!(parsed instanceof Map<?, ?> map)) {
            throw Sandboxes.refused(HohenheimRefusalReason.SANDBOX_INPUT_REFUSED,
                "sandbox_body_shape", null);
        }
        return map;
    }
}
