package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.server.host.ServerProgram.InstallerStep;
import be.elevenways.hohenheim.test.host.HostFixtures;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The programs a server needs are declared once, in {@link ServerPrograms}: this binds the installer's package lists,
 * docs/deploy-native.md's table and every command the privileged helper and the heartbeat's read run to it.
 *
 * AIDEV-NOTE: a program the Java side runs from an argv names it through its declared constant, so an undeclared one
 * does not compile; the shell texts are text, so they are read here as a shell reads them: every word in a command's
 * place, through sudo, timeout and {@code sh -c}, never a pattern over string literals.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ServerProgramsDriftTest {

    private static final Path DOCS = Path.of("docs/deploy-native.md");

    /** A conditional step's deciding line: {@code [ "$X_MISSING" = "no" ] || TO_INSTALL="... $(step_packages x)"}. */
    private static final Pattern TO_INSTALL = Pattern.compile("(?m)^\\[ \"\\$([A-Z]+)_MISSING\" = \"no\" ] \\|\\|"
        + " TO_INSTALL=\"\\$TO_INSTALL \\$\\(step_packages ([a-z]+)\\)\"$");

    /** An apt install line, its packages as written: literal names, a step's or a command's package of the table. */
    private static final Pattern APT_INSTALL = Pattern.compile("(?m)^\\s*run apt-get install -y -qq (.+)$");

    /** The installer's one table of programs: {@code PROGRAM_PACKAGES="<step>:<package>:<command> ..."}. */
    private static final Pattern TABLE = Pattern.compile("(?ms)^PROGRAM_PACKAGES=\"\\n(.*?)\\n\"$");

    /** A read of the installer's table inside an apt line: {@code $(step_packages x)} or {@code "$(package_of c)"}. */
    private static final Pattern TABLE_READ = Pattern.compile(
        "\"?\\$\\((step_packages|package_of) ([a-z0-9._-]+)\\)\"?");

    /** A row of the docs' program table: program, package, step, where it runs. */
    private static final Pattern DOC_ROW = Pattern.compile(
        "(?m)^\\| `([^`]+)` \\| `([^`]+)` \\| ([a-z ]+) \\| ([a-z ]+) \\| [^|]+ \\|$");

    @Test
    void theInstallerTheDocsAndTheShellTextsNameOnlyDeclaredPrograms() throws Exception {
        String script = Files.readString(HostFixtures.INSTALLER);

        // 1. The installer's one table names every program of a step it installs, by its package and step, and
        //    nothing else; the helper's programs-install arm reads that same table, written into it at install.
        Matcher table = TABLE.matcher(script);
        assertThat(table.find()).as("step 1: the installer declares its table of programs").isTrue();
        Set<String> tabled = new TreeSet<>();
        Set<String> tablePackages = new TreeSet<>();
        Set<String> basePackages = new TreeSet<>();
        for (String entry : table.group(1).trim().split("\\s+")) {
            String[] parts = entry.split(":");
            assertThat(parts).as("step 1: the entry %s is <step>:<package>:<command>", entry).hasSize(3);
            ServerProgram program = ServerPrograms.byCommand(parts[2]);
            assertThat(program).as("step 1: the entry %s names a declared program", entry).isNotNull();
            assertThat(stepToken(program.installedBy()) + " " + program.debianPackage())
                .as("step 1: the entry %s is its program's step and package", entry)
                .isEqualTo(parts[0] + " " + parts[1]);
            assertThat(program.installedBy().installs()).as("step 1: %s is of a step the installer installs", entry)
                .isTrue();
            assertThat(tabled.add(parts[2])).as("step 1: %s is in the table once", parts[2]).isTrue();
            tablePackages.add(parts[1]);
            if (program.installedBy() == InstallerStep.BASE) {
                basePackages.add(parts[1]);
            }
        }
        Set<String> installable = new TreeSet<>();
        for (ServerProgram program : ServerPrograms.REGISTRY) {
            if (program.installedBy().installs()) {
                installable.add(program.command());
            }
        }
        assertThat(tabled).as("step 1: the table holds every program of a step the installer installs")
            .isEqualTo(installable);
        assertThat(HostFixtures.helperText()).as("step 1: the helper's arm reads the table written into it")
            .contains("\nPROGRAM_PACKAGES='@PROGRAM_PACKAGES@'\n");
        assertThat(script).as("step 1: and the installer writes its own table there")
            .contains("\nHELPER_BODY=\"${HELPER_BODY//@PROGRAM_PACKAGES@/$PROGRAM_PACKAGES}\"\n");

        // 2. Each conditional step is decided by its own line, from the table's packages of that step, and every
        //    package of every step is installed by an apt line reading the table; no apt line names a package of the
        //    table itself (no second list of packages).
        Map<String, String> decided = new TreeMap<>();
        Matcher lines = TO_INSTALL.matcher(script);
        while (lines.find()) {
            decided.put(lines.group(1), lines.group(2));
        }
        Set<String> installed = new TreeSet<>();
        Set<String> literal = new TreeSet<>();
        Matcher apt = APT_INSTALL.matcher(script);
        while (apt.find()) {
            // A read of the table is one shell word, its space included: taken out whole before the rest is split.
            Matcher read = TABLE_READ.matcher(apt.group(1));
            while (read.find()) {
                if ("step_packages".equals(read.group(1))) {
                    installed.addAll(packagesOf(InstallerStep.valueOf(read.group(2).toUpperCase(Locale.ROOT))));
                } else {
                    installed.add(Objects.requireNonNull(ServerPrograms.byCommand(read.group(2)),
                        read.group(2)).debianPackage());
                }
            }
            for (String word : TABLE_READ.matcher(apt.group(1)).replaceAll(" ").trim().split(" +")) {
                if (!word.isEmpty() && !word.startsWith("$")) {
                    literal.add(word);
                }
            }
        }
        assertThat(script).as("step 2: the base step installs what it found missing")
            .contains("run apt-get install -y -qq $BASE_MISSING\n");
        Map<String, String> declaredSteps = new TreeMap<>();
        for (InstallerStep step : InstallerStep.values()) {
            if (step.flag() == null) {
                continue;
            }
            declaredSteps.put(step.flag(), stepToken(step));
            assertThat(installed).as("step 2: an apt line installs every package of %s", step)
                .containsAll(packagesOf(step));
        }
        assertThat(decided).as("step 2: every conditional step is decided by its own packages of the table")
            .isEqualTo(declaredSteps);
        assertThat(literal).as("step 2: no apt line spells a package of the table").doesNotContainAnyElementsOf(
            tablePackages);

        // 3. A package that comes with its storage, its access or Debian is never installed, and the ZFS place without
        //    its tools is refused naming the package.
        for (InstallerStep step : InstallerStep.values()) {
            if (step.installs()) {
                continue;
            }
            for (String debianPackage : packagesOf(step)) {
                assertThat(literal).as("step 3: %s is never installed", debianPackage).doesNotContain(debianPackage);
                assertThat(tablePackages).as("step 3: %s is in no step of the table", debianPackage)
                    .doesNotContain(debianPackage);
            }
        }
        assertThat(script).as("step 3: a ZFS place without its tools is refused naming them")
            .contains("Install " + ServerPrograms.ZFS.debianPackage());

        // 4. The docs' table lists exactly the programs a server is asked for, each with its package, step and
        //    machine, and their base step names every base package.
        String docs = Files.readString(DOCS);
        Set<String> documented = new TreeSet<>();
        Matcher rows = DOC_ROW.matcher(docs);
        while (rows.find()) {
            documented.add(rows.group(1) + " " + rows.group(2) + " " + rows.group(3) + " " + rows.group(4));
        }
        Set<String> declared = new TreeSet<>();
        for (ServerProgram program : ServerPrograms.REGISTRY) {
            if (program.installedBy().checked()) {
                declared.add(program.command() + " " + program.debianPackage() + " "
                    + program.installedBy().name().toLowerCase(Locale.ROOT).replace('_', ' ') + " "
                    + (program.runsOn() == ServerProgram.RunsOn.CONTROLLER ? "controller" : "every server"));
            }
        }
        assertThat(documented).as("step 4: the docs list the declared programs").isEqualTo(declared);
        String baseStep = docs.substring(docs.indexOf("2. **Base packages**"), docs.indexOf("3. **Java"));
        for (String debianPackage : basePackages) {
            assertThat(baseStep).as("step 4: the docs' base step names %s", debianPackage)
                .contains(debianPackage);
        }

        // 5. Every program a server is asked for is run by something configured there, and every use runs only
        //    declared programs.
        Set<String> used = new HashSet<>();
        for (ProgramUse use : ProgramUses.REGISTRY) {
            for (ServerProgram program : use.programs()) {
                assertThat(ServerPrograms.REGISTRY.get(program.id())).as("step 5: %s runs a declared %s", use.id(),
                    program.command()).isSameAs(program);
                used.add(program.command());
            }
        }
        for (ServerProgram program : ServerPrograms.REGISTRY) {
            if (program.installedBy().checked()) {
                assertThat(used).as("step 5: something needs %s", program.command()).contains(program.command());
            }
        }

        // 6. Every command the privileged helper and the heartbeat's read run, on a root shell and on one going
        //    through the helper, is declared; the audit sees the programs it must (a reader that missed them would
        //    pass anything).
        List<String> scripts = new ArrayList<>();
        HostShell root = (text, timeout) -> {
            scripts.add(text);
            return new HostShell.Result(1, "");
        };
        HostShell unprivileged = new HostShell() {
            @Override
            public @NonNull Result run(@NonNull String text, long timeoutSeconds) {
                scripts.add(text);
                return new Result(1, "");
            }

            @Override
            public boolean elevated() {
                return false;
            }
        };
        List<ServerProgram> asked = new ArrayList<>();
        for (ServerProgram program : ServerPrograms.REGISTRY) {
            if (program.installedBy().checked()) {
                asked.add(program);
            }
        }
        HostStorage.read(root, asked);
        HostStorage.read(unprivileged, asked);
        Set<String> run = new TreeSet<>();
        ShellWords.commands(HostFixtures.helperText(), run);
        for (String text : scripts) {
            ShellWords.commands(text, run);
        }
        run.remove(PrivilegedHelper.PATH);
        Set<String> undeclared = new TreeSet<>();
        for (String command : run) {
            if (ServerPrograms.byCommand(command) == null) {
                undeclared.add(command);
            }
        }
        assertThat(undeclared).as("step 6: every command they run is declared").isEmpty();
        assertThat(run).as("step 6: the audit reads the helper's, the drives' and the pools' programs")
            .contains("btrfs", "xfs_quota", "zfs", "nft", "smartctl", "zpool", "lsblk", "sudo", "timeout", "sh",
                "mdadm", "lvcreate");
    }

    /** @return the packages of the programs of one installer step */
    private static @NonNull Set<String> packagesOf(@NonNull InstallerStep step) {
        Set<String> packages = new TreeSet<>();
        for (ServerProgram program : ServerPrograms.REGISTRY) {
            if (program.installedBy() == step) {
                packages.add(program.debianPackage());
            }
        }
        return packages;
    }

    /** @return the word the installer's table names a step by */
    private static @NonNull String stepToken(@NonNull InstallerStep step) {
        return step.name().toLowerCase(Locale.ROOT);
    }

    /**
     * The words a POSIX shell text runs as commands, as a shell finds them: after every separator, past assignments,
     * reserved words, case patterns and redirections, through {@code sudo}, {@code timeout} and {@code sh -c}, and
     * inside every command substitution; builtins, the text's own functions and words a variable spells are left out.
     */
    private static final class ShellWords {

        private static final Set<String> BUILTINS = Set.of("echo", "printf", "cd", "exit", "return", "local", "shift",
            "set", "shopt", "export", "read", "true", "false", ":", ".", "source", "exec", "test", "[", "[[", "wait",
            "trap", "unset", "eval", "declare", "readonly", "let", "type", "hash", "ulimit", "umask", "getopts",
            "break", "continue", "pwd", "mapfile", "kill");

        private static final Set<String> RESERVED = Set.of("if", "then", "else", "elif", "fi", "do", "done", "while",
            "until", "{", "}", "!", "function", "esac", "time");

        private static final List<String> OPERATORS = List.of("&&", "||", ";;", "<<<", ">>", "2>&1", ">&", "<", ">",
            "|", ";", "&", "(", ")", "\n");

        private static final Set<String> REDIRECTS = Set.of("<<<", ">>", ">&", "<", ">");

        /** What marks the bounds of a single-quoted and of a double-quoted part of a word. */
        private static final char SINGLE = '\u0001';

        private static final char DOUBLE = '\u0002';

        /**
         * A here-document: its body is its command's input (the helper's walk is a perl program), never commands of
         * the text, so it is read up to its delimiter as input from nowhere.
         */
        private static final Pattern HEREDOC = Pattern.compile("<<-?[ \\t]*(['\"]?)([A-Za-z_][A-Za-z0-9_]*)\\1"
            + "([^\\n]*)\\n(?s:.*?)\\n[ \\t]*\\2[ \\t]*(?=\\n|$)");

        private ShellWords() {
        }

        /** One token: a word, an operator or a redirection. */
        private record Token(char kind, @NonNull String value) {
        }

        static void commands(@NonNull String text, @NonNull Set<String> out) {
            commands(HEREDOC.matcher(text).replaceAll("< /dev/null$3"), out, new HashSet<>());
        }

        private static void commands(@NonNull String text, @NonNull Set<String> out, @NonNull Set<String> functions) {
            List<String> substituted = new ArrayList<>();
            List<Token> tokens = lex(text, substituted);
            List<List<String>> segments = new ArrayList<>();
            List<String> segment = new ArrayList<>();
            boolean pattern = false;
            boolean redirected = false;
            boolean array = false;
            boolean test = false;
            for (Token token : tokens) {
                if (token.kind() == 'r') {
                    redirected = true;
                    continue;
                }
                if (redirected && token.kind() == 'w') {
                    redirected = false;
                    continue;
                }
                redirected = false;
                if (array) {
                    array = !(token.kind() == 'o' && token.value().equals(")"));
                    continue;
                }
                // A test's own words ([[ "$own" =~ ^(a)$ ]]) run nothing, whatever brackets its pattern holds.
                if (test) {
                    test = !(token.kind() == 'w' && token.value().equals("]]"));
                    continue;
                }
                if (token.kind() == 'w' && token.value().equals("[[")) {
                    test = true;
                    continue;
                }
                if (pattern) {
                    pattern = !(token.kind() == 'w' && token.value().equals("esac")
                        || token.kind() == 'o' && token.value().equals(")"));
                    continue;
                }
                // A case after the reserved words opening its segment (do case "$k" in) opens its patterns too.
                int reserved = leadingReserved(segment);
                if (token.kind() == 'w' && token.value().equals("in") && segment.size() - reserved == 2
                        && segment.get(reserved).equals("case")) {
                    segment = new ArrayList<>();
                    pattern = true;
                    continue;
                }
                if (token.kind() == 'o') {
                    // A word after the reserved ones opening the segment (do groups+=( ... )) is what it defines.
                    List<String> words = segment.subList(leadingReserved(segment), segment.size());
                    // An array among the words of its command (local wanted=() entry): the command goes on after it.
                    if (token.value().equals("(") && words.size() > 1 && words.getLast().endsWith("=")) {
                        array = true;
                        continue;
                    }
                    if (token.value().equals("(") && words.size() == 1) {
                        if (words.getFirst().endsWith("=")) {
                            array = true;
                        } else {
                            functions.add(words.getFirst());
                        }
                        segment = new ArrayList<>();
                        continue;
                    }
                    segments.add(segment);
                    segment = new ArrayList<>();
                    pattern = token.value().equals(";;");
                    continue;
                }
                segment.add(token.value());
            }
            segments.add(segment);
            for (List<String> each : segments) {
                command(each, out, functions);
            }
            for (String inner : substituted) {
                commands(inner, out, functions);
            }
        }

        /** @return how many reserved words open the segment */
        private static int leadingReserved(@NonNull List<String> segment) {
            int at = 0;
            while (at < segment.size() && RESERVED.contains(segment.get(at))) {
                at++;
            }
            return at;
        }

        private static void command(@NonNull List<String> segment, @NonNull Set<String> out,
                                    @NonNull Set<String> functions) {
            int at = 0;
            while (at < segment.size()) {
                String word = segment.get(at);
                if (RESERVED.contains(word)) {
                    at++;
                    continue;
                }
                if (word.equals("for") || word.equals("case") || word.equals("select") || word.equals("((")) {
                    return;
                }
                int equals = word.indexOf('=');
                if (equals > 0 && plain(word.substring(0, equals)).matches("[A-Za-z_][A-Za-z0-9_]*\\+?")) {
                    at++;
                    continue;
                }
                break;
            }
            if (at >= segment.size()) {
                return;
            }
            String word = plain(segment.get(at));
            if (word.contains("$") || word.equals("esac")) {
                return;
            }
            if ((word.equals("sh") || word.equals("bash")) && at + 1 < segment.size()
                    && segment.get(at + 1).equals("-c")) {
                out.add(word);
                if (at + 2 < segment.size()) {
                    commands(plain(segment.get(at + 2)), out, functions);
                }
                return;
            }
            if (word.equals("command") && at + 1 < segment.size()) {
                List<String> rest = segment.subList(at + 1, segment.size());
                if (rest.getFirst().equals("-v")) {
                    rest = rest.subList(1, rest.size());
                }
                if (!rest.isEmpty() && !plain(rest.getFirst()).contains("$")) {
                    out.add(plain(rest.getFirst()));
                }
                return;
            }
            if (BUILTINS.contains(word) || functions.contains(word)) {
                return;
            }
            out.add(word);
            List<String> rest = segment.subList(at + 1, segment.size());
            if (word.equals("sudo") || word.equals("nohup") || word.equals("env") || word.equals("xargs")) {
                List<String> run = new ArrayList<>();
                for (String argument : rest) {
                    if (!argument.startsWith("-")) {
                        run.add(argument);
                    }
                }
                command(run, out, functions);
            } else if (word.equals("timeout")) {
                int skip = 0;
                while (skip < rest.size() && rest.get(skip).startsWith("-")) {
                    skip += rest.get(skip).equals("-k") || rest.get(skip).equals("-s") ? 2 : 1;
                }
                if (skip + 1 < rest.size()) {
                    command(rest.subList(skip + 1, rest.size()), out, functions);
                }
            }
        }

        /** @return the word as the shell passes it on: its quotes' marks taken out */
        private static @NonNull String plain(@NonNull String word) {
            return word.replace(String.valueOf(SINGLE), "").replace(String.valueOf(DOUBLE), "");
        }

        private static @NonNull List<Token> lex(@NonNull String text, @NonNull List<String> substituted) {
            List<Token> tokens = new ArrayList<>();
            StringBuilder word = null;
            int at = 0;
            while (at < text.length()) {
                char c = text.charAt(at);
                if (word == null && c == '#') {
                    while (at < text.length() && text.charAt(at) != '\n') {
                        at++;
                    }
                    continue;
                }
                if (c == ' ' || c == '\t') {
                    word = flush(tokens, word);
                    at++;
                    continue;
                }
                if (c == '\\' && at + 1 < text.length()) {
                    if (text.charAt(at + 1) != '\n') {
                        word = (word == null ? new StringBuilder() : word).append(text.charAt(at + 1));
                    }
                    at += 2;
                    continue;
                }
                if (c == '\'') {
                    int end = text.indexOf('\'', at + 1);
                    word = (word == null ? new StringBuilder() : word).append(SINGLE)
                        .append(text, at + 1, end).append(SINGLE);
                    at = end + 1;
                    continue;
                }
                if (c == '"') {
                    StringBuilder quoted = new StringBuilder();
                    int inner = at + 1;
                    while (text.charAt(inner) != '"') {
                        if (text.charAt(inner) == '\\') {
                            quoted.append(text, inner, inner + 2);
                            inner += 2;
                        } else if (text.startsWith("$(", inner) && !text.startsWith("$((", inner)) {
                            int end = closing(text, inner + 1);
                            substituted.add(text.substring(inner + 2, end));
                            quoted.append("$X");
                            inner = end + 1;
                        } else {
                            quoted.append(text.charAt(inner));
                            inner++;
                        }
                    }
                    word = (word == null ? new StringBuilder() : word).append(DOUBLE).append(quoted).append(DOUBLE);
                    at = inner + 1;
                    continue;
                }
                if (text.startsWith("$((", at)) {
                    word = (word == null ? new StringBuilder() : word).append("$N");
                    at = text.indexOf("))", at) + 2;
                    continue;
                }
                if (text.startsWith("$(", at)) {
                    int end = closing(text, at + 1);
                    substituted.add(text.substring(at + 2, end));
                    word = (word == null ? new StringBuilder() : word).append("$X");
                    at = end + 1;
                    continue;
                }
                if (text.startsWith("${", at)) {
                    word = (word == null ? new StringBuilder() : word).append("$V");
                    at = closingBrace(text, at + 1) + 1;
                    continue;
                }
                if (word == null && text.startsWith("((", at)) {
                    tokens.add(new Token('w', "(("));
                    at = text.indexOf("))", at) + 2;
                    continue;
                }
                String operator = null;
                for (String candidate : OPERATORS) {
                    if (text.startsWith(candidate, at)) {
                        operator = candidate;
                        break;
                    }
                }
                if (operator == null) {
                    word = (word == null ? new StringBuilder() : word).append(c);
                    at++;
                    continue;
                }
                at += operator.length();
                if (REDIRECTS.contains(operator)) {
                    if (word != null && word.toString().matches("\\d+")) {
                        word = null;
                    }
                    word = flush(tokens, word);
                    tokens.add(new Token('r', operator));
                } else if (operator.equals("2>&1")) {
                    word = flush(tokens, word);
                } else {
                    word = flush(tokens, word);
                    tokens.add(new Token('o', operator));
                }
            }
            flush(tokens, word);
            return tokens;
        }

        /** @return null, after adding the word being read as a token */
        private static StringBuilder flush(@NonNull List<Token> tokens, StringBuilder word) {
            if (word != null) {
                tokens.add(new Token('w', word.toString()));
            }
            return null;
        }

        /** @return the index of the parenthesis closing the one at {@code open}, quotes inside skipped */
        private static int closing(@NonNull String text, int open) {
            int depth = 0;
            char quote = 0;
            for (int at = open; at < text.length(); at++) {
                char c = text.charAt(at);
                if (quote != 0) {
                    quote = c == quote ? 0 : quote;
                } else if (c == '\'' || c == '"') {
                    quote = c;
                } else if (c == '(') {
                    depth++;
                } else if (c == ')' && --depth == 0) {
                    return at;
                }
            }
            throw new IllegalArgumentException("unbalanced ( in " + text);
        }

        /** @return the index of the brace closing the one at {@code open} */
        private static int closingBrace(@NonNull String text, int open) {
            int depth = 0;
            for (int at = open; at < text.length(); at++) {
                char c = text.charAt(at);
                if (c == '{') {
                    depth++;
                } else if (c == '}' && --depth == 0) {
                    return at;
                }
            }
            throw new IllegalArgumentException("unbalanced { in " + text);
        }
    }
}
