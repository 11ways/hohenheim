package be.elevenways.hohenheim.server.cms;

import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.table.SynthesizedRowActions;
import be.elevenways.zenit.cms.server.panel.PanelActionOffers;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.cms.server.render.action.RowOffer;
import be.elevenways.zenit.common.brand.Brands;
import be.elevenways.zenit.common.routing.ReturnPath;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.protoblast.common.time.RelativeTimeWording;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.Objects;
import be.elevenways.protoblast.common.http.Uri;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.Reader;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.Panel;
import be.elevenways.zenit.cms.common.panel.PanelEntry;
import be.elevenways.zenit.cms.common.panel.PanelRegistry;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.ActivitySources;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.ListChrome;
import be.elevenways.zenit.cms.common.resource.ResourceVerb;
import be.elevenways.zenit.cms.server.panel.PanelGate;
import be.elevenways.zenit.cms.server.panel.ChildCreates;
import be.elevenways.zenit.cms.server.panel.PartsReads;
import be.elevenways.zenit.cms.server.panel.RecordTabGate;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.MalformedQuery;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.common.routing.RouteLocales;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.data.RecordSourceRegistry;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static be.elevenways.hohenheim.RawValues.parsedInt;

/**
 * Shared helpers for the CMS resources: proxy reload and coerced-map copies.
 * Record-tab strips come from the framework (RecordTab.recordTabs);
 * mutation-driven reloads ride {@code ProxyReloadHooks}.
 *
 * AIDEV-NOTE: this used to state "audit writes ride the framework activity log" as an
 * invariant. It is a CONVENTION, not a guarantee: an action whose whole effect is an
 * unrecorded {@code updateAll()} or a daemon call records nothing at all. An action that
 * must be accountable records itself explicitly ({@code History.event} or its save's {@code Change}).
 */
public final class CmsSupport {

    /**
     * The framework activity record source {@code ActivitySources.register} declares over {@code ActionModel}, under
     * its public token {@link ActivitySources#SOURCE}. One home here because three surfaces read it (the admin
     * dashboard feed plus the per-record Recent cards).
     *
     * AIDEV-NOTE: never a literal token or a model id: the source was "zenit.activity" while it read ActivityModel,
     * then ActionModel's id, which the activity log resource's own source answers to since the feed got its public
     * token, titling every row by the action's command type.
     *
     * @throws IllegalStateException when the boot registered no activity source
     */
    public static @NonNull RecordSource<?> activitySource() {
        return RecordSourceRegistry.INSTANCE.requireById(ActivitySources.SOURCE);
    }

    // AIDEV-NOTE: the small operator-declared sets (hosts, DNS peers, git providers, access
    // lists, auth providers, backup targets) are plain ListChrome.MINIMAL, NOT a fourth
    // constant that also drops search. Search on those lists is a DELIBERATE declaration --
    // AdminListPresentationTest pins each of them by slug, and finding a host by the address
    // that renders under its name is the question those lists exist to answer. MINIMAL
    // already removes the three knobs a handful of rows cannot justify.

    /**
     * A high-volume table wide enough that an operator wants to choose columns, but whose
     * questions are answered by the per-column filter row rather than a saved rule tree.
     */
    public static final ListChrome WIDE_LIST = ListChrome.MINIMAL.withColumnPicker(true);

    /**
     * High volume AND a real filter vocabulary: the advanced builder is the only way to ask
     * the question ("every AAAA record under this zone whose value is not in this range").
     */
    public static final ListChrome FILTERABLE_LIST = ListChrome.MINIMAL.withAdvancedFilter(true);

    private CmsSupport() {
    }

    /** The coerced maps the CMS hands to persist/update are immutable; copy before staging values. */
    public static @NonNull Map<String, Object> mutable(@NonNull Map<String, Object> coerced) {
        return new LinkedHashMap<>(coerced);
    }

    // AIDEV-NOTE: there is deliberately NO stored-plus-submitted helper here. The inline cell
    // lane hands a writer a map holding EXACTLY ONE entry, so absence means LEAVE ALONE; an
    // UPDATE writer reads the whole record as coerced.merged() / call.merged() (zenit-cms
    // PartialWrite: the stored form values with the submission over them), and keeps the
    // submitted map for what was sent (containsKey). A hand merge here once duplicated it.

