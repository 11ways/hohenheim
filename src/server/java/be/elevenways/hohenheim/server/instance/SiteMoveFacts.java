package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.hohenheim.model.StoredRows;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Where an address of its own (a site serving no app) keeps the facts of a move between servers: where it moves
 * ({@link #MOVE_TO}) and moved away to ({@link #MOVED_TO}), where it arrives from ({@link #MOVE_FROM}) and came from
 * ({@link #MOVED_FROM}), and the forward the server it left keeps ({@link #FORWARD_UNTIL}, {@link #FORWARD_TO}); the
 * app keeps the same facts in its own columns (InstanceModel.MOVE_TO and the rest).
 *
 * AIDEV-NOTE: settings keys a move alone writes, never a person's setting, as SiteFiles.EARLIER_STORAGES is: no form
 * or tool offers them, no migration carries them, and every write but the move's own keeps them exactly as stored
 * ({@link #keepFacts}), so a form or tool save neither drops nor sets one, whatever the settings it posts. A build
 * before them reads a site that holds them as it is (it forgets a forward and a refused restore, never a file or a
 * name). A carry strips them ({@link #without}): they are facts of one server's record, never of the copy that lands.
 * No history line names them: a key no kind's schema declares is masked when a change is recorded (ChangeNarration).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SiteMoveFacts {

    /** The identity of the server the address moves to: leaving, until the last write of its retire. */
    public static final String MOVE_TO = "move_to";

    /**
     * The identity of the server the address moved away to, written by its retire's last write in place of
     * {@link #MOVE_TO}: the leftover its move left here, whose retire is done.
     */
    public static final String MOVED_TO = "moved_to";

    /** The name of that server, as the move's words say it. */
    public static final String MOVE_TO_NAME = "move_to_name";

    /** The identity of the server the address still arrives from: not served here until it landed. */
    public static final String MOVE_FROM = "move_from";

    /** The identity of the server the address landed from, which alone hears that it landed. */
    public static final String MOVED_FROM = "moved_from";

    /** Until when the server the address left passes its names on, as an ISO instant. */
    public static final String FORWARD_UNTIL = "forward_until";

    /** The public address that forward dials the server the address is served on at. */
    public static final String FORWARD_TO = "forward_to";

    /** The code the address arrives under, which its records take only once it landed (MovedSites.landAddress). */
    public static final String MOVE_CODE = "move_code";

    /**
     * The certificates its landing made here, by key, while it arrives: a landing taken back deletes exactly those,
     * never one that was here before it.
     */
    public static final String MOVE_CERTIFICATES = "move_certificates";

    /** Every fact, which a carry strips. */
    public static final List<String> KEYS = List.of(MOVE_TO, MOVE_TO_NAME, MOVE_FROM, MOVED_FROM, FORWARD_UNTIL,
        FORWARD_TO, MOVE_CODE, MOVE_CERTIFICATES, MOVED_TO);

    /** Whether this thread runs the move's own writes of a site's facts and records ({@link #byMove}). */
    private static final ThreadLocal<Boolean> BY_MOVE = new ThreadLocal<>();

    private SiteMoveFacts() {
    }

    /**
     * Runs a move's own writes of sites: their facts are written as given, and a site arriving or leaving is not
     * refused to them ({@link #refusal}).
     */
    public static <T> T byMove(@NonNull Supplier<T> writes) {
        Boolean outer = BY_MOVE.get();
        BY_MOVE.set(Boolean.TRUE);
        try {
            return writes.get();
        } finally {
            if (outer == null) {
                BY_MOVE.remove();
            }
        }
    }

    /** @return the fact of the site, null when it holds none */
    public static @Nullable String of(@NonNull Row site, @NonNull String key) {
        Object value = RawValues.map(site.get(SiteModel.SETTINGS)).get(key);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    /** @return the keys of the certificates the landing of the arriving site made here, none when it names none */
    public static @NonNull List<Integer> certificatesMade(@NonNull Row site) {
        Object made = RawValues.map(site.get(SiteModel.SETTINGS)).get(MOVE_CERTIFICATES);
        List<Integer> keys = new ArrayList<>();
        if (made instanceof List<?> listed) {
            for (Object key : listed) {
                if (key instanceof Number number) {
                    keys.add(number.intValue());
                }
            }
        }
        return keys;
    }

    /** @return until when the site's names are forwarded, null for no forward or one unreadable */
    public static @Nullable Instant forwardUntil(@NonNull Row site) {
        String until = of(site, FORWARD_UNTIL);
        try {
            return until == null ? null : Instant.parse(until);
        } catch (DateTimeParseException unreadable) {
            return null;
        }
    }

    /** @return the name of the server the site moves or moved to, its identity when no name was kept */
    public static @NonNull String movedToName(@NonNull Row site) {
        String name = of(site, MOVE_TO_NAME);
        String to = of(site, MOVE_TO);
        return name != null ? name : String.valueOf(to != null ? to : of(site, MOVED_TO));
    }

    /** @return the settings without the move's facts, as a carry takes them */
    public static @NonNull Map<String, Object> without(@Nullable Object settings) {
        Map<String, Object> kept = new LinkedHashMap<>(RawValues.map(settings));
        KEYS.forEach(kept::remove);
        return kept;
    }

    /** @return the move's facts the settings hold, by key */
    private static @NonNull Map<String, Object> factsIn(@Nullable Object settings) {
        Map<String, Object> facts = new LinkedHashMap<>(RawValues.map(settings));
        facts.keySet().retainAll(KEYS);
        return facts;
    }

    /**
     * Keeps a site's move facts as stored through every write but the move's own: a save that posts settings without
     * them, or with others, stores the stored ones; a new site starts with none.
     */
    static void keepFacts(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null || Boolean.TRUE.equals(BY_MOVE.get())) {
            return;
        }
        boolean settings = context.isWrittenOnly() ? row.isWritten(SiteModel.SETTINGS) : row.has(SiteModel.SETTINGS);
        if (!settings) {
            return;
        }
        Row stored = context.isCreate() ? null : StoredRows.of(Models.get(SiteModel.class), row);
        Map<String, Object> kept = stored == null ? Map.of() : factsIn(stored.get(SiteModel.SETTINGS));
        Object written = row.get(SiteModel.SETTINGS);
        if (factsIn(written).equals(kept)) {
            return;
        }
        Map<String, Object> after = without(written);
        after.putAll(kept);
        row.set(SiteModel.SETTINGS, after);
    }

    /**
     * Stores the facts on the site's record, trashed or not, a move's own write; a null value removes one.
     *
     * @return whether the site was there
     */
    public static boolean write(int siteId, @NonNull Map<String, Object> facts) {
        return byMove(() -> MoveWork.supplySite(siteId, () -> {
            Row site = Models.get(SiteModel.class).find().withTrashed().noCache().where(SiteModel.ID.eq(siteId))
                .first();
            if (site == null) {
                return false;
            }
            Map<String, Object> settings = new LinkedHashMap<>(RawValues.map(site.get(SiteModel.SETTINGS)));
            facts.forEach((key, value) -> {
                if (value == null) {
                    settings.remove(key);
                } else {
                    settings.put(key, value instanceof Instant instant ? instant.toString() : value);
                }
            });
            site.set(SiteModel.SETTINGS, settings);
            Models.get(SiteModel.class).save(site);
            return true;
        }));
    }

    /** @return why the site cannot be changed by a person now, in a move, outside that move's own steps; null else */
    public static @Nullable Microcopy refusal(@Nullable Row site) {
        if (site == null || site.get(SiteModel.DELETED_AT) != null || Boolean.TRUE.equals(BY_MOVE.get())
                || MoveWork.ownSite(site.get(SiteModel.ID))) {
            return null;
        }
        return inMove(site, "move_address_moving");
    }

    /**
     * @param movingKey the words said of a site that moves to another server, given its name and that server's
     * @return the words of the move the site is in (moving away in {@code movingKey}, or still arriving); null for none
     */
    public static @Nullable Microcopy inMove(@NonNull Row site, @NonNull String movingKey) {
        return MoveWork.inMove(String.valueOf((Object) site.get(SiteModel.NAME)),
            of(site, MOVE_TO) != null ? movedToName(site) : null, movingKey, of(site, MOVE_FROM) != null);
    }

    /**
     * @return the words an address stays in the trash in: it moved to another server of the cluster (its code and its
     *         files live there; the rule InstanceModel keeps for an app), or its retire is not finished yet; null else
     */
    static @Nullable Microcopy movedAway(@NonNull Row site) {
        String key = of(site, MOVED_TO) != null ? "move_address_moved_away"
            : of(site, MOVE_TO) != null ? "move_address_moving" : null;
        return key == null ? null
            : MoveWork.inMove(String.valueOf((Object) site.get(SiteModel.NAME)), movedToName(site), key, false);
    }
}
