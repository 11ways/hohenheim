package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.protoblast.common.time.DurationUnit;
import be.elevenways.zenit.common.orm.field.IntegerField;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Where an app comes back when its server started: the one home of the {@code start_order} and
 * {@code start_wait_seconds} settings every app kind (and a stack) declares, their fields and how they are read.
 *
 * AIDEV-NOTE: the Proxmox "start/shutdown order" and "startup delay" of a guest. A lower order starts first, apps with
 * the same order one after another, and an app without one after every ordered app of its server, all of those
 * together as before; the wait is held after the app came up, before the next is started. Saving either changes
 * nothing that runs: it is read the next time the server's apps are started again (ServerStarts).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StartOrder {

    /** The settings key (and a stack's column) of the order: a whole number, lower first. */
    public static final String ORDER = "start_order";

    /** The settings key (and a stack's column) of the wait after the app came up, in seconds. */
    public static final String WAIT = "start_wait_seconds";

    /** Both settings, in the order their form section shows them. */
    public static final List<String> SETTINGS = List.of(ORDER, WAIT);

    /** The order of {@link Place}s: ordered ones by their order, then by group, the unordered last. */
    public static final Comparator<Place> STARTS_FIRST = Comparator
        .comparing(Place::order, Comparator.nullsLast(Comparator.naturalOrder()))
        .thenComparing(Place::group);

    private StartOrder() {
    }

    /** @return the order's field, empty by default: no order, so after every ordered app */
    public static @NonNull IntegerField orderField() {
        return IntegerField.builder().name(ORDER)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(ORDER))
            .help(HohenheimMicrocopy.HELP.of(ORDER)).build();
    }

    /** @return the wait's field, a length of time in whole seconds, empty by default: no wait */
    public static @NonNull IntegerField waitField() {
        return IntegerField.builder().name(WAIT).duration(DurationUnit.SECOND)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(WAIT))
            .help(HohenheimMicrocopy.HELP.of(WAIT)).build();
    }

    /**
     * Where one app comes back among its server's apps.
     *
     * @param order       its order, null for none
     * @param waitSeconds the seconds held after it came up before the next starts, 0 for none
     * @param group       what starts as one: the app itself, or the stack whose services share the stack's order and
     *                    whose wait is held once, after its last service
     */
    public record Place(@Nullable Integer order, int waitSeconds, @NonNull String group) {

        /** @return whether it comes back in its server's order, before every unordered app */
        public boolean ordered() {
            return this.order != null;
        }
    }

    /** @return the place these settings (or a stack's row values) declare for {@code group} */
    public static @NonNull Place of(@NonNull Map<String, ?> settings, @NonNull String group) {
        return of(settings.get(ORDER), settings.get(WAIT), group);
    }

    /** @return the place of a raw order and wait, as a settings map or a stack's columns hold them */
    public static @NonNull Place of(@Nullable Object order, @Nullable Object waitSeconds, @NonNull String group) {
        Integer wait = RawValues.positiveInt(waitSeconds);
        return new Place(RawValues.parsedInt(order), wait == null ? 0 : wait, group);
    }

    /** @return whether these settings give the app an order */
    public static boolean declaresOrder(@Nullable Map<String, ?> settings) {
        return settings != null && RawValues.parsedInt(settings.get(ORDER)) != null;
    }
}
