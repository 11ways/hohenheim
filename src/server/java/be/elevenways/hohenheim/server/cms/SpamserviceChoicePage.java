package be.elevenways.hohenheim.server.cms;

import be.elevenways.hawkeye.common.NavigationTransport;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SpamserviceInstallationModel;
import be.elevenways.hohenheim.model.SpamserviceUse;
import be.elevenways.hohenheim.server.spamservice.SpamserviceApp;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.spamservice.SpamserviceUses;
import be.elevenways.hohenheim.spamservice.SpamserviceChoiceState;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.action.CmsActionResult;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.render.action.ActionState;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import be.elevenways.zenit.cms.common.render.settings.SettingsPartForm;
import be.elevenways.zenit.cms.common.resource.PanelPage;
import be.elevenways.zenit.cms.server.page.PageActions;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.cms.server.page.SettingsPageRenderer;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.routing.BoundEndpoint;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.forms.common.render.FormEntryState;
import be.elevenways.zenit.forms.common.render.ViolationState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.time.Instant;
import java.util.List;

/**
 * Where the spam service operations stand as page actions (Save, Stop using it, Test), and the part Settings, Abuse
 * protection draws over them ({@link #part}): a page of its own only so a refused Save is drawn again in place, its
 * posted values kept, as every page form is.
 *
 * AIDEV-NOTE: never in the menu; it stands under the settings page, which is where an operator meets it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class SpamserviceChoicePage extends PanelPage {

    /** Save: the one choice, with the address and the key; its confirmation titles the form and labels its submit. */
    static final PanelAction<Object> SAVE = PanelAction.<Object, Microcopy>places(SpamserviceUseOperations.SET,
            ActionPlacement.PAGE, (request, said) -> CmsActionResult.refreshWithToast(said))
        .confirmation(ConfirmationSpec.builder().title(HohenheimMicrocopy.SPAMSERVICE.of("choice_heading"))
            .confirmLabel(HohenheimMicrocopy.SPAMSERVICE.of("save")).build())
        .build();

    /** Test: one of the four answers, drawn under the buttons; a page form names its title and submit even so. */
    static final PanelAction<Object> TEST = PanelAction.<Object, Microcopy>places(SpamserviceUseOperations.TEST,
            ActionPlacement.PAGE, (request, said) -> CmsActionResult.refreshWithToast(said))
        .confirmation(ConfirmationSpec.of(HohenheimMicrocopy.SPAMSERVICE.of("test"),
            HohenheimMicrocopy.SPAMSERVICE.of("test"), HohenheimMicrocopy.SPAMSERVICE.of("test_description"),
            ActionStyle.DEFAULT))
        .build();

    /** The forms' ids on the page. */
    static final String SAVE_FORM = "hh-spam-save";
    static final String STOP_FORM = "hh-spam-stop";
    static final String TEST_FORM = "hh-spam-test";


    /** The key of the settings mount the part stands in (Settings, Abuse protection). */
    static final String SETTINGS_MOUNT = "spamservice";

    /** Draws the settings page the part stands on. */
    private static final SettingsPageRenderer SETTINGS = new SettingsPageRenderer();
    static {
        SpamserviceUseOperations.init();
    }

    @Override public @NonNull Identifier id() { return HohenheimIds.id("spamservice_choice"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.SPAMSERVICE.of("choice_heading"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.SPAMSERVICE_CHOICE; }
    @Override public @NonNull Icon icon() { return Icon.of("robot"); }
    @Override public boolean showInNav() { return false; }
    @Override public @Nullable String standsUnder() { return SettingsPage.DEFAULT_SLUG; }

    /** Its address opens Settings, Abuse protection, the page it draws; its actions keep their own routes. */
    @Override
    public @Nullable RouteTarget landingTarget() {
        return settingsTarget(HohenheimSlugs.ADMIN);
    }

    @Override
    public @NonNull List<PanelAction<Object>> actions() {
        return List.of(SAVE, TEST);
    }

    /**
     * The page is Settings, Abuse protection itself: a refused Save drawn again in place stands on the same settings
     * tab as the part it came from, its values kept and its refusal said, and the address bar names that tab.
     */
    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request) {
        if (!(request.panel().entryBySlug(SettingsPage.DEFAULT_SLUG) instanceof SettingsPage settings)) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "this panel has no settings page",
                HohenheimMicrocopy.SPAMSERVICE.of("choice_heading"));
        }
        // Drawn from this page's route or a refused Save's invoke, neither of which declares the settings page's own
        // query: declared for this request, so the settings page reads its section and search as on its own route.
        Endpoint.declareQueryOn(request.conduit(), List.of(CmsEndpoints.SETTINGS_SECTION_PARAM,
            CmsEndpoints.SETTINGS_SEARCH_PARAM));
        request.conduit().setResponseHeader(NavigationTransport.LOCATION_HEADER,
            settingsAddress(request.panelSlug()));
        return SETTINGS.render(request.panel(), settings, request.access(), null, List.of());
    }

    /**
     * The part as this request's reader sees it; a refused Save drawn again carries its refusal.
     *
     * @return null for a reader withheld the operations
     */
    static @Nullable SpamserviceChoiceState part(@NonNull PanelRequest request) {
        if (!(request.panel().entryBySlug(HohenheimSlugs.SPAMSERVICE_CHOICE) instanceof SpamserviceChoicePage page)) {
            return null;
        }
        PageFormState save;
        PageFormState test;
        try {
            save = PageActions.open(request, page, SpamserviceUseOperations.SET.id()) instanceof PageActions.Form form
                ? form.state() : null;
            test = PageActions.open(request, page, SpamserviceUseOperations.TEST.id()) instanceof PageActions.Form form
                ? form.state() : null;
        } catch (DomainRefusal withheld) {
            return null;
        }
        if (save == null || test == null) {
            return null;
        }
        SpamserviceConnection.Snapshot snapshot = SpamserviceConnection.get().snapshot();
        Row row = Models.get(SpamserviceInstallationModel.class).installation();
        SpamserviceUse use = snapshot.use();
        Row app = SpamserviceApp.appOf(snapshot.instanceId());
        String storedAddress = row == null ? null : row.get(SpamserviceInstallationModel.ADDRESS);
        String host = SpamserviceUseOperations.hostOf(storedAddress);
        String appName = app == null ? null : String.valueOf((Object) app.get(InstanceModel.NAME));
        String appCode = app == null ? null : SpamserviceUseOperations.appLabel(app, request.access())
            .replace(" " + appName, "");

        Microcopy toOwn = use == SpamserviceUse.OWN ? null
            : use == SpamserviceUse.ADDRESS && app != null
                ? HohenheimMicrocopy.SPAMSERVICE.of("switch_to_own").withArg("app", appName).withArg("host", host)
                : app != null ? HohenheimMicrocopy.SPAMSERVICE.of("switch_to_own_again").withArg("app", appName)
                : HohenheimMicrocopy.SPAMSERVICE.of("switch_to_own_first");
        Microcopy toAddress = use == SpamserviceUse.ADDRESS ? null
            : use == SpamserviceUse.OWN && app != null
                ? HohenheimMicrocopy.SPAMSERVICE.of("switch_to_address").withArg("app", appName) : null;

        List<SpamserviceChoiceState.UseLine> uses = new ArrayList<>();
        for (SpamserviceUses used : SpamserviceUses.values()) {
            Long last = snapshot.lastUses().get(used);
            uses.add(new SpamserviceChoiceState.UseLine(used.label(), used.hint(),
                last == null ? null
                    : HohenheimMicrocopy.SPAMSERVICE.of("use_last").withArg("at", Instant.ofEpochMilli(last)),
                used.learnsLastTime()));
        }
        SpamserviceConnection.Tried tried = snapshot.lastTest();
        Microcopy answered = use == null ? null : snapshot.lastAnsweredAt() == null
            ? HohenheimMicrocopy.SPAMSERVICE.of("never_answered")
            : HohenheimMicrocopy.SPAMSERVICE.of("last_answered")
                .withArg("at", Instant.ofEpochMilli(snapshot.lastAnsweredAt()));
        // A refused Save is drawn again as it was posted, its choice and its address (never its key), and says why
        // once: its refusal is the answer the Save was given, so no last answer stands beside it.
        Microcopy refusal = refusalOf(save);
        String postedUse = refusal == null ? null : posted(save, SpamserviceUseOperations.USE.getName());
        String postedAddress = refusal == null ? null : posted(save, SpamserviceUseOperations.ADDRESS.getName());
        String chosen = use == null ? "" : use.token();
        boolean answerShown = tried != null && refusal == null;
        return new SpamserviceChoiceState(chosen,
            postedUse != null && !SpamserviceUse.NONE.equals(postedUse) ? postedUse : chosen, appName,
            app == null ? null : InstanceParts.recordRoute(request.panelSlug(), app, null).toUrl(),
            app == null ? null : HohenheimMicrocopy.SPAMSERVICE.of(SpamserviceApp.running(app) ? "app_line_running"
                : "app_line_stopped").withArg("code", appCode),
            postedAddress != null ? postedAddress : storedAddress == null ? "" : storedAddress,
            use == SpamserviceUse.ADDRESS && snapshot.keySetAt() != null
                ? HohenheimMicrocopy.SPAMSERVICE.of("key_set").withArg("at", Instant.ofEpochMilli(snapshot.keySetAt()))
                : null,
            toOwn, toAddress, answered, uses,
            answerShown ? SpamservicePartWords.answer(tried.answer(), tried.shownAs(),
                use == SpamserviceUse.OWN ? appName : null) : null,
            answerShown && tried.answer().kind().usable(), refusal,
            SAVE_FORM, TEST_FORM, STOP_FORM,
            List.of(form(SAVE_FORM, save, null), form(STOP_FORM, save, stopConfirmation(use, appName)),
                form(TEST_FORM, test, null)));
    }

    /** @return the text a refused page form was posted with for {@code name}, null for none */
    private static @Nullable String posted(@NonNull PageFormState form, @NonNull String name) {
        FormEntryState entry = form.form().entryAt(name);
        return entry != null && entry.value() instanceof String text && !text.isBlank() ? text.strip() : null;
    }

    /** @return a part form over a page action's document */
    private static @NonNull SettingsPartForm form(@NonNull String id, @NonNull PageFormState state,
                                                  ActionState.@Nullable ConfirmationState confirm) {
        return new SettingsPartForm(id, state.postTarget(), state.hidden(), confirm);
    }

    /** @return the one question "Stop using it" asks, which says what happens to the other one */
    private static ActionState.@NonNull ConfirmationState stopConfirmation(@Nullable SpamserviceUse use,
                                                                           @Nullable String appName) {
        Microcopy body = use == SpamserviceUse.OWN && appName != null
            ? HohenheimMicrocopy.SPAMSERVICE.of("stop_using_confirm_own").withArg("app", appName)
            : HohenheimMicrocopy.SPAMSERVICE.of("stop_using_confirm_address");
        return ActionState.ConfirmationState.of(ConfirmationSpec.verb(
            HohenheimMicrocopy.SPAMSERVICE.of("stop_using"), body, ActionStyle.DESTRUCTIVE));
    }

    /** @return why the Save drawn again was refused, null for a Save that was not */
    private static @Nullable Microcopy refusalOf(@NonNull PageFormState save) {
        List<Microcopy> lines = new ArrayList<>();
        for (ViolationState violation : save.form().formLevelViolations()) {
            lines.add(violation.message());
        }
        return lines.isEmpty() ? null : Microcopy.concat(lines);
    }

    /** @return the part Settings, Abuse protection draws, for the settings section's mount */
    public static SettingsPage.@NonNull SectionPart sectionPart() {
        return SpamserviceChoicePage::part;
    }

    /** @return the address of the part on the settings page, where an old link to a spam page leads */
    public static @NonNull String settingsAddress(@NonNull String panelSlug) {
        return settingsTarget(panelSlug).toUrl();
    }

    /** @return the part on the settings page as a route, which a spam page's address opens while none is set */
    public static @NonNull BoundEndpoint<?> settingsTarget(@NonNull String panelSlug) {
        return CmsRoutes.settingsAnchor(panelSlug, SettingsPage.DEFAULT_SLUG, SettingsPage.partAnchor(SETTINGS_MOUNT));
    }
}