    /**
     * THE resolution of a microcopy outside a template, for the CURRENT request's reader -- the spelling every
     * {@code recordTitle} and rendered cell in this package shares, because those hooks take no conduit and reading
     * the request scope is the framework's own answer to that.
     *
     * @return the resolved text, or null when no request is in scope (a task thread, a
     *         test calling the hook directly), which every caller renders as "no title"
     *         rather than as a raw key
     */
    public static @Nullable String resolvedText(@NonNull Microcopy copy) {
        Conduit conduit = RouteScope.currentConduit();
        return conduit == null ? null : copy.asString(conduit);
    }

    /**
     * @return the current request's reader (its language and the viewer's zone), else the server default locale's,
     *         the one {@link #resolvedTextOrDefault} falls back to
     */
    public static @NonNull Reader currentReader() {
        Conduit conduit = RouteScope.currentConduit();
        return conduit != null ? conduit.getReader()
            : Reader.of(LocaleChain.of(RouteLocales.get().getDefaultLocale()), Zenit.getMessageResolver());
    }

    /**
     * {@link #resolvedText} that always answers, falling back to the SERVER default locale
     * when no request is in scope -- for a value computed on a hook (a form-value snapshot,
     * a derived cell) that a task thread or a direct test call also reaches.
     *
     * @return the resolved text, or the raw key when no runtime is booted at all
     */
    public static @NonNull String resolvedTextOrDefault(@NonNull Microcopy copy) {
        String resolved = resolvedText(copy);
        if (resolved != null) {
            return resolved;
        }
        try {
            return copy.resolve(LocaleChain.of(RouteLocales.get().getDefaultLocale()),
                Zenit.getMessageResolver());
        } catch (RuntimeException unbooted) {
            return copy.key();
        }
    }

    /**
     * The human label of ONE enum value, read off the value's own declaration -- never a
     * second switch over the token, and never the raw token where a label is declared.
     *
     * @return the resolved label, or the raw token when the value declares none, is not
     *         part of the vocabulary, or no request is in scope
     */
    public static @Nullable String enumLabel(@NonNull EnumField field, @Nullable Object token) {
        if (token == null) {
            return null;
        }
        String resolved = resolvedText(enumValueLabel(field, token));
        return resolved != null ? resolved : String.valueOf(token);
    }

    /** @return the declared label of ONE enum value as copy, the raw token as words where the value declares none */
    public static @NonNull Microcopy enumValueLabel(@NonNull EnumField field, @NonNull Object token) {
        EnumField.EnumValue declared = field.getValues().get(String.valueOf(token));
        return declared != null ? declared.getLabel() : Microcopy.literal(String.valueOf(token));
    }

    /**
     * A placed record operation that asks input under a titled form and answers the record it made or now holds,
     * which the panel then opens; the caller adds what differs (sheet, row inlining, prefill).
     *
     * @param landing the URL of that record, from the panel slug and the operation's result
     * @param verb    the form's title and its submit button
     */
    static <R> PanelAction.@NonNull OperationBuilder<Row, R> opensWhatItMade(
            @NonNull Operation<?, ?, R> operation, @NonNull BiFunction<String, R, String> landing,
            @NonNull Microcopy verb, @NonNull Microcopy body) {
        return PanelAction.<Row, R>places(operation, ActionPlacement.ROW,
                (request, made) -> CmsActionResult.redirect(new Uri(landing.apply(request.request().panelSlug(),
                    Objects.requireNonNull(made, "the operation answers the record it made")))))
            .inlineOnRecord(false)
            .inlineInRow(false)
            .confirmation(ConfirmationSpec.verb(verb, body, ActionStyle.DEFAULT));
    }

    /**
     * THE one-sentence description of a peer: microcopy key {@code nav_hint} in the peer's
     * OWN scope, so the sidebar entry, the panel index and the related-pages menu item a
     * demoted peer is reached through all read the same sentence.
     */
    public static @NonNull Microcopy navHint(@NonNull HohenheimMicrocopy scope) {
        return scope.of("nav_hint");
    }

