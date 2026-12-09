package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.instance.GuestNameServerChoice;
import be.elevenways.hohenheim.instance.InstanceTemplateOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.instance.InstanceTemplateHandlers;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.network.GuestNameServers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.StepAnswers;
import be.elevenways.zenit.common.edit.StepDrawn;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The machine wizard's name server step (board FO162 screen 5): drawn from the Where and Settings answers, it asks
 * only of a Linux container imported from a file, naming what the file's guest asks for names and offering the
 * server and the router with their addresses, each only where that server can give it.
 *
 * AIDEV-NOTE: the choice is written as the kind's {@code name_server} setting (GuestNameServerChoice), read only for an
 * import, so the existing writer (GuestNameServers.chosenFor, at the create and the first deploy) is the one that
 * acts on it. A machine put online without an import is drawn no step: its wizard looks as it did.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ImportNameServerStep {

    /** The step's id. */
    static final String ID = GuestNameServerChoice.SETTING;

    /** The wizard's own entry over the vocabulary, its declared cards; the drawn ones replace it. */
    static final EnumField FIELD = GuestNameServerChoice.field();

    private ImportNameServerStep() {
    }

    /** @return the step, drawn from the earlier answers */
    static @NonNull FormStep step() {
        return FormStep.of(ID, HohenheimMicrocopy.PUT_ONLINE.of("step_name_server"), FIELD.getName())
            .drawnFrom(ImportNameServerStep::draw);
    }

    /** @return the entry as declared: every choice in its own words, drawn only until the step is drawn */
    static @NonNull Select<String> declared() {
        List<FieldOption<String>> cards = new ArrayList<>();
        for (GuestNameServerChoice choice : GuestNameServerChoice.values()) {
            cards.add(card(choice, choice.label(), choice.description()));
        }
        return Select.of(FIELD).presentation(Select.Presentation.CARDS).options(OptionSource.of(cards)).build();
    }

    /**
     * The step as these answers draw it: nothing unless they import a Linux container's file on a host the caller is
     * offered.
     *
     * AIDEV-NOTE: the host is read only for a caller who picks hosts (InstanceTemplateHandlers.picksHosts, the rule a
     * template create's host pick offers by and this operation admits by): a host named by anyone else draws nothing
     * and is never probed.
     */
    private static @NonNull StepDrawn draw(@NonNull StepAnswers answers) {
        @SuppressWarnings("unchecked")
        Map<String, Object> settings = answers.get(InstanceModel.SETTINGS.getName(), Map.class);
        Integer serverId = answers.get(InstanceTemplateOperations.HOST_ID.getName(), Integer.class);
        Row server = serverId == null || !InstanceTemplateHandlers.picksHosts(answers.access()) ? null
            : Models.get(HostModel.class).findById(serverId);
        if (settings == null || server == null
                || !SystemContainerKind.ID.toString().equals(answers.text(InstanceModel.KIND.getName()))) {
            return StepDrawn.nothing();
        }
        String serverName = String.valueOf((Object) server.get(HostModel.NAME));
        List<String> asks = SystemContainerKind.importedAsks(serverName, settings);
        if (asks == null) {
            return StepDrawn.nothing();
        }
        String guest = String.valueOf(answers.text(InstanceTemplateOperations.NAME.getName()));
        String servers = String.join(", ", asks);
        boolean silent = !asks.isEmpty() && GuestNameServers.noneAnswers(server, asks);
        List<FieldOption<String>> cards = new ArrayList<>();
        String own = GuestNameServers.offered(GuestNameServerChoice.SERVER, server, settings);
        if (own != null) {
            cards.add(card(GuestNameServerChoice.SERVER, Microcopy.literal(serverName),
                HohenheimMicrocopy.INSTANCE.of("name_server_choice_server_at").withArg("address", own)));
        }
        String router = GuestNameServers.offered(GuestNameServerChoice.ROUTER, server, settings);
        if (router != null) {
            cards.add(card(GuestNameServerChoice.ROUTER, GuestNameServerChoice.ROUTER.label(),
                HohenheimMicrocopy.INSTANCE.of("name_server_choice_router_at").withArg("address", router)
                    .withArg("server", serverName)));
        }
        cards.add(card(GuestNameServerChoice.LEAVE, GuestNameServerChoice.LEAVE.label(), asks.isEmpty()
            ? GuestNameServerChoice.LEAVE.description()
            : HohenheimMicrocopy.INSTANCE.of(silent ? "name_server_choice_leave_keeps_silent"
                : "name_server_choice_leave_keeps").withArg("servers", servers)));
        return StepDrawn.asking(Select.of(FIELD).presentation(Select.Presentation.CARDS)
                .options(OptionSource.of(cards)).build())
            .leadBy(lead(guest, servers, asks.isEmpty(), silent));
    }

    private static @NonNull Microcopy lead(@NonNull String guest, @NonNull String servers, boolean none,
                                           boolean silent) {
        return HohenheimMicrocopy.INSTANCE.of(none ? "name_server_step_lead_none"
                : silent ? "name_server_step_lead_silent" : "name_server_step_lead")
            .withArg("guest", guest).withArg("servers", servers);
    }

    private static @NonNull FieldOption<String> card(@NonNull GuestNameServerChoice choice, @NonNull Microcopy label,
                                                     @Nullable Microcopy description) {
        return new FieldOption<>(choice.token(), label, null, false, null, description);
    }
}
