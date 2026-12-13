package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.source.GitProviderKinds;
import be.elevenways.hohenheim.source.GitProviderOperations;
import be.elevenways.hohenheim.source.GitProviderOperations.ConnectionTest;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.edit.FieldFormEntryRegistry;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SshPublicKey;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * The git provider entries' shared parts, and the admin provider resource and its /manage twin built from them.
 *
 * AIDEV-NOTE: credentials are static encrypted secret columns, and the connection test lists repositories through
 * the real client, so a wrong token or unusable App key fails HERE, not on the first deploy. What the /manage twin
 * drops, and why: SHARED (the operator's declaration that a credential serves every tenant) is absent from its form
 * and table, the model-level freeze in TenantWrites being the gate every writer answers to; its list is the providers
 * the tenant MANAGES, never the shared ones it may only USE; a failed connection test answers one generic sentence;
 * and the admin history tab stays off it.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class GitProviderParts {

    private GitProviderParts() {
    }

    /** The admin list's "Used on" column: the servers that say they hold a copy of the connection. */
    private static final String USED_ON_COLUMN = "used_on";

    /** @return the admin provider resource: every provider, and the SHARED switch */
    public static @NonNull PanelResource<Row> admin() {
        FormSpec form = connectionForm(true)
            .add(GitProviderModel.SHARED)
            .build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(GitProviderModel.NAME).filterable().build())
            .column(ColumnSpec.fromField(GitProviderModel.KIND).filterable().build())
            .column(ColumnSpec.fromField(GitProviderModel.BASE_URL).copyable().build())
            .column(ColumnSpec.fromField(GitProviderModel.SHARED).filterable().build())
            .column(ColumnSpec.virtual(USED_ON_COLUMN, HohenheimMicrocopy.GIT_PROVIDER.of("used_on_column")).build())
            .column(ColumnSpec.fromField(GitProviderModel.CREATED_AT).build())
            .build();
        return entry(HohenheimIds.id("git_provider"), table, form, GitProviderParts::operatorWords,
                list -> list.computed(Objects.requireNonNull(table.column(USED_ON_COLUMN)),
                    (row, request) -> usedOnNames(row)))
            .writes(ResourceMutations.rows().create().update().delete(GitConnectionWrites.DELETE)
                .beforeSave(GitConnectionWrites::generateKey).build())
            .tabs(ResourceTabs.<Row>none().withHistory().withContributions())
            .build();
    }

    /**
     * @return the servers that say they hold a copy of the connection (GitConnectionHolds), by name, comma-joined;
     *         null for none
     */
    private static @Nullable String usedOnNames(@NonNull Row connection) {
        List<String> names = GitConnectionHolds.usedOn(connection);
        return names.isEmpty() ? null : String.join(", ", names);
    }

    /** @return the record's line naming the servers it is used on, null to keep the field's own help */
    private static @Nullable Microcopy usedOnHelp(@Nullable Object record) {
        String names = record instanceof Row connection ? usedOnNames(connection) : null;
        return names == null ? null : HohenheimMicrocopy.GIT_PROVIDER.of("used_on").withArg("servers", names);
    }

    /** @return the /manage twin: the providers the caller registered, through the delegated form */
    public static @NonNull PanelResource<Row> manage() {
        FormSpec form = connectionForm(false).build();
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(GitProviderModel.NAME).build())
            .column(ColumnSpec.fromField(GitProviderModel.KIND).filterable().build())
            .column(ColumnSpec.fromField(GitProviderModel.BASE_URL).copyable().build())
            .build();
        // Reached from the Apps list's toolbar (ManagePanel's sidebar note). Admins see every provider; everyone else
        // only the ones the walk confirms manage on, so an unowned id reads as MISSING (zenit-cms 404s an out-of-scope
        // load) rather than forbidden. The contributed tabs only (the generic access matrix, which gates itself per
        // record).
        return ManageTwin.reached(entry(ManageTwin.id("git_provider"), table, form, GitProviderParts::tenantWords,
                list -> list), TenantScopes.MANAGED_GIT_PROVIDERS, ResourceTabs.<Row>none().withContributions())
            .standsUnder(HohenheimSlugs.APPS)
            .writes(ResourceMutations.rows().create().update().delete(GitConnectionWrites.DELETE)
                .beforeSave(GitConnectionWrites::generateKey)
                .beforeSave(save -> {
                    if (save.isCreate()) {
                        refuseSharedChange(save.values());
                    }
                })
                // The grant IS the ownership, exactly as for a tenant's instance or database; an operator create
                // plants nothing (an empty subject set IS operator ownership). THE planting loop also drops the scope
                // memo the grant made stale, so the create's own scope check sees the new row.
                .afterSave(save -> {
                    if (save.isCreate()) {
                        HohenheimAccess.grantCreatorManage(GitProviderModel.MODEL_ID,
                            Integer.parseInt(String.valueOf(save.key())), save.access());
                    }
                })
                .build())
            .build();
    }

    /**
     * The connection's own entries both twins ask: its name and kind, the per-kind settings, and the credential its
     * kind clones with: a base URL and token (or GitHub App key) for an API kind, a private key for an SSH kind, each
     * shown only beside a kind that reads it.
     */
    private static FormSpec.@NonNull Builder connectionForm(boolean operator) {
        String kind = GitProviderModel.KIND.getName();
        String[] tokenKinds = kindsCloning(false);
        return FormSpec.builder()
            // An operator's form says on the record where its copies are used; a tenant's names no server.
            .add(operator ? Plain.of(GitProviderModel.NAME).withHelp(GitProviderParts::usedOnHelp)
                : Plain.of(GitProviderModel.NAME))
            .add(FieldFormEntryRegistry.INSTANCE.deriveEntry(GitProviderModel.KIND))
            .add(GitProviderModel.BASE_URL)
            // The per-kind sub-form: the GitHub App identifiers appear on a GitHub provider, an SSH connection's
            // repository on an SSH one, without a second resource or a hand-written visibility rule.
            .add(FieldFormEntryRegistry.INSTANCE.deriveEntry(GitProviderModel.SETTINGS))
            .add(GitProviderModel.ACCESS_TOKEN)
            .add(GitProviderModel.APP_PRIVATE_KEY_PEM)
            .add(Plain.of(GitProviderModel.SSH_PRIVATE_KEY).withHelp(GitProviderParts::publicKeyHelp))
            .showWhen(GitProviderModel.BASE_URL.getName(), kind, tokenKinds)
            .showWhen(GitProviderModel.ACCESS_TOKEN.getName(), kind, tokenKinds)
            .showWhen(GitProviderModel.APP_PRIVATE_KEY_PEM.getName(), kind, tokenKinds)
            .showWhen(GitProviderModel.SSH_PRIVATE_KEY.getName(), kind, kindsCloning(true));
    }

    /** @return the stored tokens of the declared kinds that clone with a key, or with a token */
    private static @NonNull String[] kindsCloning(boolean withKey) {
        return GitProviderKinds.declaredKinds().stream()
            .filter(id -> Objects.requireNonNull(GitProviderKinds.getHandler(id.toString())).clonesWithKey() == withKey)
            .map(Identifier::toString)
            .sorted()
            .toArray(String[]::new);
    }

    /** @return the help naming the public key of a stored SSH connection's private key, null to keep the field's */
    private static @Nullable Microcopy publicKeyHelp(@Nullable Object record) {
        SshPublicKey key = record instanceof Row connection ? GitConnectionWrites.publicKeyOf(connection) : null;
        return key == null ? null : HohenheimMicrocopy.HELP.of("provider_ssh_public_key")
            .withArg("key", key.fileLine());
    }

    /** The entry, list, reads, inline cell and connection test both twins share. */
    private static PanelResource.@NonNull Builder<Row> entry(@NonNull Identifier id, @NonNull TableSpec<Row> table,
                                                             @NonNull FormSpec form,
                                                             @NonNull Function<ConnectionTest, CmsActionResult> words,
                                                             @NonNull UnaryOperator<ResourceList.Builder<Row>> list) {
        return PanelResource.builder(id, HohenheimSlugs.GIT_PROVIDERS, GitProviderOperations.PROVIDER)
            .label(HohenheimMicrocopy.GIT_PROVIDER.of("plural"))
            .recordLabel(HohenheimMicrocopy.GIT_PROVIDER.of("singular"))
            .description(HohenheimMicrocopy.GIT_PROVIDER.of("nav_hint"))
            .icon(Icon.of("code-branch"))
            .navGroup(HohenheimPanel.DEPLOY_GROUP)
            .navOrder(70)
            .reads(ResourceReads.rows())
            // Name and endpoint; the credentials are secret and never enter a search.
            .list(list.apply(ResourceList.rows(table).chrome(ListChrome.MINIMAL)
                .search(GitProviderModel.NAME, GitProviderModel.BASE_URL)).build())
            // The name only. BASE_URL is WHERE the stored access token gets sent, so retyping it in a cell redirects
            // a live secret to another host; KIND selects the AUTH SCHEME, so changing it re-interprets which stored
            // credential columns are read. Everything else on the record is secret.
            .form(ResourceForm.<Row>of(form).inlineEditable(GitProviderModel.NAME).build())
            .actions(List.of(PanelAction.<Row, ConnectionTest>places(GitProviderOperations.TEST_CONNECTION,
                    ActionPlacement.ROW, (request, test) -> words.apply(test))
                .label(HohenheimMicrocopy.GIT_PROVIDER.of("test_connection"))
                .icon(Icon.of("plug-circle-check"))
                .build()));
    }

    /** The operator chose the URL and owns the network it probes, so a failure names the client's own reason. */
    static @NonNull CmsActionResult operatorWords(@NonNull ConnectionTest test) {
        if (test.failure() != null) {
            return CmsActionResult.errorToast(failureWords(test.failure(), true));
        }
        return passed(test);
    }

    /**
     * ONE generic sentence for every failed test on the tenant surface.
     *
     * AIDEV-NOTE: the tenant chose the URL this probe connects to, so echoing the client's own failure ("connection
     * refused", "timed out", a TLS or DNS error) would turn the button into a port scanner of whatever the server can
     * reach, with the toast as its oracle. The real reason is logged by the handler.
     */
    static @NonNull CmsActionResult tenantWords(@NonNull ConnectionTest test) {
        if (test.failure() != null) {
            return CmsActionResult.errorToast(failureWords(test.failure(), false));
        }
        return passed(test);
    }

    /**
     * THE words of a failed connection test on every surface: the operator reads the client's reason and what to
     * check, a tenant the one generic sentence ({@link #tenantWords} says why).
     *
     * @param failure  the client's reason, redacted ({@link ConnectionTest#failure})
     * @param operator whether the reader is the operator
     */
    public static @NonNull Microcopy failureWords(@NonNull String failure, boolean operator) {
        return operator ? HohenheimMicrocopy.GIT_PROVIDER.of("test_failed").withArg("reason", failure)
            : HohenheimMicrocopy.GIT_PROVIDER.of("test_failed_generic");
    }

    private static @NonNull CmsActionResult passed(@NonNull ConnectionTest test) {
        return CmsActionResult.toast(HohenheimMicrocopy.GIT_PROVIDER.of("test_ok")
            .withArg("count", test.repositories()));
    }

    /**
     * Refuse a /manage create that would move SHARED off its default.
     *
     * AIDEV-NOTE: the form omits SHARED and coercion only carries form entries, so this is the twin's EARLY refusal
     * for a wider map. An update needs none: the twin's row writer applies its form entries only, so SHARED never
     * reaches the row. The gate every writer answers to is the model-level freeze in TenantWrites
     * (checkGitProviderWrite), which refuses with the same field and words, beside the identical AccessListModel.SHARED
     * freeze.
     *
     * @throws Violations anchored on the shared field
     */
    static void refuseSharedChange(@NonNull Map<String, Object> coerced) {
        String name = GitProviderModel.SHARED.getName();
        if (coerced.containsKey(name) && Boolean.TRUE.equals(coerced.get(name))
                != Boolean.TRUE.equals(GitProviderModel.SHARED.getDefaultValue())) {
            throw Violations.ofField(name, coerced.get(name), HohenheimMicrocopy.VIOLATIONS.of("tenant_field_frozen"));
        }
    }
}