    /**
     * A sentence naming who runs this installation: the key's {@code _named} variant carrying {@code {$operator}}
     * when the installation declares its operator ({@link Brands#OPERATOR}), the plain key otherwise.
     */
    public static @NonNull Microcopy operatorWords(@NonNull HohenheimMicrocopy scope, @NonNull String key) {
        String operator = Brands.operator();
        return operator == null ? scope.of(key) : scope.of(key + "_named").withArg("operator", operator);
    }

    /**
     * THE page title of a record subpage: microcopy key {@code page_title} in the page's
     * OWN scope, carrying the record's name as {@code {$name}}.
     *
     * AIDEV-NOTE: one key name in one place per page, because the alternative is what
     * this replaced -- eleven call sites concatenating an English literal onto a record
     * name, one of which was written AFTER the defect had already been listed. The
     * `{page}_title`-in-a-shared-scope spelling the first three fixed pages used is gone:
     * two pages of the same record type (a zone's records and its zone file) would have
     * had to share one scope, and the whole point of the per-page scope is that each
     * surface owns its own short keys. `page_title` is guarded against reintroduction by
     * PageTitleLocalizationTest.
     *
     * @param scope the page's microcopy scope, e.g. {@link HohenheimMicrocopy#INSTANCE_DEVICE}
     * @param name the record's own name, never translated (it is user data)
     */
    public static @NonNull String pageTitle(@NonNull Conduit conduit, @NonNull HohenheimMicrocopy scope,
                                            @Nullable Object name) {
        return scope.of("page_title").withArg("name", String.valueOf(name))
            .asString(conduit);
    }

    /**
     * THE parent-record id a quick-add bar adds into, read off the REQUEST.
     *
     * AIDEV-NOTE: the framework asks the RESOURCE for its quick-add presets, so a
     * bespoke tab page cannot hand them in -- answering from the request is also the
     * more honest shape, because a page rendering the bar for parent A can then no
     * longer pass parent B. Two sources, in order: the {@code ?param=} prefill a
     * create link carries, then the record whose subpage is being rendered. A
     * malformed value answers null, which renders NO bar rather than a bar whose every
     * add fails on a field nothing shows.
     *
     * @param param      the query parameter AND form entry name of the parent key
     * @param parentSlug the parent resource's slug, whose subpage supplies the fallback
     */
    public static @Nullable Integer scopedParentId(@NonNull Conduit conduit, @NonNull String param,
                                                   @NonNull String parentSlug) {
        Integer prefilled = parsedInt(conduit.getQueryParam(param));
        return prefilled != null ? prefilled : renderedParentId(conduit, parentSlug);
    }

    /**
     * The parent record id a create is made under: the parent it names (ChildCreates.requestedParent: a create form's
     * {@code parent} query, or the parent a create made outside a request names), else the record whose subpage is
     * being rendered; null for none or a malformed value.
     *
     * @param conduit    the request, null outside one
     * @param parentSlug the parent resource's slug, whose subpage supplies the fallback
     */
    public static @Nullable Integer requestedParentId(@Nullable Conduit conduit, @NonNull String parentSlug) {
        Integer named = parsedInt(ChildCreates.requestedParent(conduit));
        return named != null || conduit == null ? named : renderedParentId(conduit, parentSlug);
    }

    /** @return the id of the parent record whose subpage is being rendered, null on any other page */
    private static @Nullable Integer renderedParentId(@NonNull Conduit conduit, @NonNull String parentSlug) {
        if (!parentSlug.equals(conduit.getParameter(CmsEndpoints.RESOURCE_PARAM))) {
            return null;
        }
        return parsedInt(conduit.getParameter(CmsEndpoints.RESOURCE_ID_PARAM));
    }

    /** @return the quick-add bar's preset {@code field -> }{@link #scopedParentId}, empty when it names no parent */
    public static @NonNull Map<String, Object> parentPreset(@NonNull AccessContext access, @NonNull String field,
                                                            @NonNull String parentSlug) {
        Conduit conduit = access.conduit();
        Integer id = conduit == null ? null : scopedParentId(conduit, field, parentSlug);
        return id != null ? Map.of(field, id) : Map.of();
    }

