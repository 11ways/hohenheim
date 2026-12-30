package be.elevenways.hohenheim.server.source;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.source.GitProviderRefField;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.validation.UrlPolicy;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The one construction funnel of provider clients, and the derivation of the per-clone
 * credential environment. WHICH client a row gets is the kind's own declaration
 * ({@link GitProviderKind#clientFor}), reached through the compile-time-discovered
 * {@link GitProviderKinds} map: {@link GithubProviderKind} (PAT or App-minted
 * installation tokens), {@link GitlabProviderKind} (v4 API, clone user {@code oauth2})
 * and {@link GiteaProviderKind} (v1 API, token in the password position). An undeclared
 * kind is refused by name -- unknown fails CLOSED.
 *
 * ADDING A KIND is ONE class: a {@link GitProviderKind} implementation (plus its
 * {@link ApiProviderClient} subclass). It registers itself, its label/icon/schema enter
 * the model's RegistryMemberField live, and nothing here changes. Everything downstream is
 * kind-agnostic on purpose -- the repository/branch pickers, the credential environment
 * below, the connection test and the webhook receiver all route through this funnel or
 * through provider-neutral headers.
 *
 * AIDEV-NOTE: Gitea was webhook-only until 2026-08-08 -- the inbound path accepted its
 * signature while {@code clientFor} refused the kind by name, so a Gitea repository could
 * not be picked or cloned with managed credentials. That half-wiring is closed; the
 * INBOUND path stays kind-agnostic (it verifies headers, it does not consult this funnel),
 * which is why a Gitea webhook worked at all without a client.
 */
public final class GitProviders {

    /** Providers speak http(s) only; embedded user-info is a credential in a URL. */
    private static final UrlPolicy BASE_URL_POLICY = UrlPolicy.builder()
        .schemes("http", "https")
        .build();

    private GitProviders() {
    }

    /**
     * @throws Violations naming the refusal (unknown provider, undeclared kind)
     */
    public static @NonNull GitProviderClient clientFor(int providerId) {
        Row provider = Models.get(GitProviderModel.class).findById(providerId);
        if (provider == null) {
            throw Violations.ofField(GitSourceSchema.PROVIDER_ID, providerId,
                HohenheimMicrocopy.VIOLATIONS.of("git_provider_unknown"));
        }
        return clientFor(provider);
    }

    /**
     * The client of one provider row, its API calls held to the row's reach: public
     * addresses only unless the provider is operator-owned ({@link SourceOwnership}).
     *
     * @throws Violations naming the refusal (undeclared kind, unusable or missing base URL)
     */
    public static @NonNull GitProviderClient clientFor(@NonNull Row provider) {
        refuseDeletedAtHome(provider);
        GitProviderKind kind = requireKind(provider.get(GitProviderModel.KIND));
        return kind.clientFor(provider, validatedBaseUrl(kind,
            provider.get(GitProviderModel.BASE_URL)), SourceOwnership.providerGuard(provider));
    }

    /**
     * @return the words saying a copy held here was deleted at its home, so nothing builds from it any more; null
     *         for a connection that is not such a copy
     */
    public static @Nullable Microcopy deletedAtHome(@NonNull Row provider) {
        if (!GitProviderModel.held(provider) || provider.get(GitProviderModel.HOME_DELETED_AT) == null) {
            return null;
        }
        Object id = provider.get(GitProviderModel.ID);
        String code = RecordCodes.codeUnjudged(GitProviderModel.MODEL_ID, String.valueOf(id));
        return HohenheimMicrocopy.VIOLATIONS.of("git_connection_deleted_at_home")
            .withArg("name", String.valueOf((Object) provider.get(GitProviderModel.NAME)))
            .withArg("code", code == null ? String.valueOf(id) : code)
            .withArg("server", homeOf(provider));
    }

    /** @return the home of a copy held here, as whom the work is done for is told its name */
    private static @NonNull Microcopy homeOf(@NonNull Row copy) {
        return ServerSight.told(copy.get(GitProviderModel.HOME_TOKEN), copy.get(GitProviderModel.HOME_NAME));
    }

    /** @throws Violations {@code git_connection_deleted_at_home} for a copy its home deleted */
    private static void refuseDeletedAtHome(@NonNull Row provider) {
        Microcopy deleted = deletedAtHome(provider);
        if (deleted != null) {
            throw Violations.ofField(GitSourceSchema.PROVIDER_ID, provider.get(GitProviderModel.ID), deleted);
        }
    }

    /**
     * THE per-kind validity check of a provider row, asked by the write hook
     * ({@link #installKindInvariant}) so a bad row is refused at SAVE, and again here so
     * a row written outside a form (a seed, a test, a future API) can never build a
     * client that talks to the wrong host.
     *
     * @throws Violations naming the refusal (undeclared kind, unusable or missing base URL)
     */
    public static void validate(@Nullable String kindToken, @Nullable String baseUrl) {
        validatedBaseUrl(requireKind(kindToken), baseUrl);
    }

    /** @throws Violations {@code git_provider_kind_unavailable} for an undeclared kind */
    private static @NonNull GitProviderKind requireKind(@Nullable String kindToken) {
        GitProviderKind kind = GitProviderKinds.getHandler(kindToken);
        if (kind == null) {
            throw Violations.ofField(GitProviderModel.KIND.getName(), kindToken,
                HohenheimMicrocopy.VIOLATIONS.of("git_provider_kind_unavailable")
                    .withArg("kind", String.valueOf(kindToken)));
        }
        return kind;
    }

    /**
     * @return the trimmed base URL, or null when the kind uses its public host
     * @throws Violations when the URL is unusable, or missing on a kind that requires one
     */
    private static @Nullable String validatedBaseUrl(@NonNull GitProviderKind kind,
                                                     @Nullable String baseUrl) {
        String trimmed = trimmed(baseUrl);
        if (trimmed.isEmpty()) {
            if (kind.requiresBaseUrl()) {
                throw Violations.ofField(GitProviderModel.BASE_URL.getName(), baseUrl,
                    HohenheimMicrocopy.VIOLATIONS.of("git_provider_base_url_required"));
            }
            return null;
        }
        String problem = BASE_URL_POLICY.problemOf(trimmed);
        if (problem != null) {
            throw Violations.ofField(GitProviderModel.BASE_URL.getName(), baseUrl,
                HohenheimMicrocopy.VIOLATIONS.of("git_provider_bad_base_url").withArg("reason", problem));
        }
        return trimmed;
    }

    private static volatile boolean kindInvariantInstalled;

    /**
     * Install THE per-kind row invariant on the GitProviderModel write pipeline, so an
     * undeclared kind or a Gitea row without a base URL is refused at SAVE rather than at
     * the first deploy -- one check for the admin form, the delegated /manage form, a
     * revision restore and any future writer.
     */
    public static synchronized void installKindInvariant() {
        if (kindInvariantInstalled) {
            return;
        }
        kindInvariantInstalled = true;
        // beforeVALIDATE, and reading through the EFFECTIVE row: a partial write (the
        // inline cell lane submits ONE entry) must be judged against what the row will
        // actually hold, never against the keys this submission happened to carry.
        GitProviderModel.SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            Row stored = StoredRows.of(Models.get(GitProviderModel.class), row);
            if (stored != null) {
                refuseHeldChange(stored);
            }
            validate(Objects.toString(row.afterWrite(GitProviderModel.KIND, stored), null),
                Objects.toString(row.afterWrite(GitProviderModel.BASE_URL, stored), null));
        });
        GitProviderModel.SCHEMA.addBeforeRemoveHook(context -> context.eachDoomedRow(GitProviders::refuseHeldChange));
    }

    /**
     * Refuses a change or a delete of a copy this server holds of another server's connection by anyone but this
     * server's own work (a move landing it, a copy no app uses any more): its home changes it.
     *
     * @throws Violations {@code git_connection_held}, naming the connection's home
     */
    private static void refuseHeldChange(@NonNull Row stored) {
        if (GitProviderModel.held(stored) && !TenantWrites.systemOrCaller(caller -> false)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("git_connection_held")
                .withArg("name", String.valueOf((Object) stored.get(GitProviderModel.NAME)))
                .withArg("server", homeOf(stored)));
        }
    }

    /**
     * Who uses each of the connections: the live apps and the app templates whose settings name it, in any field the
     * kind's settings schema declares as a connection ({@link GitProviderRefField}), read once for every asked
     * connection together.
     *
     * AIDEV-NOTE: the one answer to "who uses this connection", for a delete's refusal and for a held copy's removal
     * alike; a preview builds from its app's settings and a build hook names its app, so both are used through it.
     * Settings are a map no query narrows, so the rows are read whole and judged here, never once per connection.
     *
     * @param besides the id of an app whose use is not counted (one that has just moved away and is not trashed yet),
     *                null for none
     * @return per connection id naming any, the names of the apps and templates naming it
     */
    public static @NonNull Map<Integer, List<String>> appsNaming(@NonNull Set<Integer> ids,
                                                                @Nullable Integer besides) {
        Map<Integer, List<String>> using = new HashMap<>();
        Map<String, List<String>> fields = new HashMap<>();
        for (String kind : InstanceKinds.kindsWhere(handler -> !connectionFields(handler.getSchema()).isEmpty())) {
            fields.put(kind, connectionFields(InstanceKinds.getHandler(kind).getSchema()));
        }
        if (ids.isEmpty() || fields.isEmpty()) {
            return using;
        }
        List<String> kinds = List.copyOf(fields.keySet());
        for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.KIND.in(kinds))
                .where(InstanceModel.liveAuthored()).all()) {
            if (app.get(InstanceModel.ID).equals(besides)) {
                continue;
            }
            naming(ids, fields.get(app.get(InstanceModel.KIND)), InstanceModel.settingsOf(app),
                app.get(InstanceModel.NAME), using);
        }
        for (Row template : Models.get(InstanceTemplateModel.class).find()
                .where(InstanceTemplateModel.KIND.in(kinds)).all()) {
            naming(ids, fields.get(template.get(InstanceTemplateModel.KIND)),
                RawValues.map(template.get(InstanceTemplateModel.SETTINGS.getName())),
                template.get(InstanceTemplateModel.NAME), using);
        }
        return using;
    }

    /** Adds {@code name} under each asked connection one of the {@code fields} of {@code settings} names. */
    private static void naming(@NonNull Set<Integer> ids, @NonNull List<String> fields,
                               @NonNull Map<String, Object> settings, @Nullable Object name,
                               @NonNull Map<Integer, List<String>> using) {
        for (String field : fields) {
            Integer provider = RawValues.positiveInt(settings.get(field));
            if (provider != null && ids.contains(provider)) {
                using.computeIfAbsent(provider, id -> new ArrayList<>()).add(String.valueOf(name));
            }
        }
    }

    /**
     * The connections an app names: per field its kind's settings schema declares as a connection
     * ({@link GitProviderRefField}), the connection's id there; none for a kind declaring none.
     */
    public static @NonNull Map<String, Integer> connectionsOf(@NonNull Row app) {
        InstanceKindHandler kind = InstanceKinds.handlerOf(app);
        Map<String, Object> settings = InstanceModel.settingsOf(app);
        Map<String, Integer> named = new LinkedHashMap<>();
        for (String field : connectionFields(kind == null ? null : kind.getSchema())) {
            Integer provider = RawValues.positiveInt(settings.get(field));
            if (provider != null) {
                named.put(field, provider);
            }
        }
        return named;
    }

    /** @return the fields of a kind's settings schema that name a Git connection */
    private static @NonNull List<String> connectionFields(@Nullable Schema schema) {
        return schema == null ? List.of() : schema.getFields().values().stream()
            .filter(field -> field instanceof GitProviderRefField).map(Field::getName).toList();
    }

    /**
     * What a clone or fetch of the source authenticates with: the bound provider's own access
     * ({@link GitProviderClient#cloneAccess}); the caller closes it once git ran.
     *
     * @return null when the source is not provider-bound
     * @throws IOException when the provider cannot mint/supply a credential
     */
    public static @Nullable GitAccess access(@NonNull Map<String, Object> sourceSettings) throws IOException {
        Binding binding = bindingOf(sourceSettings);
        return binding == null ? null : clientFor(binding.providerId()).cloneAccess(binding.repository());
    }

    /**
     * The URL a source clones from: the bound provider's clone URL, else the declared {@code repository_url}.
     *
     * @throws Violations {@code source_no_repository} when the source declares neither
     */
    public static @NonNull String requireCloneUrl(@NonNull Map<String, Object> sourceSettings) {
        Binding binding = bindingOf(sourceSettings);
        String url = binding != null
            ? clientFor(binding.providerId()).cloneUrl(binding.repository())
            : trimmed(sourceSettings.get(GitSourceSchema.REPOSITORY_URL));
        if (url.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_no_repository"));
        }
        return url;
    }

    /** @return the source's provider binding, or null when it names no provider or no repository */
    public static @Nullable Binding bindingOf(@NonNull Map<String, Object> sourceSettings) {
        Integer providerId = RawValues.positiveInt(sourceSettings.get(GitSourceSchema.PROVIDER_ID));
        String repository = trimmed(sourceSettings.get(GitSourceSchema.REPOSITORY));
        return providerId == null || repository.isEmpty() ? null : new Binding(providerId, repository);
    }

    /** A source bound to a git provider: its clone URL and credentials derive from the provider and repository. */
    public record Binding(int providerId, @NonNull String repository) {
    }
}
