package be.elevenways.hohenheim.server.security;

import be.elevenways.protoblast.common.net.IpRanges;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One whole edition of Spamhaus's DROP list: networks taken over or run by criminals, IPv4 and IPv6.
 *
 * AIDEV-NOTE: whole or nothing. Each file ends in a line that says how many records it has, so a download cut short is
 * seen, and a file with fewer than {@link Family#least} is no list. The answers are kept as they came, since Spamhaus
 * asks that "the date and (c) text should remain with the file and data".
 *
 * @param text        as it is kept: when it was taken, then the IPv4 file and the IPv6 file
 * @param takenAt     when Spamhaus gave it
 * @param publishedAt when Spamhaus made the IPv4 file, which changes every few days; the IPv6 one may stand for weeks
 * @param copyright   Spamhaus's own line of credit
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
record DropList(@NonNull String text, @NonNull Instant takenAt, @NonNull Instant publishedAt,
                @NonNull String copyright, @NonNull List<Listed> networks) {

    /** One network of the list and the record in which Spamhaus says why. */
    record Listed(IpRanges.@NonNull Range range, @NonNull String record) {

        @NonNull String cidr() {
            return IpLiterals.cidr(this.range);
        }
    }

    /**
     * The two files of the list.
     *
     * @param bytes  how long its addresses are
     * @param least  how few networks make a list; it had 1,768 and 91 on 2026-12-28
     * @param widest the shortest prefix taken for a network; the widest listed then were a /12 and a /29
     */
    enum Family {
        V4("https://www.spamhaus.org/drop/drop_v4.json", 4, 500, 8),
        V6("https://www.spamhaus.org/drop/drop_v6.json", 16, 20, 19);

        final String url;
        final int bytes;
        private final int least;
        private final int widest;

        Family(@NonNull String url, int bytes, int least, int widest) {
            this.url = url;
            this.bytes = bytes;
            this.least = least;
            this.widest = widest;
        }
    }

    private static final String TAKEN = "# taken ";
    private static final Pattern NETWORK = Pattern.compile("\"cidr\"\\s*:\\s*\"([0-9A-Fa-f:.]+)/([0-9]{1,3})\"");
    private static final Pattern RECORD = Pattern.compile("\"sblid\"\\s*:\\s*\"([A-Za-z0-9]{1,32})\"");
    private static final Pattern LAST = Pattern.compile("\"type\"\\s*:\\s*\"metadata\"");
    private static final Pattern MADE = Pattern.compile("\"timestamp\"\\s*:\\s*([0-9]{1,12})");
    private static final Pattern RECORDS = Pattern.compile("\"records\"\\s*:\\s*([0-9]{1,9})");
    private static final Pattern COPYRIGHT = Pattern.compile("\"copyright\"\\s*:\\s*\"([^\"\\\\]{1,200})\"");

    /** One file as read. */
    private record Read(@NonNull List<Listed> networks, @NonNull Instant made, @NonNull String copyright) {
    }

    /** @throws IOException when the two answers are no whole list, saying what is missing */
    static @NonNull DropList of(@NonNull String v4, @NonNull String v6, @NonNull Instant takenAt) throws IOException {
        Read four = read(Family.V4, v4);
        Read six = read(Family.V6, v6);
        List<Listed> networks = new ArrayList<>(four.networks());
        networks.addAll(six.networks());
        return new DropList(TAKEN + takenAt + "\n" + v4.strip() + "\n" + v6.strip() + "\n", takenAt, four.made(),
            four.copyright(), List.copyOf(networks));
    }

    /** @return the list a kept text holds, null for one that is not whole */
    static @Nullable DropList kept(@NonNull String text) {
        int head = text.indexOf('\n');
        Matcher last = LAST.matcher(text);
        int cut = last.find() ? text.indexOf('\n', last.end()) : -1;
        if (!text.startsWith(TAKEN) || cut < 0) {
            return null;
        }
        try {
            return of(text.substring(head + 1, cut), text.substring(cut + 1),
                Instant.parse(text.substring(TAKEN.length(), head)));
        } catch (IOException | DateTimeException notWhole) {
            return null;
        }
    }

    /** @throws IOException when this list is older than the one in use, or has under half its networks of a family */
    void requireFollows(@NonNull DropList before) throws IOException {
        if (this.publishedAt.isBefore(before.publishedAt())) {
            throw new IOException("the answer is the list of " + this.publishedAt + ", older than the one in use");
        }
        for (Family family : Family.values()) {
            long now = this.countOf(family);
            long had = before.countOf(family);
            if (now * 2 < had) {
                throw new IOException(family.url + " names " + now + " networks where it named " + had);
            }
        }
    }

    long countOf(@NonNull Family family) {
        return this.networks.stream().filter(listed -> listed.range().network().length == family.bytes).count();
    }

    private static @NonNull Read read(@NonNull Family family, @NonNull String answer) throws IOException {
        List<Listed> networks = new ArrayList<>();
        String last = null;
        for (String raw : answer.split("\n")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (last != null) {
                throw new IOException(family.url + " goes on after its last line");
            }
            if (LAST.matcher(line).find()) {
                last = line;
            } else {
                networks.add(network(family, line));
            }
        }
        if (last == null) {
            throw new IOException(family.url + " answered no whole list: its last line is missing");
        }
        int records = Integer.parseInt(required(RECORDS, last, family));
        if (records != networks.size() || records < family.least) {
            throw new IOException(family.url + " says it names " + records + " networks and names " + networks.size()
                + "; under " + family.least + " is no list");
        }
        return new Read(networks, Instant.ofEpochSecond(Long.parseLong(required(MADE, last, family))),
            required(COPYRIGHT, last, family));
    }

    private static @NonNull Listed network(@NonNull Family family, @NonNull String line) throws IOException {
        Matcher network = NETWORK.matcher(line);
        Matcher record = RECORD.matcher(line);
        IpRanges.Range range = network.find() ? IpLiterals.entryRange(network.group(1) + "/" + network.group(2)) : null;
        if (range == null || range.network().length != family.bytes || range.prefixLength() < family.widest) {
            throw new IOException(family.url + " has a line that names no network of its kind: "
                + line.substring(0, Math.min(line.length(), 80)));
        }
        // From its first address on, whatever address the line spells it with.
        return new Listed(new IpRanges.Range(range.first(), range.prefixLength()),
            record.find() ? record.group(1) : "");
    }

    private static @NonNull String required(@NonNull Pattern pattern, @NonNull String last, @NonNull Family family)
            throws IOException {
        Matcher found = pattern.matcher(last);
        if (!found.find()) {
            throw new IOException(family.url + " answered a last line this server does not understand");
        }
        return found.group(1);
    }
}
