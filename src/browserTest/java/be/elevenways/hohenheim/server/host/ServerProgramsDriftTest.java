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

    /** A conditional step's line deciding its package: {@code [ "$X_MISSING" = "no" ] || TO_INSTALL="... pkg"}. */
    private static final Pattern TO_INSTALL = Pattern.compile(
        "(?m)^\\[ \"\\$([A-Z]+)_MISSING\" = \"no\" ] \\|\\| TO_INSTALL=\"\\$TO_INSTALL ([a-z0-9.+ -]+)\"$");

    /** An install of literal packages: {@code run apt-get install -y -qq pkg...}. */
    private static final Pattern APT_INSTALL = Pattern.compile("(?m)^\\s*run apt-get install -y -qq ([a-z0-9.+ -]+)$");

    /** A row of the docs' program table: program, package, step, where it runs. */
    private static final Pattern DOC_ROW = Pattern.compile(
        "(?m)^\\| `([^`]+)` \\| `([^`]+)` \\| ([a-z ]+) \\| ([a-z ]+) \\| [^|]+ \\|$");

    @Test
    void theInstallerTheDocsAndTheShellTextsNameOnlyDeclaredPrograms() throws Exception {
        String script = Files.readString(HostFixtures.INSTALLER);

        // 1. Every base entry is a declared program of the base step, by its package, and every declared base
        //    program's package is a base entry.
        Matcher base = Pattern.compile("(?m)^BASE_PACKAGES=\"([^\"]+)\"$").matcher(script);
        assertThat(base.find()).as("step 1: the installer declares its base packages").isTrue();
        Set<String> basePackages = new TreeSet<>();
        for (String entry : base.group(1).split(" ")) {
            String[] parts = entry.split(":");
            ServerProgram program = ServerPrograms.byCommand(parts[1]);
            assertThat(program).as("step 1: the base entry %s names a declared program", entry).isNotNull();
            assertThat(program.debianPackage() + " " + program.installedBy())
                .as("step 1: the base entry %s is its program's package, of the base step", entry)
                .isEqualTo(parts[0] + " " + InstallerStep.BASE);
            basePackages.add(parts[0]);
        }
        assertThat(packagesOf(InstallerStep.BASE)).as("step 1: every base program's package is a base entry")
            .isEqualTo(basePackages);

        // 2. Each conditional step is decided by its own line, naming packages the programs of that step declare,
        //    and every program of it is installed by an apt line; nothing else is decided that way.
        Map<String, List<String>> decided = new TreeMap<>();
        Matcher lines = TO_INSTALL.matcher(script);
        while (lines.find()) {
            decided.put(lines.group(1), List.of(lines.group(2).trim().split(" +")));
        }
        Set<String> installed = new TreeSet<>();
        Matcher apt = APT_INSTALL.matcher(script);
        while (apt.find()) {
            installed.addAll(List.of(apt.group(1).trim().split(" +")));
        }
        Map<String, String> declaredSteps = new TreeMap<>();
        for (InstallerStep step : InstallerStep.values()) {
            if (step.flag() == null) {
                continue;
            }
            declaredSteps.put(step.flag(), step.name());
            assertThat(packagesOf(step)).as("step 2: the installer decides %s by packages of its programs", step)
                .containsAll(decided.getOrDefault(step.flag(), List.of("(no line)")));
            assertThat(installed).as("step 2: an apt line installs every package of %s", step)
                .containsAll(packagesOf(step));
        }
        assertThat(decided.keySet()).as("step 2: every conditional step of the installer is a declared step")
            .isEqualTo(declaredSteps.keySet());

        // 3. A package that comes with its storage or with Debian is never installed, and the ZFS place without its
        //    tools is refused naming the package.
        for (InstallerStep step : List.of(InstallerStep.WITH_ITS_STORAGE, InstallerStep.DEBIAN)) {
            for (String debianPackage : packagesOf(step)) {
                assertThat(installed).as("step 3: %s is never installed", debianPackage).doesNotContain(debianPackage);
                assertThat(basePackages).as("step 3: %s is no base package", debianPackage)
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

    /**
     * The words a POSIX shell text runs as commands, as a shell finds them: after every separator, past assignments,
     * reserved words, case patterns and redirections, through {@code sudo}, {@code timeout} and {@code sh -c}, and
     * inside every command substitution; builtins, the text's own functions and words a variable spells are left out.
     */
    private static final class ShellWords {

        private static final Set<String> BUILTINS = Set.of("echo", "printf", "cd", "exit", "return", "local", "shift",
            "set", "shopt", "export", "read", "true", "false", ":", ".", "source", "exec", "test", "[", "[[", "wait",
            "trap", "unset", "eval", "declare", "readonly", "let", "type", "hash", "ulimit", "umask", "getopts",
            "break", "continue", "pwd");

        private static final Set<String> RESERVED = Set.of("if", "then", "else", "elif", "fi", "do", "done", "while",
            "until", "{", "}", "!", "function", "esac", "time");

        private static final List<String> OPERATORS = List.of("&&", "||", ";;", "<<<", ">>", "2>&1", ">&", "<", ">",
            "|", ";", "&", "(", ")", "\n");

        private static final Set<String> REDIRECTS = Set.of("<<<", ">>", ">&", "<", ">");

        /** What marks the bounds of a single-quoted and of a double-quoted part of a word. */
        private static final char SINGLE = '\u0001';

        private static final char DOUBLE = '\u0002';

        private ShellWords() {
        }

        /** One token: a word, an operator or a redirection. */
        private record Token(char kind, @NonNull String value) {
        }

        static void commands(@NonNull String text, @NonNull Set<String> out) {
            commands(text, out, new HashSet<>());
        }

        private static void commands(@NonNull String text, @NonNull Set<String> out, @NonNull Set<String> functions) {
            List<String> substituted = new ArrayList<>();
            List<Token> tokens = lex(text, substituted);
            List<List<String>> segments = new ArrayList<>();
            List<String> segment = new ArrayList<>();
            boolean pattern = false;
            boolean redirected = false;
            boolean array = false;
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
                if (pattern) {
                    pattern = !(token.kind() == 'w' && token.value().equals("esac")
                        || token.kind() == 'o' && token.value().equals(")"));
                    continue;
                }
                if (token.kind() == 'w' && token.value().equals("in") && segment.size() == 2
                        && segment.getFirst().equals("case")) {
                    segment = new ArrayList<>();
                    pattern = true;
                    continue;
                }
                if (token.kind() == 'o') {
                    if (token.value().equals("(") && segment.size() == 1) {
                        if (segment.getFirst().endsWith("=")) {
                            array = true;
                        } else {
                            functions.add(segment.getFirst());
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
                if (equals > 0 && plain(word.substring(0, equals)).matches("[A-Za-z_][A-Za-z0-9_]*")) {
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
