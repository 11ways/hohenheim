package be.elevenways.hohenheim.server.api;

import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.server.devtunnel.DevNamespaceOperations;
import be.elevenways.hohenheim.server.devtunnel.DevNamespaces;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationResult;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The caller's own dev namespace over the PaaS API: the same operations the dev tunnel and the assistant run
 * (DevNamespaceOperations), through the pipeline, so their gate (the dev-tunnel permission under the key's scopes)
 * and their refusals are theirs; the answers are the namespace's projection.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DevNamespaceApi {

    private DevNamespaceApi() {
    }

    public static void init() {
        HohenheimEndpoints.API_V1_DEV_NAMESPACE.setHandler(conduit -> run(conduit, DevNamespaceOperations.ENSURE,
            Map.of(), (ctx, said) -> namespace(ctx, said)));
        HohenheimEndpoints.API_V1_DEV_NAMES.setHandler(conduit -> run(conduit, DevNamespaceOperations.NAMES,
            Map.of(), (ctx, names) -> names(names)));
        HohenheimEndpoints.API_V1_DEV_NAME_RELEASE.setHandler(conduit -> run(conduit, DevNamespaceOperations.RELEASE,
            Map.of("name", ApiConduits.formValue(conduit, "name")), (ctx, said) -> said(ctx, said)));
        HohenheimEndpoints.API_V1_DEV_HANDLE.setHandler(conduit -> run(conduit, DevNamespaceOperations.CHANGE_HANDLE,
            Map.of("handle", ApiConduits.formValue(conduit, "handle")), (ctx, said) -> namespace(ctx, said)));
    }

    /** A projection of one operation's answer for its caller. */
    @FunctionalInterface
    private interface Answer<R> {
        @NonNull Map<String, Object> of(@NonNull AccessContext ctx, @Nullable R result);
    }

    private static <I, R> @Nullable ActionResult<Object> run(@NonNull Conduit conduit,
                                                            @NonNull Operation<Void, I, R> operation,
                                                            @NonNull Map<String, Object> form,
                                                            @NonNull Answer<R> answer) {
        AccessContext ctx = ApiConduits.requireKey(conduit);
        if (ctx == null) {
            return null;
        }
        OperationResult<R> outcome;
        try {
            OperationRequest<Void, I, R> request = OperationRequest.of(operation, ZenitPlacementSurface.HTTP_API)
                .caller(ctx);
            outcome = OperationPipeline.invoke(form.isEmpty() ? request : request.form(form));
        } catch (Violations refused) {
            return ApiConduits.refusal(conduit, refused);
        } catch (DomainRefusal refused) {
            return ApiConduits.refusal(conduit, refused);
        }
        Map<String, Object> body = answer.of(ctx, outcome.value());
        if (!outcome.told().isEmpty()) {
            // What the call did beside its answer (the namespace's DNS), in the caller's words.
            body.put("told", outcome.told().stream().map(ctx::text).toList());
        }
        return ApiConduits.json(body);
    }

    /** The namespace as it stands after the call: its handle, its wildcard, its base and its site, with the words. */
    private static @NonNull Map<String, Object> namespace(@NonNull AccessContext ctx, @Nullable Microcopy said) {
        Map<String, Object> body = said(ctx, said);
        DevNamespaces.Namespace namespace = DevNamespaces.current(Objects.requireNonNull(ctx.accountId()));
        if (namespace != null) {
            body.put("handle", namespace.handle());
            body.put("base_domain", namespace.baseDomain());
            body.put("wildcard", namespace.wildcard());
            body.put("site_id", namespace.siteId());
        }
        return body;
    }

    private static @NonNull Map<String, Object> names(DevNamespaces.@Nullable LiveNames live) {
        DevNamespaces.LiveNames names = Objects.requireNonNull(live, "a read answers the names");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (DevNamespaces.LiveName name : names.names()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name.name());
            row.put("url", name.origin());
            row.put("since", name.since().toString());
            row.put("from", name.from());
            rows.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("wildcard", names.namespace() == null ? null : names.namespace().wildcard());
        body.put("names", rows);
        body.put("live", rows.size());
        body.put("cap", names.cap());
        return body;
    }

    private static @NonNull Map<String, Object> said(@NonNull AccessContext ctx, @Nullable Microcopy said) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", said == null ? "" : ctx.text(said));
        return body;
    }
}
