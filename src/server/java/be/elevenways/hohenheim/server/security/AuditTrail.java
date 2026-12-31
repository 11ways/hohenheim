package be.elevenways.hohenheim.server.security;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads what the kernel's audit wrote: records in, what happened in a sign-in out. It knows the grammar and nothing
 * else: no file, no store, no secret.
 *
 * AIDEV-NOTE: one happening is several records with one serial number, and those of two happen to stand between each
 * other on a machine with more than one processor. One is whole at its closing record (EOE), or once {@link #MOST_OPEN}
 * later ones began, or when {@link #flush} is asked.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class AuditTrail {

    /** The keys of the rules (the helper's ssh_recording_rules, bound by PrivilegedHelperDriftTest). */
    static final String RUN = "hohenheim-run";
    static final String WAY_IN = "hohenheim-in";
    static final String STARTS = "hohenheim-starts";

    private static final int MOST_OPEN = 256;

    /** What happened; {@code session} is the kernel's number of the sign-in. */
    sealed interface Happening {

        long session();

        @NonNull Instant at();
    }

    /** A login uid was given: what runs before {@link Opened} is the program that lets in, not who comes in. */
    record Entering(long session, @NonNull Instant at, long process) implements Happening { }

    /** sshd let somebody in. */
    record Opened(long session, @NonNull Instant at, long process, @NonNull String account, @NonNull String address)
        implements Happening { }

    /** sshd saw them leave; what they left running goes on. */
    record Closed(long session, @NonNull Instant at) implements Happening { }

    /** @param user the account's number it ran as */
    record Started(long session, @NonNull Instant at, long user, @NonNull List<String> arguments) implements Happening { }

    /** @param key which rule watches the file */
    record Changed(long session, @NonNull Instant at, long user, @NonNull String path, @NonNull String key)
        implements Happening { }

    /** The audit itself was told something else, from within a sign-in. */
    record Switched(long session, @NonNull Instant at) implements Happening { }

    private static final Pattern RECORD = Pattern.compile(
        "(?:node=\\S+ )?type=(\\w+) msg=audit\\((\\d{1,12})\\.(\\d{1,3}):(\\d{1,18})\\): ?(.*)");
    private static final Pattern FIELD = Pattern.compile("([\\w-]+(?:\\[\\d+\\])?)=(\"[^\"]*\"|[^\\s\"']+)");
    private static final Pattern PIECE = Pattern.compile("a(\\d+)(?:\\[(\\d+)\\])?");
    private static final Pattern SSHD = Pattern.compile("/usr/(?:s?bin|lib(?:exec)?/(?:open)?ssh)/sshd(?:-session)?");

    /** The kernel's word for no sign-in at all. */
    static final long NO_SESSION = 4_294_967_295L;

    private record Open(@NonNull Instant at, @NonNull List<Map<String, String>> records) { }

    private final Map<Long, Open> open = new LinkedHashMap<>();

    /** @return what this line made whole, in order */
    @NonNull List<Happening> read(@NonNull String line) {
        Matcher record = RECORD.matcher(line);
        if (!record.matches()) {
            return List.of();
        }
        long serial = Long.parseLong(record.group(4));
        String type = record.group(1);
        List<Happening> whole = new ArrayList<>();
        if (type.equals("EOE")) {
            finish(this.open.remove(serial), whole);
            return whole;
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("type", type);
        Matcher field = FIELD.matcher(record.group(5).replace("msg='", " "));
        while (field.find()) {
            fields.putIfAbsent(field.group(1), field.group(2));
        }
        Instant at = Instant.ofEpochSecond(Long.parseLong(record.group(2)), Long.parseLong(record.group(3)) * 1_000_000L);
        this.open.computeIfAbsent(serial, each -> new Open(at, new ArrayList<>())).records().add(fields);
        if (!type.equals("SYSCALL") && !type.equals("EXECVE") && !type.equals("PATH") && !type.equals("CWD")
                && this.open.get(serial).records().size() == 1) {
            finish(this.open.remove(serial), whole);
        }
        while (this.open.size() > MOST_OPEN) {
            finish(this.open.remove(this.open.keySet().iterator().next()), whole);
        }
        return whole;
    }

    /** @return what is still open, as far as it was said */
    @NonNull List<Happening> flush() {
        List<Happening> rest = new ArrayList<>();
        this.open.values().forEach(each -> finish(each, rest));
        this.open.clear();
        return rest;
    }

    private static void finish(@Nullable Open open, @NonNull List<Happening> into) {
        if (open == null) {
            return;
        }
        Map<String, String> first = open.records().getFirst();
        long session = number(first.get("ses"));
        if (session < 0 || session == NO_SESSION) {
            return;
        }
        switch (first.getOrDefault("type", "")) {
            case "LOGIN" -> into.add(new Entering(session, open.at(), number(first.get("pid"))));
            case "USER_START", "USER_END" -> {
                if (!SSHD.matcher(text(first.get("exe"))).matches() || !text(first.get("res")).startsWith("success")) {
                    return;
                }
                into.add(first.get("type").equals("USER_END") ? new Closed(session, open.at())
                    : new Opened(session, open.at(), number(first.get("pid")), text(first.get("acct")),
                        first.getOrDefault("addr", "").replace("?", "")));
            }
            case "CONFIG_CHANGE" -> into.add(new Switched(session, open.at()));
            case "SYSCALL" -> call(first, session, open, into);
            default -> {
            }
        }
    }

    private static void call(@NonNull Map<String, String> call, long session, @NonNull Open open,
                             @NonNull List<Happening> into) {
        if (!"yes".equals(call.get("success"))) {
            return;
        }
        String key = text(call.get("key"));
        long user = number(call.get("uid"));
        if (key.equals(RUN)) {
            List<String> arguments = arguments(open.records());
            into.add(new Started(session, open.at(), user, arguments.isEmpty() ? List.of(text(call.get("exe"))) : arguments));
            return;
        }
        if (!key.equals(WAY_IN) && !key.equals(STARTS)) {
            return;
        }
        String folder = open.records().stream().filter(each -> "CWD".equals(each.get("type")))
            .map(each -> text(each.get("cwd"))).findFirst().orElse("");
        // The last one that is no folder around it: a file put in the place of another is named by where it lands.
        String path = open.records().stream().filter(each -> "PATH".equals(each.get("type"))
            && !"PARENT".equals(each.get("nametype"))).map(each -> text(each.get("name")))
            .filter(name -> !name.isEmpty()).reduce((one, other) -> other).orElse("");
        if (!path.isEmpty()) {
            into.add(new Changed(session, open.at(), user, path.startsWith("/") ? path : folder + "/" + path, key));
        }
    }

    /** A long argument comes in pieces, {@code a1[0]=... a1[1]=...}, over several records. */
    private static @NonNull List<String> arguments(@NonNull List<Map<String, String>> records) {
        Map<Integer, Map<Integer, String>> pieces = new TreeMap<>();
        for (Map<String, String> each : records) {
            if ("EXECVE".equals(each.get("type"))) {
                each.forEach((name, value) -> {
                    Matcher piece = PIECE.matcher(name);
                    if (piece.matches()) {
                        pieces.computeIfAbsent(Integer.parseInt(piece.group(1)), argument -> new TreeMap<>())
                            .put(piece.group(2) == null ? 0 : Integer.parseInt(piece.group(2)), value);
                    }
                });
            }
        }
        return pieces.values().stream().map(AuditTrail::joined).toList();
    }

    private static @NonNull String joined(@NonNull Map<Integer, String> pieces) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        pieces.values().forEach(piece -> bytes.writeBytes(bytes(piece)));
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static @NonNull String text(@Nullable String value) {
        return value == null || value.equals("(null)") ? "" : new String(bytes(value), StandardCharsets.UTF_8);
    }

    /** The kernel quotes a plain word and writes any other as the hexadecimal digits of its bytes. */
    private static byte @NonNull [] bytes(@NonNull String value) {
        if (value.startsWith("\"")) {
            return value.substring(1, Math.max(1, value.length() - 1)).getBytes(StandardCharsets.UTF_8);
        }
        if (value.length() % 2 != 0 || !value.chars().allMatch(each -> Character.digit(each, 16) >= 0)) {
            return value.getBytes(StandardCharsets.UTF_8);
        }
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(value.substring(2 * i, 2 * i + 2), 16);
        }
        return bytes;
    }

    private static long number(@Nullable String value) {
        try {
            return value == null ? -1 : Long.parseLong(value);
        } catch (NumberFormatException unreadable) {
            return -1;
        }
    }
}
