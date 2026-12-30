package be.elevenways.hohenheim.server.trap;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A shell that runs nothing: it reads a line as a shell would and answers it from {@link PretendCommands}, over the
 * session's {@link PretendFiles}.
 *
 * AIDEV-NOTE: it has no loops, no functions and no patterns, its nesting and the commands of one line are counted,
 * and what one line may answer is bounded, so no line keeps the trap busy.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class PretendShell {

    private static final int DEEPEST = 4;
    private static final int COMMANDS_PER_LINE = 200;
    private static final int LONGEST_ANSWER = 64 * 1024;
    private static final int VARIABLES = 100;
    private static final int LONGEST_VALUE = 64 * 1024;

    /** Words that begin what this shell does not do. */
    private static final Set<String> UNSUPPORTED = Set.of("if", "then", "else", "elif", "fi", "for", "while", "until",
        "do", "done", "case", "esac", "function", "select");

    /** What a line answers; {@code left} when it left the shell. */
    record Answer(@NonNull String out, @NonNull String err, int status, boolean left) {
    }

    /** Text up to a length; the rest is let go. */
    static final class Bounded {

        private final StringBuilder text = new StringBuilder();

        void add(@NonNull String more) {
            int room = LONGEST_ANSWER - this.text.length();
            this.text.append(more, 0, Math.min(room, more.length()));
        }

        @Override
        public String toString() {
            return this.text.toString();
        }
    }

    private final TrapSession session;
    private final PretendInput keyboard;
    private final Map<String, String> variables = new TreeMap<>();
    private String folder;
    private int status;
    private boolean left;
    private int depth;
    private int commands;

    PretendShell(@NonNull TrapSession session, @NonNull PretendInput keyboard) {
        this.session = session;
        this.keyboard = keyboard;
        this.folder = session.files().home();
        this.variables.put("HOME", this.folder);
        this.variables.put("USER", session.name());
        this.variables.put("LOGNAME", session.name());
        this.variables.put("SHELL", "/bin/bash");
        this.variables.put("LANG", "en_US.UTF-8");
        this.variables.put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
    }

    @NonNull TrapSession session() {
        return this.session;
    }

    @NonNull PretendFiles files() {
        return this.session.files();
    }

    boolean root() {
        return this.session.name().equals("root");
    }

    @NonNull String folder() {
        return this.folder;
    }

    void folder(@NonNull String folder) {
        this.folder = folder;
    }

    @NonNull Map<String, String> variables() {
        return this.variables;
    }

    void set(@NonNull String name, @NonNull String value) {
        if (this.variables.size() < VARIABLES || this.variables.containsKey(name)) {
            this.variables.put(name, TrapSession.cut(value, LONGEST_VALUE));
        }
    }

    int status() {
        return this.status;
    }

    void leave() {
        this.left = true;
    }

    @NonNull String prompt() {
        String home = this.files().home();
        String place = this.folder.equals(home) ? "~"
            : this.folder.startsWith(home + "/") ? "~" + this.folder.substring(home.length()) : this.folder;
        return this.session.name() + "@" + PretendHost.NAME + ":" + place + (this.root() ? "# " : "$ ");
    }

    /** Answers a line the client sent, counted and kept. */
    @NonNull Answer typed(@NonNull String line, @NonNull Duration time, int pieces) throws IOException {
        this.session.count();
        int most = this.session.limits().lineBytes();
        if (line.length() > most) {
            this.session.line(PretendInput.text(line.substring(0, most)), true, "", 1, time, pieces);
            throw new SessionOver(TrapEvent.End.LINE_LENGTH);
        }
        Bounded out = new Bounded();
        Bounded err = new Bounded();
        this.commands = 0;
        try {
            this.run(line, this.keyboard, out, err);
        } catch (IOException over) {
            // The line that ended it is kept too.
            this.session.line(PretendInput.text(line), false, PretendInput.text(out + err.toString()), this.status,
                time, pieces);
            throw over;
        }
        this.session.line(PretendInput.text(line), false, PretendInput.text(out + err.toString()), this.status, time,
            pieces);
        return new Answer(out.toString(), err.toString(), this.status, this.left);
    }

    /** Runs a text of its own shell, as {@code sh -c} and a substitution do. */
    int nested(@NonNull String text, @NonNull PretendInput in, @NonNull Bounded out, @NonNull Bounded err)
            throws IOException {
        if (this.depth >= DEEPEST) {
            err.add("bash: warning: shell level (1000) too high, resetting to 1\n");
            return 1;
        }
        String folder = this.folder;
        this.depth++;
        try {
            this.run(text, in, out, err);
        } finally {
            this.depth--;
            this.folder = folder;
            this.left = false;
        }
        return this.status;
    }

    private void run(@NonNull String line, @NonNull PretendInput in, @NonNull Bounded out, @NonNull Bounded err)
            throws IOException {
        List<PretendSyntax.Token> tokens = PretendSyntax.split(line);
        if (tokens == null) {
            err.add("-bash: syntax error: unexpected end of file\n");
            this.status = 2;
            return;
        }
        List<List<PretendSyntax.Token>> pipeline = new ArrayList<>();
        List<PretendSyntax.Token> command = new ArrayList<>();
        boolean runs = true;
        for (int i = 0; i <= tokens.size(); i++) {
            PretendSyntax.Token token = i == tokens.size() ? new PretendSyntax.Token(";", true) : tokens.get(i);
            boolean ends = token.sign() && switch (token.text()) {
                case ";", "&", "&&", "||", "|", "\n", "(", ")" -> true;
                default -> false;
            };
            if (!ends) {
                command.add(token);
                continue;
            }
            if (!command.isEmpty()) {
                pipeline.add(command);
                command = new ArrayList<>();
            }
            if (token.is("|")) {
                continue;
            }
            if (!pipeline.isEmpty() && runs && !this.pipeline(pipeline, in, out, err)) {
                return;
            }
            if (this.left) {
                return;
            }
            pipeline = new ArrayList<>();
            // After a skipped command the status is still the one before it, as a shell has it.
            runs = token.is("&&") ? this.status == 0 : !token.is("||") || this.status != 0;
        }
    }

    /** @return false when the rest of the line is not run either */
    private boolean pipeline(@NonNull List<List<PretendSyntax.Token>> pipeline, @NonNull PretendInput in,
                             @NonNull Bounded out, @NonNull Bounded err) throws IOException {
        PretendInput input = in;
        for (int i = 0; i < pipeline.size(); i++) {
            this.session.goesOn();
            if (++this.commands > COMMANDS_PER_LINE) {
                err.add("-bash: fork: retry: Resource temporarily unavailable\n");
                this.status = 254;
                return false;
            }
            boolean last = i == pipeline.size() - 1;
            Bounded into = last ? out : new Bounded();
            if (!this.command(pipeline.get(i), input, into, err)) {
                return false;
            }
            input = PretendInput.of(into.toString());
        }
        return true;
    }

    /** @return false for a line this shell does not read further */
    private boolean command(@NonNull List<PretendSyntax.Token> tokens, @NonNull PretendInput in, @NonNull Bounded out,
                            @NonNull Bounded err) throws IOException {
        List<String> words = new ArrayList<>();
        PretendInput input = in;
        String outFile = null;
        boolean append = false;
        boolean errToFile = false;
        boolean errToOut = false;
        boolean errAway = false;
        for (int i = 0; i < tokens.size(); i++) {
            PretendSyntax.Token token = tokens.get(i);
            if (!token.sign()) {
                String word = this.expand(token.text());
                if (!word.isEmpty() || token.text().indexOf('"') >= 0 || token.text().indexOf('\'') >= 0) {
                    words.add(word);
                }
                continue;
            }
            if (token.is("2>&1")) {
                errToOut = true;
                continue;
            }
            if (token.is(">&2") || token.is(">&1") || token.is("2>&2")) {
                continue;
            }
            if (i + 1 == tokens.size() || tokens.get(i + 1).sign()) {
                err.add("-bash: syntax error near unexpected token `newline'\n");
                this.status = 2;
                return false;
            }
            String target = this.expand(tokens.get(++i).text());
            switch (token.text()) {
                case ">", ">>", "&>", "&>>" -> {
                    outFile = target;
                    append = token.text().endsWith(">>");
                    errToFile |= token.text().startsWith("&");
                }
                case "2>", "2>>" -> errAway = true;
                case "<<<" -> input = PretendInput.of(target + "\n");
                case "<" -> {
                    PretendFiles.Node node = this.files().at(this.files().resolve(this.folder, target));
                    if (node == null || node.folder()) {
                        err.add("-bash: " + target + ": No such file or directory\n");
                        this.status = 1;
                        return true;
                    }
                    input = PretendInput.of(node.content());
                }
                default -> input = PretendInput.NONE;
            }
        }
        while (!words.isEmpty() && this.assigns(words.getFirst())) {
            words.removeFirst();
        }
        if (!words.isEmpty() && UNSUPPORTED.contains(words.getFirst())) {
            err.add("-bash: syntax error near unexpected token `" + words.getFirst() + "'\n");
            this.status = 2;
            return false;
        }
        Bounded written = outFile == null ? out : new Bounded();
        Bounded complaints = errAway ? new Bounded() : errToFile || errToOut ? written : err;
        if (outFile != null && input.sent() && words.equals(List.of("cat"))) {
            // A file sent over the shell: its bytes go past what an answer may hold, so it is read here.
            this.write(outFile, append, input.all(), input, err);
            return true;
        }
        if (!words.isEmpty()) {
            this.status = PretendCommands.run(this, words, input, written, complaints);
        } else {
            this.status = 0;
        }
        if (outFile != null) {
            int status = this.status;
            this.write(outFile, append, written.toString(), null, err);
            this.status = this.status == 0 ? status : this.status;
        }
        return true;
    }

    /** @return whether the word gave a variable its value */
    private boolean assigns(@NonNull String word) {
        int equals = word.indexOf('=');
        if (equals <= 0) {
            return false;
        }
        for (int i = 0; i < equals; i++) {
            char c = word.charAt(i);
            if (!isNamePart(c) || (i == 0 && c >= '0' && c <= '9')) {
                return false;
            }
        }
        this.set(word.substring(0, equals), word.substring(equals + 1));
        return true;
    }

    private static boolean isNamePart(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
    }

    /**
     * Writes a pretend file.
     *
     * @param sent what the client sent it with, null for a file made of an answer
     */
    void write(@NonNull String target, boolean append, @NonNull String content, @Nullable PretendInput sent,
               @NonNull Bounded err) throws IOException {
        String path = this.files().resolve(this.folder, target);
        if (sent != null) {
            this.session.upload(TrapEvent.Way.SHELL, PretendInput.text(path), PretendInput.raw(content), !sent.cut());
            if (sent.cut()) {
                throw new SessionOver(TrapEvent.End.UPLOAD_SIZE);
            }
        }
        if (path.startsWith("/dev/")) {
            this.status = 0;
            return;
        }
        PretendFiles.Node before = this.files().at(path);
        if ((before != null && before.folder()) || !this.files().canHold(path)) {
            err.add("-bash: " + target + (before == null ? ": No such file or directory\n" : ": Is a directory\n"));
            this.status = 1;
            return;
        }
        if (!this.root() && !path.startsWith(this.files().home() + "/") && !path.startsWith("/tmp/")
                && !path.startsWith("/var/tmp/")) {
            err.add("-bash: " + target + ": Permission denied\n");
            this.status = 1;
            return;
        }
        String whole = append && before != null ? before.content() + content : content;
        this.files().write(path, whole, whole.length());
        this.planted(path, content);
        this.status = 0;
    }

    /** Keeps each key written where it would let its holder sign in. */
    void planted(@NonNull String path, @NonNull String content) throws IOException {
        if (!path.contains("/authorized_keys")) {
            return;
        }
        for (String line : content.split("\n")) {
            if (line.contains("ssh-") || line.contains("ecdsa-")) {
                this.session.count();
                this.session.planted(PretendInput.text(path), PretendInput.text(line.strip()));
            }
        }
    }

    /** @return the word as the shell hands it to a command: quotes away, variables and substitutions filled in */
    private @NonNull String expand(@NonNull String word) throws IOException {
        StringBuilder text = new StringBuilder();
        boolean quoted = false;
        int at = 0;
        while (at < word.length() && text.length() <= LONGEST_VALUE) {
            char c = word.charAt(at);
            if (c == '\'' && !quoted) {
                int end = PretendSyntax.closing(word, at);
                if (end < 0) {
                    end = word.length() + 1;
                }
                text.append(word, at + 1, end - 1);
                at = end;
            } else if (c == '"') {
                quoted = !quoted;
                at++;
            } else if (c == '\\' && at + 1 < word.length()) {
                char next = word.charAt(at + 1);
                if (quoted && next != '"' && next != '\\' && next != '$' && next != '`') {
                    text.append(c);
                }
                text.append(next);
                at += 2;
            } else if (c == '`') {
                int end = PretendSyntax.closing(word, at);
                if (end < 0) {
                    end = word.length() + 1;
                }
                text.append(this.substitute(word.substring(at + 1, end - 1)));
                at = end;
            } else if (c == '$' && word.startsWith("$(", at)) {
                int end = PretendSyntax.bracket(word, at + 1);
                if (end < 0) {
                    end = word.length() + 1;
                }
                text.append(this.substitute(word.substring(at + 2, end - 1)));
                at = end;
            } else if (c == '$') {
                at = this.variable(word, at + 1, text);
            } else if (c == '~' && at == 0 && !quoted && (word.length() == 1 || word.charAt(1) == '/')) {
                text.append(this.files().home());
                at++;
            } else {
                text.append(c);
                at++;
            }
        }
        return TrapSession.cut(text.toString(), LONGEST_VALUE);
    }

    private @NonNull String substitute(@NonNull String command) throws IOException {
        Bounded out = new Bounded();
        this.nested(command, PretendInput.NONE, out, new Bounded());
        return out.toString().stripTrailing();
    }

    /** Fills in the variable named at {@code from}; @return the place after it */
    private int variable(@NonNull String word, int from, @NonNull StringBuilder text) {
        if (from == word.length()) {
            text.append('$');
            return from;
        }
        char first = word.charAt(from);
        if (first == '?' || first == '$' || first == '#' || first == '0') {
            text.append(switch (first) {
                case '?' -> String.valueOf(this.status);
                case '$' -> "21734";
                case '#' -> "0";
                default -> "-bash";
            });
            return from + 1;
        }
        boolean braces = first == '{';
        int start = braces ? from + 1 : from;
        int end = start;
        while (end < word.length() && isNamePart(word.charAt(end))) {
            end++;
        }
        if (end == start && !braces) {
            text.append('$');
            return from;
        }
        text.append(this.variables.getOrDefault(word.substring(start, end), ""));
        if (braces) {
            int close = word.indexOf('}', end);
            return close < 0 ? word.length() : close + 1;
        }
        return end;
    }
}
