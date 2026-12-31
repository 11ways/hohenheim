package be.elevenways.hohenheim.server.backup.computers;

import be.elevenways.hohenheim.instance.ComputerScope;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.files.HohenheimSftp;
import be.elevenways.protoblast.common.http.DefaultPorts;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.sftp.server.SftpHostKeys;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the line of a place's page runs on a computer: the one program ({@code computer-backups/hohenheim-backup.sh})
 * and the settings of that place, put in a script a shell reads whole before it does anything.
 *
 * AIDEV-NOTE: every value stands in single quotes, and each serving ends its parts with a word of its own: a name or a
 * folder somebody typed can neither end its quotes nor its part, whatever it holds.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ComputerScript {

    /** When a computer that is on makes its backup, by its own clock. */
    static final LocalTime DAILY_AT = LocalTime.of(12, 30);

    private static final String PROGRAM = read();

    /** The sentences the program says, by the names it says them under: the program is the one list of them. */
    private static final Pattern SENTENCE = Pattern.compile("\\$SAY_([A-Z_]+)");

    /** Stands for what the program fills in, until every other % of the sentence is written so that printf keeps it. */
    private static final String FILLED_IN = "\u0001";

    private ComputerScript() {
    }

    /**
     * @param claim   what the computer hands its key over with
     * @param panel   where Hohenheim is known
     * @param begun   whether the place holds backups already, so its passphrase is asked instead of made
     * @param onlyFiles whether it only gets files back, beside whatever the computer has of its own
     * @param locales the language of whoever made the line
     */
    static @NonNull String of(@NonNull Row place, @NonNull String claim, @NonNull String panel, boolean begun,
                              boolean onlyFiles, @NonNull LocaleChain locales) {
        Map<String, Object> settings = InstanceModel.settingsOf(place);
        URI address = URI.create(panel);
        boolean https = "https".equals(address.getScheme());
        String direct = HohenheimSftp.computersReach();
        int colon = direct == null ? -1 : direct.lastIndexOf(':');

        Map<String, String> values = new LinkedHashMap<>();
        values.put("PLACE", place.get(InstanceModel.ID) + " " + panel);
        values.put("NAME", InstanceModel.nameOf(place));
        values.put("PANEL", panel);
        values.put("CLAIM", claim);
        values.put("BEGUN", begun ? "1" : "0");
        values.put("ONLY_FILES", onlyFiles ? "1" : "0");
        values.put("DIRECT_HOST", direct == null ? "" : direct.substring(0, colon));
        values.put("DIRECT_PORT", direct == null ? "" : direct.substring(colon + 1));
        values.put("HTTPS_HOST", https ? address.getHost() : "");
        values.put("HTTPS_PORT", https ? String.valueOf(DefaultPorts.effective(address.getScheme(), address.getPort()))
            : "");
        values.put("HOST_KEY", Objects.requireNonNull(SftpHostKeys.publicKey(), "the port computers come in by is open"));
        values.put("SCOPE", ComputerBackupsKind.scope(settings).token());
        values.put("FOLDERS", ComputerBackupsKind.scope(settings) == ComputerScope.FOLDERS
            ? String.join("\n", ComputerBackupsKind.folders(settings)) : "");
        values.put("DAILY_AT", String.valueOf(DAILY_AT.toSecondOfDay()));
        for (String sentence : sentences()) {
            values.put("SAY_" + sentence, sentence(sentence, locales));
        }
        StringBuilder lines = new StringBuilder();
        values.forEach((name, value) -> lines.append(name).append('=').append(quoted(value)).append('\n'));

        String name = onlyFiles ? "hohenheim-files" : "hohenheim-backup";
        String end = "END_" + SecureTokens.randomHex(16);
        return """
            #!/bin/sh
            # Connects this computer to its place for backups at Hohenheim. The program that does it is below.
            main() {
                umask 077
                if ! (: </dev/tty) 2>/dev/null; then
                    echo %s >&2
                    exit 1
                fi
                dir=$(mktemp -d "${TMPDIR:-/tmp}/hohenheim-connect.XXXXXX") || exit 1
                trap 'rm -rf "$dir"' EXIT
                trap 'exit 130' INT TERM HUP
                cat >"$dir/%s" <<'%s'
            %s%s
                cat >"$dir/settings" <<'%s'
            %s%s
                sh "$dir/%s" setup "$dir/settings" </dev/tty
            }
            main
            """.formatted(quoted(words("no_terminal").resolve(locales, Zenit.getMessageResolver())), name, end, PROGRAM,
                end, end, lines, end, name);
    }

    /** @return a script that says why the line does nothing, and does nothing */
    static @NonNull String refusal(@NonNull Microcopy why, @NonNull LocaleChain locales) {
        return "echo " + quoted(why.resolve(locales, Zenit.getMessageResolver())) + " >&2\nexit 1\n";
    }

    private static @NonNull TreeSet<String> sentences() {
        TreeSet<String> names = new TreeSet<>();
        Matcher said = SENTENCE.matcher(PROGRAM);
        while (said.find()) {
            names.add(said.group(1));
        }
        return names;
    }

    /** @return the sentence as a format of printf, its {@code first} and {@code second} filled in by the program */
    private static @NonNull String sentence(@NonNull String name, @NonNull LocaleChain locales) {
        return words(name.toLowerCase(Locale.ROOT)).withArg("first", FILLED_IN).withArg("second", FILLED_IN)
            .resolve(locales, Zenit.getMessageResolver()).replace("\\", "\\\\").replace("%", "%%")
            .replace(FILLED_IN, "%s");
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return ComputerBackups.words("script_" + key);
    }

    private static @NonNull String quoted(@Nullable String value) {
        return "'" + (value == null ? "" : value.replace("\0", "").replace("\r", "").replace("'", "'\\''")) + "'";
    }

    private static @NonNull String read() {
        try (InputStream file = ComputerScript.class.getResourceAsStream("/computer-backups/hohenheim-backup.sh")) {
            return new String(Objects.requireNonNull(file, "the program for computers is packaged").readAllBytes(),
                StandardCharsets.UTF_8);
        } catch (IOException unread) {
            throw new UncheckedIOException(unread);
        }
    }
}
