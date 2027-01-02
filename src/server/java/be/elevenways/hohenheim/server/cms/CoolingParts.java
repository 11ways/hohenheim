package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.host.CoolingView;
import be.elevenways.hohenheim.host.FanChoiceView;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.host.CardSpeed;
import be.elevenways.hohenheim.server.host.ProcessorBoost;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.host.ThermalSources;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.routing.BoundEndpoint;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.MalformedQuery;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.http.ReturnTarget;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A server's temperatures and fans on its page (board FO187), drawn from {@link ServerCooling.Cooling},
 * {@link ProcessorBoost.Boost} and each card's {@link CardSpeed.Speed}: the part under its drives, the row of one fan,
 * of the processor or of a graphics card opened by the page's address, and the press of a fan's choice, the
 * processor's boost or a card's speed, which is server_set's {@code fans} over that one fan, its
 * {@code processor_boost}, or its {@code graphics_speed} over that one card, through the page's one placement of the
 * server's change ({@link ServedFolderScreens#SERVE_SWITCH}).
 *
 * AIDEV-NOTE: every fact and word is the views' (ServerCooling, ProcessorBoost, CardSpeed); this only lays them out. A
 * fan's row, the processor's and a card's open for whoever manages the server, as its switches do; the answers'
 * sentences are all drawn and the picked one shown, so the sentence changes with the pick before anything is saved.
 * The processor's line and a card's stand under their row while Hohenheim acts on them, and show inside the opened row
 * otherwise; a card's opened row also says each of its inputs against its own limit.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class CoolingParts {

    /**
     * The page's query: the fan whose row stands open and the answer it opens on (the drive warning's link), the
     * temperature row that stands open and the boost it opens on.
     */
    private static final List<ParameterDefinition<?>> PARAMETERS = List.of(HohenheimParams.FAN,
        HohenheimParams.FAN_COOLS, HohenheimParams.HEAT, HohenheimParams.BOOST, HohenheimParams.CARD,
        HohenheimParams.SPEED);

    /** The part's own place on the page: its section's id (widget-host-cooling.hwk). */
    private static final String AT_PART = "#hh-cooling";

    private CoolingParts() {
    }

    /** Declares the part's query parameters on a record tab's conduit, which no entry declares for it. */
    static void declareOn(@NonNull Conduit conduit) {
        Endpoint.declareQueryOn(conduit, MalformedQuery.ABSENT, PARAMETERS);
    }

    /**
     * @return server_set's input of a press of a fan's choice (that fan and what it cools now), of a card's speed (that
     *         card and its choice) or of the processor's boost, judged by the operation itself (an unknown answer, a
     *         connector without a fan, a card or a processor without the setting is refused there); null for a request
     *         naming none
     */
    static OperationInput.@Nullable Values pressed(@NonNull Conduit conduit) {
        String fan = conduit.getParameter(HohenheimParams.FAN);
        if (fan != null) {
            return new OperationInput.Values(Map.of(ServerCooling.FANS,
                fan + "=" + Objects.toString(conduit.getParameter(HohenheimParams.FAN_COOLS), "")));
        }
        String card = conduit.getParameter(HohenheimParams.CARD);
        String speed = conduit.getParameter(HohenheimParams.SPEED);
        if (card != null && speed != null) {
            return new OperationInput.Values(Map.of(CardSpeed.SPEED, card + "=" + speed));
        }
        String boost = conduit.getParameter(HohenheimParams.BOOST);
        return boost == null ? null : new OperationInput.Values(Map.of(ProcessorBoost.BOOST, boost));
    }

    /**
     * @return where the drive warning's "Let a fan cool the drives" leads: the server's page with the row of the first
     *         fan the mainboard decides open on The drives; null where no fan may be given to them
     */
    static @Nullable String letAFanCool(@NonNull Row server, @NonNull String panelSlug) {
        for (ServerCooling.FanRow fan : ServerCooling.of(server).fans()) {
            if (!fan.cools().driven()) {
                return pageOf(server, panelSlug).with(HohenheimParams.FAN, String.valueOf(fan.connector().number()))
                    .with(HohenheimParams.FAN_COOLS, ServerCooling.DRIVES.token()).toUrl() + AT_PART;
            }
        }
        return null;
    }

    /** @return the server's page, its overview */
    private static @NonNull BoundEndpoint<?> pageOf(@NonNull Row server, @NonNull String panelSlug) {
        return CmsRoutes.subpage(panelSlug, HohenheimSlugs.HOSTS, (Integer) server.get(HostModel.ID),
            RecordOverview.SLUG);
    }

    /** @return the server's part under its drives, null for a machine whose temperatures were never read */
    static @Nullable CoolingView view(@NonNull Row server, @NonNull String panelSlug, @NonNull AccessContext access) {
        ServerCooling.Cooling cooling = ServerCooling.of(server);
        if (cooling.at() == null) {
            return null;
        }
        Conduit conduit = access.conduit();
        boolean manages = HohenheimAccess.isAdmin(access);
        String page = pageOf(server, panelSlug).toUrl();
        ProcessorBoost.Boost boost = ProcessorBoost.of(server);
        List<CardSpeed.Speed> speeds = CardSpeed.of(server);
        List<CoolingView.Heat> temperatures = new ArrayList<>();
        for (ServerCooling.Temperature temperature : cooling.temperatures()) {
            if (temperature.drive() != null && temperatures.stream().noneMatch(CoolingView.Heat::group)) {
                temperatures.add(new CoolingView.Heat(words("cooling_group_drives").asString(conduit), "", "", null,
                    true, false, null, false, false, null, null, null));
            }
            String name = temperature.name().asString(conduit);
            String limit = temperature.limit() == null ? "" : words("cooling_degrees")
                .withArg("celsius", temperature.limit()).asString(conduit);
            if (temperature.out() != null) {
                temperatures.add(new CoolingView.Heat(name, "", limit, null, false, true,
                    outLine(temperature).asString(conduit), true, false, null, null, null));
                continue;
            }
            String now = temperature.asleep() ? words("cooling_asleep").asString(conduit)
                : temperature.celsius() == null ? "" : words("cooling_degrees")
                .withArg("celsius", temperature.celsius()).asString(conduit);
            String mark = temperature.near() ? words("cooling_near").asString(conduit) : null;
            if (temperature.thing() == ThermalSources.PROCESSOR && boost.offered()) {
                Microcopy line = boost.pageWords();
                FanChoiceView choice = manages ? boostChoice(boost, server, panelSlug, page, conduit) : null;
                boolean shown = boost.stands() || choice != null;
                temperatures.add(new CoolingView.Heat(name, now, limit, mark, false, false,
                    line == null || !shown ? null : line.asString(conduit), boost.stands(),
                    choice != null && ThermalSources.PROCESSOR.token()
                        .equals(conduit.getParameter(HohenheimParams.HEAT)), choice, null, null));
                continue;
            }
            String card = temperature.heat() == null ? null : temperature.heat().device();
            CardSpeed.Speed speed = temperature.thing() == ThermalSources.GRAPHICS && card != null
                ? CardSpeed.of(speeds, card) : null;
            if (speed != null && speed.state().gone() == null && speed.state().card().offered()) {
                FanChoiceView choice = manages ? speedChoice(speed, server, panelSlug, page, conduit) : null;
                boolean shown = speed.stands() || choice != null;
                temperatures.add(new CoolingView.Heat(name, now, limit, mark, false, false,
                    shown ? speed.pageWords().asString(conduit) : null, speed.stands(),
                    choice != null && ThermalSources.GRAPHICS.token().equals(conduit.getParameter(HohenheimParams.HEAT))
                        && card.equals(conduit.getParameter(HohenheimParams.CARD)), choice, card,
                    choice == null ? null : readings(Objects.requireNonNull(temperature.heat())).asString(conduit)));
                continue;
            }
            temperatures.add(new CoolingView.Heat(name, now, limit, mark, false, false, null, false, false, null,
                card, null));
        }
        Integer asked = cooling.drivable() ? RawValues.parsedInt(conduit.getParameter(HohenheimParams.FAN)) : null;
        ServerCooling.FanCools askedCools = ServerCooling.coolsOf(conduit.getParameter(HohenheimParams.FAN_COOLS));
        List<CoolingView.Fan> fans = new ArrayList<>();
        for (ServerCooling.FanRow fan : cooling.fans()) {
            ServerCooling.Connector connector = fan.connector();
            boolean open = Objects.equals(asked, connector.number());
            fans.add(new CoolingView.Fan(connector.number(),
                connector.rpm() == null ? "" : words("cooling_rpm").withArg("rpm", connector.rpm()).asString(conduit),
                fan.coolsWords().asString(conduit),
                connector.still() ? words("cooling_still").asString(conduit) : null, open,
                manages ? choice(cooling, fan, open && askedCools != null ? askedCools : fan.cools(), server,
                    panelSlug, page, conduit) : null));
        }
        Microcopy empty = cooling.emptyWords();
        Microcopy follows = cooling.followWords();
        Microcopy safe = cooling.safeWords();
        Microcopy own = cooling.ownFansWords();
        Microcopy noBoost = boost.absentWords();
        Microcopy gone = CardSpeed.goneWords(speeds);
        return new CoolingView(cooling.summary().asString(conduit), temperatures, cooling.drivable(), fans,
            empty == null ? null : empty.asString(conduit), follows == null ? null : follows.asString(conduit),
            safe == null ? null : manages ? safe.asString(conduit) + " " + words("cooling_opens").asString(conduit)
                : safe.asString(conduit),
            own == null ? null : own.asString(conduit), noBoost == null ? null : noBoost.asString(conduit),
            gone == null ? null : gone.asString(conduit));
    }

    /**
     * @return a card's inputs, each against its own limit where it states one, in the order read; why there are none
     *         for one that sleeps
     */
    private static @NonNull Microcopy readings(ServerCooling.@NonNull ThingHeat heat) {
        if (heat.asleep()) {
            return words("cooling_asleep_why");
        }
        List<Microcopy> said = new ArrayList<>();
        for (ServerCooling.Input input : heat.inputs()) {
            if (!said.isEmpty()) {
                said.add(Microcopy.literal("; "));
            }
            said.add(input.limit() == null ? words("cooling_input_reading_plain").withArg("input", input.words())
                    .withArg("celsius", input.celsius())
                : words("cooling_input_reading").withArg("input", input.words()).withArg("celsius", input.celsius())
                    .withArg("limit", input.limit()));
        }
        said.add(Microcopy.literal("."));
        return Microcopy.concat(said);
    }

    /** @return the line of a drive out of use under its row: no fan follows it, and its last reading with its time */
    private static @NonNull Microcopy outLine(ServerCooling.@NonNull Temperature temperature) {
        ServerCooling.OutOfUse out = Objects.requireNonNull(temperature.out());
        return out.lastRead() == null || temperature.celsius() == null ? words("cooling_out_of_use_line")
            : words("cooling_out_of_use_line_read").withArg("read", out.lastRead())
                .withArg("celsius", temperature.celsius());
    }

    /** @return a fan's one choice, opening on {@code picked}, each answer posting server_set over this fan alone */
    private static @NonNull FanChoiceView choice(ServerCooling.@NonNull Cooling cooling,
                                                 ServerCooling.@NonNull FanRow fan,
                                                 ServerCooling.@NonNull FanCools picked, @NonNull Row server,
                                                 @NonNull String panelSlug, @NonNull String page,
                                                 @NonNull Conduit conduit) {
        int number = fan.connector().number();
        List<Map<String, Object>> options = new ArrayList<>();
        List<FanChoiceView.Answer> answers = new ArrayList<>();
        for (ServerCooling.FanCools cools : ServerCooling.COOLS) {
            options.add(option(cools.token(), cools.words(), conduit));
            Microcopy refused = cools.driven() ? cooling.drivingRefused() : null;
            answers.add(new FanChoiceView.Answer(cools.token(), cooling.sentence(cools).asString(conduit),
                press(server, panelSlug, page).with(HohenheimParams.FAN, String.valueOf(number))
                    .with(HohenheimParams.FAN_COOLS, cools.token()).toUrl(),
                refused == null ? null : refused.asString(conduit)));
        }
        return new FanChoiceView(words("cooling_choice_label").withArg("connector", number).asString(conduit),
            picked.token(), options, answers, "hh-fan-" + number + "-", page + AT_PART);
    }

    /**
     * @return the processor's one choice of its boost, opening on the answer the page's address picks or else the one
     *         chosen, each answer posting server_set's processor_boost and landing on the row opened again
     */
    private static @NonNull FanChoiceView boostChoice(ProcessorBoost.@NonNull Boost boost, @NonNull Row server,
                                                      @NonNull String panelSlug, @NonNull String page,
                                                      @NonNull Conduit conduit) {
        String back = pageOf(server, panelSlug).with(HohenheimParams.HEAT, ThermalSources.PROCESSOR.token()).toUrl()
            + AT_PART;
        List<Map<String, Object>> options = new ArrayList<>();
        List<FanChoiceView.Answer> answers = new ArrayList<>();
        for (ProcessorBoost.Choice choice : ProcessorBoost.CHOICES) {
            options.add(option(choice.token(), choice.words(), conduit));
            Microcopy refused = ProcessorBoost.refusal(server, choice);
            answers.add(new FanChoiceView.Answer(choice.token(), choice.sentence().asString(conduit),
                press(server, panelSlug, back).with(HohenheimParams.BOOST, choice.token()).toUrl(),
                refused == null ? null : refused.asString(conduit)));
        }
        ProcessorBoost.Choice asked = ProcessorBoost.choiceOf(conduit.getParameter(HohenheimParams.BOOST));
        return new FanChoiceView(words("boost_choice_label").asString(conduit),
            (asked != null ? asked : boost.chosen().choice()).token(), options, answers, "hh-boost-",
            page + AT_PART);
    }

    /**
     * @return a card's one choice of its speed, opening on the answer the page's address picks or else the one chosen,
     *         each answer posting server_set's graphics_speed over this card and landing on its row opened again
     */
    private static @NonNull FanChoiceView speedChoice(CardSpeed.@NonNull Speed speed, @NonNull Row server,
                                                      @NonNull String panelSlug, @NonNull String page,
                                                      @NonNull Conduit conduit) {
        String address = speed.state().card().address();
        String back = pageOf(server, panelSlug).with(HohenheimParams.HEAT, ThermalSources.GRAPHICS.token())
            .with(HohenheimParams.CARD, address).toUrl() + AT_PART;
        List<Map<String, Object>> options = new ArrayList<>();
        List<FanChoiceView.Answer> answers = new ArrayList<>();
        for (CardSpeed.Choice choice : CardSpeed.CHOICES) {
            options.add(option(choice.token(), choice.words(), conduit));
            Microcopy refused = CardSpeed.refusal(server, address, choice);
            answers.add(new FanChoiceView.Answer(choice.token(), choice.sentence().asString(conduit),
                press(server, panelSlug, back).with(HohenheimParams.CARD, address)
                    .with(HohenheimParams.SPEED, choice.token()).toUrl(),
                refused == null ? null : refused.asString(conduit)));
        }
        boolean opened = address.equals(conduit.getParameter(HohenheimParams.CARD));
        CardSpeed.Choice asked = opened ? CardSpeed.choiceOf(conduit.getParameter(HohenheimParams.SPEED)) : null;
        return new FanChoiceView(words("card_speed_choice_label").asString(conduit),
            (asked != null ? asked : speed.chosen().choice()).token(), options, answers,
            "hh-speed-" + address.replace(':', '-').replace('.', '-') + "-", page + AT_PART);
    }

    /** @return one answer of a picker, value and label */
    private static @NonNull Map<String, Object> option(@NonNull String token, @NonNull Microcopy label,
                                                       @NonNull Conduit conduit) {
        Map<String, Object> option = new LinkedHashMap<>();
        option.put("value", token);
        option.put("label", label.asString(conduit));
        return option;
    }

    /** @return where a press of the server's page posts server_set, landing on {@code back} */
    static @NonNull BoundEndpoint<?> press(@NonNull Row server, @NonNull String panelSlug, @NonNull String back) {
        return CmsRoutes.invoke(panelSlug, HohenheimSlugs.HOSTS, HostingRecordWrites.HOSTS.change().id())
            .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf((Object) server.get(HostModel.ID)))
            .with(ReturnTarget.PARAM_DEF, back);
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.SERVER_OVERVIEW.of(key);
    }
}