    /** @return the relative-time wording in the request's locale, the English defaults outside a request */
    public static @NonNull RelativeTimeWording timeWording(@Nullable Conduit conduit) {
        return conduit == null ? RelativeTimeWording.agoDefaults() : RelativeTimeWording.resolve(conduit);
    }

    /**
     * THE read of a declared create-form prefill parameter off the request's query string, text trimmed; a malformed
     * value is BAD_REQUEST.
     *
     * @param conduit the request, null for a caller without one (a create default asked by a task)
     * @return the resolved value, or null when there is no request or the parameter is absent or blank
     */
    public static <T> @Nullable T prefill(@Nullable Conduit conduit, @NonNull ParameterDefinition<T> param) {
        return prefill(conduit, MalformedQuery.REFUSED, param);
    }

    /**
     * THE read of a declared query parameter a Hohenheim part reads under a route it does not own, text trimmed.
     *
     * AIDEV-NOTE: a prefill rides the generic CMS create route (or a tab, page or action route), which declares none
     * of Hohenheim's parameters, so it is declared on whichever route answers right before the read: the name and
     * the parse keep ONE home (HohenheimParams). A navigational read (a selection the page only shows) passes ABSENT.
     *
     * @param conduit   the request, null for a caller without one (a create default asked by a task)
     * @param malformed how a value that does not parse reads; one parameter is declared one way per route
     * @return the resolved value, or null when there is no request or the parameter is absent or blank
     */
    @SuppressWarnings("unchecked")
    public static <T> @Nullable T prefill(@Nullable Conduit conduit, @NonNull MalformedQuery malformed,
                                          @NonNull ParameterDefinition<T> param) {
        if (conduit == null) {
            return null;
        }
        Endpoint.declareQueryOn(conduit, malformed, List.of(param));
        T value = conduit.getParameter(param);
        if (value instanceof String text) {
            return text.isBlank() ? null : (T) text.trim();
        }
        return value;
    }

    /**
     * The hosting panel's slug during a cms dispatch (subpages render under /admin AND
     * /manage).
     *
     * AIDEV-NOTE: this replaced a {@code panelBase} that returned {@code "/" + slug} and
     * had ~20 call sites concatenating onto it. It is deliberately a SLUG and not a
     * path: a slug is what {@code CmsRoutes} takes, so there is nothing to concatenate
     * onto and the hand-built-URL failure mode cannot come back through this door.
     */
    public static @NonNull String panelSlug(@NonNull Conduit conduit) {
        String slug = conduit.getParameter(CmsEndpoints.PANEL_PARAM);
        return slug != null && !slug.isBlank() ? slug : HohenheimSlugs.ADMIN;
    }

    /**
     * Whether this render is the DELEGATED tenant panel rather than the operator one.
     *
     * AIDEV-NOTE: the projection question is about the SURFACE, never about the viewer.
     * An operator who opens /manage must see exactly what a tenant sees there, or the
     * projection is untestable by anyone who can also reach /admin -- which is everyone
     * who would notice a leak. Never rewrite this as an isAdmin check.
     *
     * AIDEV-NOTE: shared subpages ({@code InstanceOverview},
     * {@code InstanceProvisioningPage}) render under BOTH panels, so "the delegated
     * resource omits it" only covers the FORM. Anything a subpage puts in its template
     * vars -- a host name, a server id inside a route target, a daemon's own error text
     * -- reaches a tenant unless the page asks this.
     */
    public static boolean isDelegatedPanel(@NonNull Conduit conduit) {
        return HohenheimSlugs.MANAGE.equals(panelSlug(conduit));
    }

