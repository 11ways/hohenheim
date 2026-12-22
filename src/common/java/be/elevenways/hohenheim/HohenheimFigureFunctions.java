package be.elevenways.hohenheim;

import be.elevenways.hawkeye.common.annotation.Arg;
import be.elevenways.hawkeye.common.annotation.ClientCopy;
import be.elevenways.hawkeye.common.annotation.HawkeyeFunction;
import be.elevenways.hawkeye.common.copy.CopySet;
import be.elevenways.hawkeye.common.customelement.CustomElement;
import be.elevenways.hawkeye.common.lambda.LambdaReference1;
import be.elevenways.hawkeye.common.render.RenderContext;
import be.elevenways.hohenheim.instance.LiveFigureState;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.channel.ChannelLinks;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.ui.BadgeVariant;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Template bridge to the instance-figure channel (namespace {@code InstanceFigure}): follow one instance's live figure
 * over the page's one link on {@link HohenheimChannels#INSTANCE_FIGURE_KEYS} (core's {@code ChannelLinks.joinShared})
 * and say the figure that arrives, and the wire keys the server writes that figure under.
 *
 * AIDEV-NOTE: a figure's moment rides {@link HohenheimStatsFunctions#AT_KEY}, so a seeded element folds arrivals with
 * {@code InstanceStats.newer} like the gauges do; the element's membership of the page's link belongs to the mounted
 * element (the {@code connect} rule of {@link HohenheimStatsFunctions}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HohenheimFigureFunctions {

    /** Wire key of the {@link InstanceStatus} token a {@link LiveFigureState#NOT_RUNNING} figure says. */
    public static final String STATUS_KEY = "status";

    /** Wire key of the figure's {@link LiveFigureState} token. */
    public static final String STATE_KEY = "state";

    /** Wire key of the headline count the answer reports (the players online). */
    public static final String ONLINE_KEY = "online";

    /** Wire key of the headline's maximum, 0 when it names none. */
    public static final String CAPACITY_KEY = "capacity";

    /** Wire key of the headline fact's label, the package author's words. */
    public static final String LABEL_KEY = "label";

    /** Wire key of the facts a round read, by fact name. */
    public static final String FACTS_KEY = "facts";

    /** Key of a count fact's value inside its wire map. */
    public static final String COUNT_KEY = "count";

    /** Key of a count fact's maximum inside its wire map, absent when it names none. */
    public static final String MAXIMUM_KEY = "maximum";

    private static final Microcopy NOT_ANSWERING = HohenheimMicrocopy.STATUS_PROBE.of("not_answering");

    private static final Microcopy CHECKING = HohenheimMicrocopy.STATUS_PROBE.of("checking");

    private static final Microcopy HEADLINE = HohenheimMicrocopy.STATUS_PROBE.of("figure_headline");

    private static final Microcopy HEADLINE_UNCAPPED = HohenheimMicrocopy.STATUS_PROBE.of("figure_headline_uncapped");

    private static final Microcopy COUNT = HohenheimMicrocopy.STATUS_PROBE.of("figure_count");

    private static final Microcopy COUNT_UNCAPPED = HohenheimMicrocopy.STATUS_PROBE.of("figure_count_uncapped");

    private static final Microcopy ONLINE = HohenheimMicrocopy.STATUS_PROBE.of("figure_online");

    private static final Microcopy ONLINE_UNCAPPED = HohenheimMicrocopy.STATUS_PROBE.of("figure_online_uncapped");

    private HohenheimFigureFunctions() {
    }

    /** Every word a live figure can say: a headline and a count with and without their maximum, each instance state. */
    public static final class Words implements CopySet {
        @Override
        public @NonNull Collection<Microcopy> words() {
            List<Microcopy> words = new ArrayList<>(List.of(NOT_ANSWERING, CHECKING, HEADLINE, HEADLINE_UNCAPPED,
                COUNT, COUNT_UNCAPPED, ONLINE, ONLINE_UNCAPPED));
            for (InstanceStatus status : InstanceStatus.values()) {
                words.add(status.label());
            }
            return words;
        }
    }

    /**
     * Follows the instance's live figure over the page's one figure link and routes every arriving figure to
     * {@code onFigure}, for as long as {@code owner} is connected; connecting again replaces the previous one. A link
     * that ends without the element leaving hands it {@link #ended} last, so it never shows a stale count as live.
     */
    @HawkeyeFunction(
        name = "connect",
        namespace = "InstanceFigure",
        description = "Follow an instance's live figure over the page's figure link",
        returnType = Void.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "owner", required = true, type = CustomElement.class, expectsReference = false,
                 description = "The element whose connection the following lasts"),
            @Arg(name = "instanceId", required = true, type = Integer.class, expectsReference = false,
                 description = "The instance to watch"),
            @Arg(name = "onFigure", required = true, type = LambdaReference1.class, expectsReference = false,
                 description = "Called with every figure map that arrives")
        }
    )
    public static void connect(RenderContext context,
                               @Nullable CustomElement owner,
                               @Nullable Integer instanceId,
                               @Nullable LambdaReference1<Object, ?> onFigure) {
        if (owner == null || instanceId == null || onFigure == null) {
            return;
        }
        ChannelLinks.joinShared(owner, HohenheimChannels.INSTANCE_FIGURE_KEYS, instanceId,
            figure -> onFigure.invoke(context, figure), refused -> onFigure.invoke(context, ended(instanceId)));
    }

    /**
     * {@link #connect} over the Players tab's link ({@link HohenheimChannels#INSTANCE_FIGURE_LISTS_KEYS}): the same
     * figures, the hub asking the facts the package's lists show while this element stays.
     */
    @HawkeyeFunction(
        name = "connectLists",
        namespace = "InstanceFigure",
        description = "Follow an instance's live figure with its Players lists over the Players tab's link",
        returnType = Void.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "owner", required = true, type = CustomElement.class, expectsReference = false,
                 description = "The element whose connection the following lasts"),
            @Arg(name = "instanceId", required = true, type = Integer.class, expectsReference = false,
                 description = "The instance to watch"),
            @Arg(name = "onFigure", required = true, type = LambdaReference1.class, expectsReference = false,
                 description = "Called with every figure map that arrives")
        }
    )
    public static void connectLists(RenderContext context,
                                    @Nullable CustomElement owner,
                                    @Nullable Integer instanceId,
                                    @Nullable LambdaReference1<Object, ?> onFigure) {
        if (owner == null || instanceId == null || onFigure == null) {
            return;
        }
        ChannelLinks.joinShared(owner, HohenheimChannels.INSTANCE_FIGURE_LISTS_KEYS, instanceId,
            figure -> onFigure.invoke(context, figure), refused -> onFigure.invoke(context, ended(instanceId)));
    }

    /**
     * @return the figure an element folds in once its link ended: no figure (silent), at a moment no arrival
     *         outdates, since none follows
     */
    public static @NonNull Map<String, Object> ended(int instanceId) {
        Map<String, Object> figure = HohenheimChannels.INSTANCE_FIGURE_KEYS.frame(instanceId);
        figure.put(HohenheimStatsFunctions.AT_KEY, Long.MAX_VALUE);
        figure.put(STATE_KEY, LiveFigureState.SILENT.token());
        return figure;
    }

    /** @return the figure's state token, {@code waiting} before the first figure */
    @HawkeyeFunction(
        name = "state",
        namespace = "InstanceFigure",
        description = "The state token of a live figure",
        returnType = String.class,
        returnsReference = false,
        arguments = @Arg(name = "figure", required = false, type = Map.class, expectsReference = false,
                         description = "The newest figure map, or null")
    )
    public static @NonNull String state(@Nullable Object figure) {
        return stateOf(figure).token();
    }

    /** @return the badge variant the figure's state reads in */
    @HawkeyeFunction(
        name = "variant",
        namespace = "InstanceFigure",
        description = "The badge variant of a live figure",
        returnType = BadgeVariant.class,
        returnsReference = false,
        arguments = @Arg(name = "figure", required = false, type = Map.class, expectsReference = false,
                         description = "The newest figure map, or null")
    )
    public static @NonNull BadgeVariant variant(@Nullable Object figure) {
        return stateOf(figure).variant();
    }

    /**
     * The figure in words: an answer in its probe's words, an unanswered probe as not answering, an instance not meant
     * to run in its own state's words, nothing yet as being checked.
     */
    @HawkeyeFunction(
        name = "words",
        namespace = "InstanceFigure",
        description = "A live figure in words",
        returnType = Microcopy.class,
        returnsReference = false,
        arguments = @Arg(name = "figure", required = false, type = Map.class, expectsReference = false,
                         description = "The newest figure map, or null")
    )
    @ClientCopy(Words.class)
    public static @NonNull Microcopy words(@Nullable Object figure) {
        return switch (stateOf(figure)) {
            case ANSWERING -> {
                Map<?, ?> map = (Map<?, ?>) figure;
                if (!(map.get(ONLINE_KEY) instanceof Number) || !(map.get(LABEL_KEY) instanceof String label)) {
                    yield NOT_ANSWERING;
                }
                int capacity = count(figure, CAPACITY_KEY);
                yield (capacity > 0 ? HEADLINE.withArg("maximum", capacity) : HEADLINE_UNCAPPED)
                    .withArg("count", count(figure, ONLINE_KEY)).withArg("label", label);
            }
            case SILENT -> NOT_ANSWERING;
            case NOT_RUNNING -> {
                InstanceStatus status = InstanceStatus.forToken(
                    Texts.stringOrNull(((Map<?, ?>) figure).get(STATUS_KEY)));
                yield status == null ? CHECKING : status.label();
            }
            case WAITING -> CHECKING;
        };
    }

    /** @return whether the figure is an answer, the only time a game card shows anything */
    @HawkeyeFunction(
        name = "answering",
        namespace = "InstanceFigure",
        description = "Whether a live figure is an answer of the running server",
        returnType = Boolean.class,
        returnsReference = false,
        arguments = @Arg(name = "figure", required = false, type = Map.class, expectsReference = false,
                         description = "The newest figure map, or null")
    )
    public static boolean answering(@Nullable Object figure) {
        return stateOf(figure) == LiveFigureState.ANSWERING;
    }

    /**
     * One fact of the figure in words: a count with its maximum, a text as the server said it (the package's own
     * language), names joined; nothing when the round read none.
     */
    @HawkeyeFunction(
        name = "fact",
        namespace = "InstanceFigure",
        description = "One fact of a live figure in words",
        returnType = Microcopy.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "figure", required = false, type = Map.class, expectsReference = false,
                 description = "The newest figure map, or null"),
            @Arg(name = "name", required = true, type = String.class, expectsReference = false,
                 description = "The fact's name in its package")
        }
    )
    @ClientCopy(Words.class)
    public static @Nullable Microcopy fact(@Nullable Object figure, @Nullable String name) {
        Object value = factOf(figure, name);
        if (value instanceof Map<?, ?> count && count.get(COUNT_KEY) instanceof Number number) {
            return count.get(MAXIMUM_KEY) instanceof Number most
                ? COUNT.withArg("count", number.intValue()).withArg("maximum", most.intValue())
                : COUNT_UNCAPPED.withArg("count", number.intValue());
        }
        if (value instanceof List<?> names) {
            return Microcopy.literal(String.join(", ", players(figure, name)));
        }
        return value instanceof String text ? Microcopy.literal(text) : null;
    }

    /** @return a count fact as how many are online of the most there may be, "7 of 40 online"; nothing without one */
    @HawkeyeFunction(
        name = "online",
        namespace = "InstanceFigure",
        description = "A count fact of a live figure as how many are online",
        returnType = Microcopy.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "figure", required = false, type = Map.class, expectsReference = false,
                 description = "The newest figure map, or null"),
            @Arg(name = "name", required = true, type = String.class, expectsReference = false,
                 description = "The count fact's name in its package")
        }
    )
    @ClientCopy(Words.class)
    public static @Nullable Microcopy online(@Nullable Object figure, @Nullable String name) {
        if (!(factOf(figure, name) instanceof Map<?, ?> count) || !(count.get(COUNT_KEY) instanceof Number number)) {
            return null;
        }
        return count.get(MAXIMUM_KEY) instanceof Number most
            ? ONLINE.withArg("count", number.intValue()).withArg("maximum", most.intValue())
            : ONLINE_UNCAPPED.withArg("count", number.intValue());
    }

    /** @return the names a players fact holds, empty when the round read none */
    @HawkeyeFunction(
        name = "players",
        namespace = "InstanceFigure",
        description = "The names a players fact of a live figure holds",
        returnType = List.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "figure", required = false, type = Map.class, expectsReference = false,
                 description = "The newest figure map, or null"),
            @Arg(name = "name", required = true, type = String.class, expectsReference = false,
                 description = "The fact's name in its package")
        }
    )
    public static @NonNull List<String> players(@Nullable Object figure, @Nullable String name) {
        List<String> names = new ArrayList<>();
        if (factOf(figure, name) instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof String text) {
                    names.add(text);
                }
            }
        }
        return names;
    }

    /** @return whether a switch fact stands on, null when the round read none (the switch is then not drawn) */
    @HawkeyeFunction(
        name = "switched",
        namespace = "InstanceFigure",
        description = "Whether a switch fact of a live figure stands on, null when it read none",
        returnType = Boolean.class,
        returnsReference = false,
        arguments = {
            @Arg(name = "figure", required = false, type = Map.class, expectsReference = false,
                 description = "The newest figure map, or null"),
            @Arg(name = "name", required = true, type = String.class, expectsReference = false,
                 description = "The switch fact's name in its package")
        }
    )
    public static @Nullable Boolean switched(@Nullable Object figure, @Nullable String name) {
        return factOf(figure, name) instanceof Boolean on ? on : null;
    }

    private static @Nullable Object factOf(@Nullable Object figure, @Nullable String name) {
        return answering(figure) && ((Map<?, ?>) figure).get(FACTS_KEY) instanceof Map<?, ?> facts && name != null
            ? facts.get(name) : null;
    }

    private static @NonNull LiveFigureState stateOf(@Nullable Object figure) {
        return figure instanceof Map<?, ?> map ? LiveFigureState.forToken(map.get(STATE_KEY)) : LiveFigureState.WAITING;
    }

    private static int count(@NonNull Object figure, @NonNull String key) {
        return figure instanceof Map<?, ?> map && map.get(key) instanceof Number number ? number.intValue() : 0;
    }
}
