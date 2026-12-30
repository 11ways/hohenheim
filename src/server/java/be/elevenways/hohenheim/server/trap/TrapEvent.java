package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.util.BlastString;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One thing that happened at the trap, as the spool keeps it.
 *
 * AIDEV-NOTE: every text in here is an attacker's: data, never a command, a path or a pattern, escaped wherever it is
 * shown. The kinds and their fields are the spool's format, version {@link #VERSION}: the trap and the Hohenheim
 * reading it may be of different builds, so a field that changes its meaning raises the version and a reader that
 * does not know a kind says so ({@link TrapSpoolReader.Page#unreadable}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public sealed interface TrapEvent {

    /** The version of the format, on every line. */
    int VERSION = 1;

    /** A name and password tried; {@code accepted} when the trap let them in. */
    record Password(@NonNull String name, @NonNull String password, boolean accepted) implements TrapEvent {
    }

    /** The public half of a key offered, never accepted. */
    record Key(@NonNull String name, @NonNull String type, @NonNull String fingerprint, @NonNull String key)
            implements TrapEvent {
    }

    /** A session began; {@code client} is what the client calls itself. */
    record SignedIn(@NonNull String name, @NonNull String client) implements TrapEvent {
    }

    /** A password that was let in found no room. */
    record TurnedAway(@NonNull Limit limit) implements TrapEvent {
    }

    /**
     * A line that was sent, and what the pretend shell answered.
     *
     * @param cut    whether the line was longer than kept here
     * @param answer the beginning of the answer
     * @param status the exit status given
     * @param typed  the milliseconds between the line's first and last piece
     * @param pieces in how many pieces it came: a person's line comes key by key, a script's at once
     */
    record Line(@NonNull String text, boolean cut, @NonNull String answer, int status, long typed, int pieces)
            implements TrapEvent {
    }

    /** Something wanted from or through this server; nothing was fetched, connected to or opened. */
    record Wanted(@NonNull Want want, @NonNull String target) implements TrapEvent {
    }

    /** A key written where it would let its holder sign in. */
    record Planted(@NonNull String place, @NonNull String key) implements TrapEvent {
    }

    /**
     * A file sent, which was counted and dropped.
     *
     * @param bytes  what arrived of it
     * @param sha256 the digest of what arrived
     * @param whole  whether that was all of it, in order
     */
    record Upload(@NonNull Way way, @NonNull String name, long bytes, @NonNull String sha256, boolean whole)
            implements TrapEvent {
    }

    /** The session ended. */
    record Ended(@NonNull End why, int lines, long seconds) implements TrapEvent {
    }

    /** Which limit turned a sign-in away. */
    enum Limit { SESSIONS_OF_ADDRESS, SESSIONS, SIGN_INS }

    /** What was wanted. */
    enum Want { FETCH, CONNECT, LISTEN, TUNNEL, AGENT, X11 }

    /** How a file came. */
    enum Way { SHELL, SCP, SFTP }

    /** Why a session ended. */
    enum End { LEFT, TIME, LINES, LINE_LENGTH, UPLOAD_SIZE, SPOOL }

    /** @return the kind's name in the spool */
    default @NonNull String kind() {
        return switch (this) {
            case Password event -> "password";
            case Key event -> "key";
            case SignedIn event -> "signed_in";
            case TurnedAway event -> "turned_away";
            case Line event -> "line";
            case Wanted event -> "wanted";
            case Planted event -> "planted";
            case Upload event -> "upload";
            case Ended event -> "ended";
        };
    }

    /** @return the kind's fields as the spool writes them */
    default @NonNull Map<String, Object> fields() {
        Map<String, Object> fields = new LinkedHashMap<>();
        switch (this) {
            case Password event -> {
                fields.put("name", event.name());
                fields.put("password", event.password());
                fields.put("accepted", event.accepted());
            }
            case Key event -> {
                fields.put("name", event.name());
                fields.put("type", event.type());
                fields.put("fingerprint", event.fingerprint());
                fields.put("key", event.key());
            }
            case SignedIn event -> {
                fields.put("name", event.name());
                fields.put("client", event.client());
            }
            case TurnedAway event -> fields.put("limit", token(event.limit()));
            case Line event -> {
                fields.put("text", event.text());
                fields.put("cut", event.cut());
                fields.put("answer", event.answer());
                fields.put("status", event.status());
                fields.put("typed", event.typed());
                fields.put("pieces", event.pieces());
            }
            case Wanted event -> {
                fields.put("want", token(event.want()));
                fields.put("target", event.target());
            }
            case Planted event -> {
                fields.put("place", event.place());
                fields.put("key", event.key());
            }
            case Upload event -> {
                fields.put("way", token(event.way()));
                fields.put("name", event.name());
                fields.put("bytes", event.bytes());
                fields.put("sha256", event.sha256());
                fields.put("whole", event.whole());
            }
            case Ended event -> {
                fields.put("why", token(event.why()));
                fields.put("lines", event.lines());
                fields.put("seconds", event.seconds());
            }
        }
        return fields;
    }

    /**
     * @return the event of that kind, null for a kind this build does not know
     * @throws IllegalArgumentException when a field is missing or none of what it may be
     */
    static @Nullable TrapEvent read(@NonNull String kind, @NonNull Map<?, ?> fields) {
        return switch (kind) {
            case "password" -> new Password(text(fields, "name"), text(fields, "password"), flag(fields, "accepted"));
            case "key" -> new Key(text(fields, "name"), text(fields, "type"), text(fields, "fingerprint"),
                text(fields, "key"));
            case "signed_in" -> new SignedIn(text(fields, "name"), text(fields, "client"));
            case "turned_away" -> new TurnedAway(member(Limit.class, fields, "limit"));
            case "line" -> new Line(text(fields, "text"), flag(fields, "cut"), text(fields, "answer"),
                (int) number(fields, "status"), number(fields, "typed"), (int) number(fields, "pieces"));
            case "wanted" -> new Wanted(member(Want.class, fields, "want"), text(fields, "target"));
            case "planted" -> new Planted(text(fields, "place"), text(fields, "key"));
            case "upload" -> new Upload(member(Way.class, fields, "way"), text(fields, "name"),
                number(fields, "bytes"), text(fields, "sha256"), flag(fields, "whole"));
            case "ended" -> new Ended(member(End.class, fields, "why"), (int) number(fields, "lines"),
                number(fields, "seconds"));
            default -> null;
        };
    }

    /** @return the text of a field that must be there */
    static @NonNull String text(@NonNull Map<?, ?> fields, @NonNull String name) {
        if (fields.get(name) instanceof String text) {
            return text;
        }
        throw new IllegalArgumentException("no text " + name);
    }

    /** @return the whole number of a field that must be there */
    static long number(@NonNull Map<?, ?> fields, @NonNull String name) {
        if (fields.get(name) instanceof Number number) {
            return number.longValue();
        }
        throw new IllegalArgumentException("no number " + name);
    }

    private static boolean flag(@NonNull Map<?, ?> fields, @NonNull String name) {
        if (fields.get(name) instanceof Boolean flag) {
            return flag;
        }
        throw new IllegalArgumentException("no yes or no " + name);
    }

    private static @NonNull String token(@NonNull Enum<?> member) {
        return BlastString.lower(member.name());
    }

    private static <E extends Enum<E>> @NonNull E member(@NonNull Class<E> type, @NonNull Map<?, ?> fields,
                                                         @NonNull String name) {
        String token = text(fields, name);
        for (E member : type.getEnumConstants()) {
            if (token(member).equals(token)) {
                return member;
            }
        }
        throw new IllegalArgumentException("unknown " + name);
    }
}