    /**
     * Each row's own confirmed delete as its resource offers it on a list, returning to the page: the resource's delete
     * operation where its delete is one, else the list's synthesized delete. A page words it with {@link #relabelled}.
     *
     * @param resourceSlug the slug of the resource the rows are of
     * @return per row, its delete; null where the viewer is offered none or the panel holds no such resource
     */
    public static @NonNull Function<Row, @Nullable InvokeActionState> deleteOffers(
            @NonNull PanelRequest request, @NonNull String resourceSlug, @NonNull List<Row> rows,
            @NonNull String pageUrl) {
        PanelResource<Row> resource = declaredRowEntry(request.panel(), resourceSlug);
        if (resource == null) {
            return row -> null;
        }
        Operation<?, ?, ?> operation = resource.operationOf(ResourceVerb.DELETE);
        return rowOffers(request, resourceSlug, rows, pageUrl,
            operation != null ? operation.id() : SynthesizedRowActions.DELETE);
    }

    /**
     * One row action of a resource, by its id, as its list offers it to this viewer on each row, returning to the
     * page: a page that draws another resource's rows (the apps using a folder) offers their own actions so.
     *
     * @param resourceSlug the slug of the resource the rows are of
     * @return per row, the action; null where the viewer is offered none or the panel holds no such resource
     */
    public static @NonNull Function<Row, @Nullable InvokeActionState> rowOffers(
            @NonNull PanelRequest request, @NonNull String resourceSlug, @NonNull List<Row> rows,
            @NonNull String pageUrl, @NonNull Identifier actionId) {
        PanelResource<Row> resource = declaredRowEntry(request.panel(), resourceSlug);
        if (resource == null || rows.isEmpty()) {
            return row -> null;
        }
        Function<Row, List<RowOffer>> offers = PanelActionOffers.rowsForRender(request, resource, null, rows,
            request.access(), ReturnPath.of(pageUrl));
        return row -> {
            for (RowOffer offer : offers.apply(row)) {
                InvokeActionState action = offer.invoke();
                if (action != null && actionId.equals(action.id())) {
                    return action;
                }
            }
            return null;
        };
    }

    /**
     * One action of a record's tab as this viewer is offered it there, returning to the tab's page: a ROW action as the
     * tab's row offers draw it, a PAGE action as the button opening its dialog ({@link PageActions#tabButton}).
     *
     * @param resourceSlug the slug of the resource the record is a row of
     * @return null when the viewer is not offered it
     */
    public static @Nullable InvokeActionState tabAction(@NonNull PanelRequest request, @NonNull PanelAction<Row> action,
                                                        @NonNull String resourceSlug, @NonNull Row record,
                                                        @NonNull String tabSlug, @NonNull String pageUrl) {
        return tabAction(request, action, resourceSlug, record, tabSlug, null, pageUrl);
    }

    /**
     * {@link #tabAction(PanelRequest, PanelAction, String, Row, String, String)} of an action drawn once per item the
     * tab lists ({@code PanelAction.OperationBuilder#perItem}), carrying that item.
     *
     * @param item the item this copy of the action acts on, null for an action not drawn per item
     */
    public static @Nullable InvokeActionState tabAction(@NonNull PanelRequest request, @NonNull PanelAction<Row> action,
                                                        @NonNull String resourceSlug, @NonNull Row record,
                                                        @NonNull String tabSlug, @Nullable String item,
                                                        @NonNull String pageUrl) {
        PanelResource<Row> resource = rowEntry(request.panel(), resourceSlug);
        if (action.placement().pageForm()) {
            if (item != null) {
                throw new IllegalArgumentException("PAGE action " + action.id() + " is never drawn per item");
            }
            return PageActions.tabButton(request, resource, record, tabSlug, action, ReturnPath.of(pageUrl));
        }
        return tabOffer(request, action, resource, record, tabSlug, item, pageUrl);
    }

    /** @return a tab's ROW action over a record of any type as this viewer is offered it, null when not offered */
    static <T> @Nullable InvokeActionState tabOffer(@NonNull PanelRequest request, @NonNull PanelAction<T> action,
                                                    @NonNull PanelEntry resource, @NonNull T record,
                                                    @NonNull String tabSlug, @Nullable String item,
                                                    @NonNull String pageUrl) {
        for (RowOffer offer : PanelActionOffers.tabOffers(List.of(action), resource, record, tabSlug, item, request,
                ReturnPath.of(pageUrl))) {
            if (offer.invoke() != null) {
                return offer.invoke();
            }
        }
        return null;
    }

    /**
     * The row entry a panel registers under one slug: the panel's own declaration, never a second instance beside it.
     *
     * @throws IllegalStateException when the panel registers no row entry under that slug
     */
    public static @NonNull PanelResource<Row> rowEntry(@NonNull Panel panel, @NonNull String slug) {
        PanelResource<Row> entry = declaredRowEntry(panel, slug);
        if (entry == null) {
            throw new IllegalStateException("panel '" + panel.slug() + "' declares no row entry '" + slug + "'");
        }
        return entry;
    }

    /**
     * {@link #rowEntry}, answering null when the panel declares nothing under that slug, which is what a role this
     * node runs without leaves behind ({@link HohenheimPanel#addIf}).
     *
     * @throws IllegalStateException when the slug names an entry that is not a row entry
     */
    @SuppressWarnings("unchecked")
    public static @Nullable PanelResource<Row> declaredRowEntry(@NonNull Panel panel, @NonNull String slug) {
        PanelEntry declared = panel.entryBySlug(slug);
        if (declared == null) {
            return null;
        }
        if (declared instanceof PanelResource<?> entry && entry.subject().modelId() != null) {
            return (PanelResource<Row>) entry;
        }
        throw new IllegalStateException("panel '" + panel.slug() + "' declares no row entry '" + slug + "'");
    }

    /**
     * {@link #declaredRowEntry} when the panel also admits this viewer to it ({@link Panel#admits}, the judgement the
     * entry's own routes and a child list's sections make), so a page that links into it never draws a link that
     * would answer "page not found": the /manage panel declares no twin of several admin-only entries.
     *
     * @return null when the panel declares no such entry or refuses this viewer
     */
    public static @Nullable PanelResource<Row> admittedRowEntry(@NonNull Panel panel, @NonNull String slug,
                                                                @NonNull AccessContext access) {
        PanelResource<Row> entry = declaredRowEntry(panel, slug);
        return entry != null && panel.admits(entry, access) ? entry : null;
    }

    /**
     * Whether this viewer may follow a door to a record of another entry of the panel rendering this page: that
     * entry's read reaches the record (the scope a tenant's grants draw), and the tab, when one is named, is open for
     * it. A door that would answer "page not found" is not drawn: a tenant granted the instance alone reads the
     * addresses of the site serving it, but neither the site nor its domains are theirs to open.
     *
     * @param tab the record tab the door opens, null for the record itself
     */
    static boolean opens(@NonNull AccessContext access, @NonNull String entrySlug, @Nullable Object key,
                         @Nullable String tab) {
        return key != null && openable(access, entrySlug, List.of(key), tab).contains(String.valueOf(key));
    }

    /**
     * {@link #opens} for every record of a card or a list at once: one grouped read of the records, so a card's doors
     * cost the same for two records as for twenty.
     *
     * @param tab the record tab the doors open, null for the records themselves
     * @return the keys, as the records' pages spell them, whose doors this viewer may follow
     */
    static @NonNull Set<String> openable(@NonNull AccessContext access, @NonNull String entrySlug,
                                         @NonNull Collection<?> keys, @Nullable String tab) {
        Conduit conduit = access.conduit();
        Panel panel = keys.isEmpty() || conduit == null ? null : PanelRegistry.getBySlug(panelSlug(conduit));
        PanelResource<Row> entry = panel == null ? null : declaredRowEntry(panel, entrySlug);
        if (entry == null || !panel.admits(entry, access)) {
            return Set.of();
        }
        PanelRequest request = PanelGate.request(panel, access);
        Set<String> open = new HashSet<>();
        for (Row record : PartsReads.<Row>loadRows(request, entry, List.<Object>copyOf(keys), access)) {
            if (tab == null
                || RecordTabGate.judge(request, entry, record, tab) instanceof RecordTabGate.Verdict.Open<Row>) {
                open.add(PartsReads.rowKey(entry, record));
            }
        }
        return open;
    }
}
