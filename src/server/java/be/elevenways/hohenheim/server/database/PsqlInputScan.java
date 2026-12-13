package be.elevenways.hohenheim.server.database;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A plain SQL dump read as psql splits it, as it streams by, for the first statement or meta-command that would break
 * the one transaction a PostgreSQL load runs in ({@link ManagedDatabase.Engine#restoreTrailer}).
 *
 * AIDEV-NOTE: a load wraps the dump in BEGIN ... COMMIT, so a BEGIN, COMMIT, END, ROLLBACK, ABORT, START TRANSACTION
 * or PREPARE TRANSACTION of the dump's own would end that transaction part way, and a psql meta-command ({@code \c},
 * {@code \i}, {@code \!}, ...) acts outside SQL altogether: either is refused before the load. Only pg_dump's own
 * the restrict and unrestrict meta-commands pass. The lexer follows psql's (psqlscan.l): quotes, E-strings, dollar
 * quotes, nested block comments, parentheses, the BEGIN ... END depth of a CREATE FUNCTION or PROCEDURE body and
 * COPY ... FROM STDIN data up to its {@code \.} line, so a keyword in a string, a function body or a data row is never
 * read as a statement. It reads strings as standard_conforming_strings on, which pg_dump has written since 9.1, and
 * refuses a dump that sets it otherwise ({@link RestoreFailure#stringsNotStandard}): under it a backslash ends a plain
 * string differently, so this reading could take data for statements. A SET it cannot read the value of, and a string
 * naming the setting outside a SET (set_config, pg_settings), are refused alike.
 *
 * AIDEV-NOTE: the same lexer BLANKS what a load must not run ({@link #blanking}): a statement about an extension
 * Hohenheim itself makes (CREATE, DROP, ALTER EXTENSION and COMMENT ON EXTENSION naming it, bare or in double quotes)
 * is written as spaces (but a trusted one's CREATE EXTENSION IF NOT EXISTS, which its own user may run), its line
 * breaks kept, so the dump keeps its length, which the load counts before it streams. A
 * statement is held from its first byte until its first words tell; DROP EXTENSION names a list, so it is held to its
 * end, and one naming such an extension beside another is refused, since blanking part of it would change the byte
 * count. A head held past {@link #HOLD_LIMIT} is refused, never let run. Both scans judge alike: the restore's first
 * pass refuses before anything is changed, and the load's own stream fails on the same refusal for a load no first
 * pass read.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PsqlInputScan extends OutputStream {

    /** The statements whose first word ends or opens a transaction; PREPARE only as PREPARE TRANSACTION. */
    private static final Set<String> TRANSACTION_CONTROL = Set.of("BEGIN", "COMMIT", "END", "ROLLBACK", "ABORT",
        "START");
    private static final String PREPARE_TRANSACTION = "PREPARE TRANSACTION";

    /** The setting under which this scan reads strings, upper case as a word is read. */
    private static final String STRINGS_SETTING = "STANDARD_CONFORMING_STRINGS";

    /** The values, lower case, that keep {@link #STRINGS_SETTING} on. */
    private static final Set<String> STRINGS_ON = Set.of("on", "true", "yes");

    /** The meta-commands pg_dump writes itself, which act on psql's own state alone. */
    private static final Set<String> DUMP_META_COMMANDS = Set.of("restrict", "unrestrict");

    /** The words psqlscan.l reads a statement's head by, to know a CREATE [OR REPLACE] FUNCTION or PROCEDURE. */
    private static final Set<String> FUNCTION_HEAD = Set.of("CREATE", "OR", "REPLACE", "FUNCTION", "PROCEDURE");

    /** How much of a word is kept: every keyword this scan reads is shorter. */
    private static final int WORD_CHARS = 32;

    /** A psql meta-command as this scan names it: its letters as read (at most one past a word), or one sign. */
    private static final Pattern META_COMMAND = Pattern.compile("\\\\(?:[A-Za-z]{1," + (WORD_CHARS + 1)
        + "}|[^A-Za-z\\s])");

    /**
     * AIDEV-NOTE: a stored restore receipt is untrusted, so a run's reader is quoted its statement only when it has a
     * shape this scan itself names (RestoreRunWords); anything else could be any text a receipt kept.
     *
     * @return whether {@code statement} is one this scan refuses a dump for: a transaction's control or a meta-command
     */
    static boolean namesStatement(@NonNull String statement) {
        return TRANSACTION_CONTROL.contains(statement) || PREPARE_TRANSACTION.equals(statement)
            || META_COMMAND.matcher(statement).matches();
    }

    private enum State {
        NORMAL, LINE_COMMENT, BLOCK_COMMENT, SINGLE, SINGLE_END, DOUBLE, DOUBLE_END, DOLLAR_OPEN, DOLLAR, META_NAME,
        META_ARGS, COPY_DATA
    }

    private @NonNull State state = State.NORMAL;
    private long line = 1;
    private @Nullable RestoreFailure refused;
    private long statementLine;

    private final StringBuilder word = new StringBuilder();
    private long wordLine;
    private boolean wordFirst;
    private boolean pendingDash;
    private boolean pendingSlash;

    private boolean statementStarted;
    private @Nullable String firstWord;
    private @Nullable String previousWord;
    private int identifierCount;
    private final char[] identifiers = new char[4];
    private int parenDepth;
    private int beginDepth;
    private boolean copyFromStdin;
    private boolean pendingCopy;

    private boolean escapeString;
    private boolean escaped;
    private int commentDepth;
    private int commentPrevious;
    private final StringBuilder tag = new StringBuilder();
    private @NonNull String closing = "";
    private int matched;
    private final StringBuilder metaName = new StringBuilder();
    private long metaLine;
    private final StringBuilder copyLine = new StringBuilder();
    /** A string's text, one past {@link #WORD_CHARS} at most, so a longer one never equals a name read. */
    private final StringBuilder literal = new StringBuilder();
    /** A double-quoted identifier's text, unescaped, one past the 63 bytes of a PostgreSQL name at most. */
    private final StringBuilder quotedName = new StringBuilder();
    /** Whether a SET of {@link #STRINGS_SETTING} waits for its value. */
    private boolean settingStrings;

    /** The extensions whose statements are blanked, lower case; empty for a scan that only refuses. */
    private final @NonNull Set<String> blanked;
    /** Of {@link #blanked}, those whose CREATE EXTENSION IF NOT EXISTS runs: a load's own user may make them. */
    private final @NonNull Set<String> trusted;
    /** Where a blanking scan writes the dump as the load reads it; null for a scan that only refuses. */
    private final @Nullable ByteArrayOutputStream out;
    private final ByteArrayOutputStream held = new ByteArrayOutputStream();
    private long heldBytes;
    private final List<HeadWord> headWords = new ArrayList<>();
    private @NonNull Head head = Head.NONE;

    /** A word of a held statement's head: a keyword or bare name upper case, or a double-quoted name as written. */
    private record HeadWord(@NonNull String text, boolean quoted) {

        boolean is(@NonNull String keyword) {
            return !this.quoted && this.text.equals(keyword);
        }

        /** @return the name PostgreSQL reads: a bare one folded to lower case */
        @NonNull String name() {
            return this.quoted ? this.text : this.text.toLowerCase(Locale.ROOT);
        }
    }

    /** What {@link #nameIndex} answers for a head about no extension. */
    private static final int NOT_EXTENSION = -1;

    /** What a blanking scan does with the statement it is in. */
    private enum Head {
        /** Between statements, or in one that runs: its bytes pass. */
        NONE,
        /** In one whose first words do not tell yet: its bytes are held. */
        HOLDING,
        /** In one about an extension Hohenheim makes: its bytes are blanked. */
        BLANKING,
        /** The last byte of such a statement, its semicolon: blanked, then NONE. */
        BLANKING_LAST
    }

    /** The most a statement's head is held before the dump is refused: far beyond any head this scan reads. */
    private static final int HOLD_LIMIT = 64 * 1024;

    /**
     * A scan that only refuses.
     *
     * @param extensions the extensions a load blanks: a statement naming them beside others is refused
     */
    public PsqlInputScan(@NonNull Collection<ManagedDatabase.ProvidedExtension> extensions) {
        this(null, extensions);
    }

    private PsqlInputScan(@Nullable ByteArrayOutputStream out,
                          @NonNull Collection<ManagedDatabase.ProvidedExtension> extensions) {
        this.out = out;
        Set<String> names = new HashSet<>();
        Set<String> made = new HashSet<>();
        for (ManagedDatabase.ProvidedExtension each : extensions) {
            names.add(each.name());
            if (each.trusted()) {
                made.add(each.name());
            }
        }
        this.blanked = Set.copyOf(names);
        this.trusted = Set.copyOf(made);
    }

    /**
     * The dump as a load runs it: every statement about one of {@code extensions} blanked, the bytes as many, but a
     * trusted one's CREATE EXTENSION IF NOT EXISTS, which runs.
     *
     * @return the stream, which fails with the scan's {@link RestoreFailure} where the dump is refused
     */
    public static @NonNull InputStream blanking(@NonNull InputStream dump,
                                                @NonNull Collection<ManagedDatabase.ProvidedExtension> extensions) {
        ByteArrayOutputStream ready = new ByteArrayOutputStream();
        PsqlInputScan scan = new PsqlInputScan(ready, extensions);
        return new InputStream() {
            private final byte[] chunk = new byte[64 * 1024];
            private byte[] served = new byte[0];
            private int at;
            private boolean ended;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return this.read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
            }

            @Override
            public int read(byte @NonNull [] into, int offset, int length) throws IOException {
                if (length == 0) {
                    return 0;
                }
                while (this.at == this.served.length) {
                    if (this.ended) {
                        return -1;
                    }
                    int read = dump.read(this.chunk);
                    if (read < 0) {
                        scan.finish();
                        this.ended = true;
                    } else {
                        scan.write(this.chunk, 0, read);
                    }
                    RestoreFailure refused = scan.refused;
                    if (refused != null) {
                        throw refused;
                    }
                    this.served = ready.toByteArray();
                    ready.reset();
                    this.at = 0;
                }
                int given = Math.min(length, this.served.length - this.at);
                System.arraycopy(this.served, this.at, into, offset, given);
                this.at += given;
                return given;
            }

            @Override
            public void close() throws IOException {
                dump.close();
            }
        };
    }

    /** @return the refusal of what the dump runs that its load cannot hold, asked once the whole dump was written */
    public @Nullable RestoreFailure refusal() {
        if (this.out == null) {
            this.finish();
        }
        return this.refused;
    }

    @Override
    public void write(int b) {
        this.take(b & 0xFF);
    }

    @Override
    public void write(byte @NonNull [] bytes, int offset, int length) {
        for (int i = offset; i < offset + length && (this.refused == null || this.out != null); i++) {
            this.take(bytes[i] & 0xFF);
        }
    }

    /** One byte read; a blanking scan writes it on, held, blanked or as it is. */
    private void take(int c) {
        ByteArrayOutputStream to = this.out;
        if (this.refused == null) {
            this.step(c);
            if (this.refused == null && this.head == Head.HOLDING && ++this.heldBytes > HOLD_LIMIT) {
                this.refused = RestoreFailure.headTooLong(this.statementLine, HOLD_LIMIT);
            }
        }
        if (to == null) {
            return;
        }
        if (this.refused != null) {
            // Refused: its load stops here (blanking's stream throws), so nothing past it is judged.
            this.release(false);
            to.write(c);
            return;
        }
        switch (this.head) {
            case NONE -> to.write(c);
            case HOLDING -> this.held.write(c);
            case BLANKING -> to.write(blank(c));
            case BLANKING_LAST -> {
                to.write(blank(c));
                this.head = Head.NONE;
            }
        }
    }

    /** The end of the dump: a statement still held is judged whole, as at its semicolon. */
    private void finish() {
        if (this.head == Head.HOLDING && this.refused == null) {
            this.judgeWhole();
        }
        if (this.head == Head.HOLDING) {
            this.release(false);
        }
    }

    /** Writes the held bytes on, blanked or as they are, and holds no more. */
    private void release(boolean blanking) {
        if (this.head != Head.HOLDING) {
            return;
        }
        ByteArrayOutputStream to = this.out;
        if (to != null && blanking) {
            for (byte b : this.held.toByteArray()) {
                to.write(blank(b));
            }
        } else if (to != null) {
            to.writeBytes(this.held.toByteArray());
        }
        this.held.reset();
        this.heldBytes = 0;
        this.headWords.clear();
        this.head = blanking ? Head.BLANKING : Head.NONE;
    }

    /** @return what a blanked byte becomes: a space, or the line break it was */
    private static int blank(int c) {
        return c == '\n' ? '\n' : ' ';
    }

    /** A statement's first byte read: a scan that knows extensions holds it until its first words tell. */
    private void start() {
        if (!this.statementStarted) {
            this.statementLine = this.line;
            if (!this.blanked.isEmpty()) {
                this.head = Head.HOLDING;
                this.heldBytes = 0;
                this.headWords.clear();
            }
        }
        this.statementStarted = true;
    }

    /**
     * Judges a held statement by its words so far: blanked once they name an extension Hohenheim makes, let run once
     * they cannot or once they are a CREATE EXTENSION IF NOT EXISTS of a trusted one; a DROP EXTENSION is judged whole
     * at its end ({@link #judgeWhole}).
     *
     * AIDEV-NOTE: a trusted extension's create runs so that a database made before Hohenheim provided it gets it
     * from a dump, made by its own user as before; where the root made it, it is a notice (measured 2026-12-07).
     */
    private void judgeHead(@NonNull HeadWord word) {
        this.headWords.add(word);
        int name = this.nameIndex();
        if (name == NOT_EXTENSION) {
            this.release(false);
        } else if (name < this.headWords.size() && !this.headWords.getFirst().is("DROP")) {
            String extension = this.headWords.get(name).name();
            this.release(this.blanked.contains(extension)
                && !(this.trusted.contains(extension) && this.createsIfAbsent(name)));
        }
    }

    /** @return whether the held head is CREATE EXTENSION IF NOT EXISTS, its name at {@code name} */
    private boolean createsIfAbsent(int name) {
        List<HeadWord> words = this.headWords;
        return name == 5 && words.getFirst().is("CREATE") && words.get(2).is("IF") && words.get(3).is("NOT")
            && words.get(4).is("EXISTS");
    }

    /**
     * Judges a statement still held at its end: a DROP EXTENSION naming only extensions Hohenheim makes is blanked,
     * one naming none runs, and one naming both is refused.
     */
    private void judgeWhole() {
        int name = this.nameIndex();
        if (name == NOT_EXTENSION || name >= this.headWords.size()) {
            this.release(false);
            return;
        }
        List<String> provided = new ArrayList<>();
        List<String> others = new ArrayList<>();
        for (HeadWord each : this.headWords.subList(name, this.headWords.size())) {
            if (!each.is("CASCADE") && !each.is("RESTRICT")) {
                (this.blanked.contains(each.name()) ? provided : others).add(each.name());
            }
        }
        if (!provided.isEmpty() && !others.isEmpty()) {
            this.refused = RestoreFailure.extensionsMixed(this.statementLine, provided, others);
        }
        this.release(!provided.isEmpty() && others.isEmpty());
    }

    /**
     * @return where the held head's first extension name is (past its words while they do not reach it yet), or
     *         {@link #NOT_EXTENSION}
     */
    private int nameIndex() {
        List<HeadWord> words = this.headWords;
        HeadWord first = words.getFirst();
        int name;
        if (first.is("CREATE") || first.is("DROP") || first.is("ALTER")) {
            name = 1;
        } else if (first.is("COMMENT")) {
            if (words.size() > 1 && !words.get(1).is("ON")) {
                return NOT_EXTENSION;
            }
            name = 2;
        } else {
            return NOT_EXTENSION;
        }
        if (words.size() > name && !words.get(name).is("EXTENSION")) {
            return NOT_EXTENSION;
        }
        name++;
        while (name < words.size() && (words.get(name).is("IF") || words.get(name).is("NOT")
                || words.get(name).is("EXISTS"))) {
            name++;
        }
        return name;
    }

    /** A SET's word read: a value of {@link #STRINGS_SETTING} other than on is refused. */
    private void judgeSetting(@NonNull String upper) {
        if (this.settingStrings) {
            if ("TO".equals(upper)) {
                return;
            }
            this.settingStrings = false;
            String value = upper.toLowerCase(Locale.ROOT);
            if (!STRINGS_ON.contains(value) && !"default".equals(value)) {
                this.refused = RestoreFailure.stringsNotStandard(this.statementLine);
            }
        } else if (STRINGS_SETTING.equals(upper) && (this.identifierCount == 2 || (this.identifierCount == 3
                && ("SESSION".equals(this.previousWord) || "LOCAL".equals(this.previousWord))))) {
            this.settingStrings = true;
        }
    }

    /** A plain or E-string ended: the value of a SET of {@link #STRINGS_SETTING}, or a string naming the setting. */
    private void endString() {
        String text = this.literal.toString().toLowerCase(Locale.ROOT);
        if (this.settingStrings) {
            this.settingStrings = false;
            if (!STRINGS_ON.contains(text) && !"1".equals(text)) {
                this.refused = RestoreFailure.stringsNotStandard(this.statementLine);
            }
        } else if (STRINGS_SETTING.toLowerCase(Locale.ROOT).equals(text)) {
            this.refused = RestoreFailure.stringsNotStandard(this.statementLine);
        }
    }

    private void step(int c) {
        switch (this.state) {
            case NORMAL -> this.normal(c);
            case LINE_COMMENT -> {
                if (c == '\n') {
                    this.state = State.NORMAL;
                    this.normal(c);
                }
            }
            case BLOCK_COMMENT -> this.blockComment(c);
            case SINGLE -> this.single(c);
            case SINGLE_END -> {
                if (c == '\'') {
                    // A doubled quote: the same string goes on.
                    this.keep(this.literal, c, WORD_CHARS + 1);
                    this.state = State.SINGLE;
                } else {
                    this.state = State.NORMAL;
                    this.endString();
                    if (this.refused == null) {
                        this.normal(c);
                    }
                }
            }
            case DOUBLE -> {
                this.countLine(c);
                if (c == '"') {
                    this.state = State.DOUBLE_END;
                } else {
                    this.keep(this.quotedName, c, 64);
                }
            }
            case DOUBLE_END -> {
                if (c == '"') {
                    // A doubled quote: one quote of the same name.
                    this.keep(this.quotedName, c, 64);
                    this.state = State.DOUBLE;
                } else {
                    this.state = State.NORMAL;
                    if (this.head == Head.HOLDING) {
                        this.judgeHead(new HeadWord(this.quotedName.toString(), true));
                    }
                    this.normal(c);
                }
            }
            case DOLLAR_OPEN -> this.dollarOpen(c);
            case DOLLAR -> this.dollar(c);
            case META_NAME -> this.metaName(c);
            case META_ARGS -> {
                if (c == '\n') {
                    this.state = State.NORMAL;
                    this.normal(c);
                }
            }
            case COPY_DATA -> this.copyData(c);
        }
    }

    private void normal(int c) {
        if (this.pendingDash) {
            this.pendingDash = false;
            if (c == '-') {
                this.state = State.LINE_COMMENT;
                return;
            }
            this.start();
        }
        if (this.pendingSlash) {
            this.pendingSlash = false;
            if (c == '*') {
                this.state = State.BLOCK_COMMENT;
                this.commentDepth = 1;
                this.commentPrevious = 0;
                return;
            }
            this.start();
        }
        if (isWordStart(c) || (!this.word.isEmpty() && isWordPart(c))) {
            if (this.word.isEmpty()) {
                this.wordLine = this.line;
                this.wordFirst = !this.statementStarted;
                this.start();
            }
            if (this.word.length() < WORD_CHARS) {
                this.word.append((char) c);
            }
            return;
        }
        if (c == '\'') {
            // E'...' takes backslash escapes; the E is no word of its own.
            boolean escapes = this.word.length() == 1 && (this.word.charAt(0) == 'E' || this.word.charAt(0) == 'e');
            if (escapes) {
                this.word.setLength(0);
            } else {
                this.endWord();
            }
            this.start();
            this.escapeString = escapes;
            this.escaped = false;
            this.literal.setLength(0);
            this.state = State.SINGLE;
            return;
        }
        this.endWord();
        switch (c) {
            case '\n' -> {
                this.line++;
                if (this.pendingCopy) {
                    this.pendingCopy = false;
                    this.copyLine.setLength(0);
                    this.state = State.COPY_DATA;
                }
            }
            case ' ', '\t', '\r', '\f' -> {
                // Space between words.
            }
            case '-' -> {
                this.pendingDash = true;
            }
            case '/' -> {
                this.pendingSlash = true;
            }
            case '"' -> {
                this.start();
                this.quotedName.setLength(0);
                this.state = State.DOUBLE;
            }
            case '$' -> {
                this.start();
                this.tag.setLength(0);
                this.state = State.DOLLAR_OPEN;
            }
            case '\\' -> {
                this.metaName.setLength(0);
                this.metaLine = this.line;
                this.state = State.META_NAME;
            }
            case '(' -> {
                this.start();
                this.parenDepth++;
            }
            case ')' -> {
                this.start();
                if (this.parenDepth > 0) {
                    this.parenDepth--;
                }
            }
            case ';' -> {
                if (this.parenDepth == 0 && this.beginDepth == 0) {
                    this.endStatement();
                }
            }
            default -> this.start();
        }
    }

    /** One word ended: a statement's first word judged, psql's BEGIN ... END depth and COPY FROM STDIN followed. */
    private void endWord() {
        if (this.word.isEmpty()) {
            return;
        }
        String upper = this.word.toString().toUpperCase(Locale.ROOT);
        this.word.setLength(0);
        if (this.head == Head.HOLDING) {
            this.judgeHead(new HeadWord(upper, false));
        }
        if (this.wordFirst) {
            this.firstWord = upper;
            if (TRANSACTION_CONTROL.contains(upper)) {
                this.find(upper, this.wordLine);
                return;
            }
        } else if (this.identifierCount == 1 && "PREPARE".equals(this.firstWord) && "TRANSACTION".equals(upper)) {
            this.find(PREPARE_TRANSACTION, this.wordLine);
            return;
        }
        // psqlscan.l: inside CREATE [OR REPLACE] FUNCTION|PROCEDURE, BEGIN (and CASE within it) opens what END closes.
        if (this.identifierCount < this.identifiers.length && FUNCTION_HEAD.contains(upper)) {
            this.identifiers[this.identifierCount] = Character.toLowerCase(upper.charAt(0));
        }
        this.identifierCount++;
        char[] ids = this.identifiers;
        if (ids[0] == 'c' && (ids[1] == 'f' || ids[1] == 'p'
                || (ids[1] == 'o' && ids[2] == 'r' && (ids[3] == 'f' || ids[3] == 'p'))) && this.parenDepth == 0) {
            switch (upper) {
                case "BEGIN" -> this.beginDepth++;
                case "CASE" -> {
                    if (this.beginDepth >= 1) {
                        this.beginDepth++;
                    }
                }
                case "END" -> {
                    if (this.beginDepth > 0) {
                        this.beginDepth--;
                    }
                }
                default -> {
                    // Any other word.
                }
            }
        }
        if ("COPY".equals(this.firstWord) && "FROM".equals(this.previousWord) && "STDIN".equals(upper)
                && this.parenDepth == 0) {
            this.copyFromStdin = true;
        }
        if ("SET".equals(this.firstWord)) {
            this.judgeSetting(upper);
        }
        this.previousWord = upper;
    }

    private void endStatement() {
        if (this.head == Head.HOLDING) {
            this.judgeWhole();
        }
        if (this.head == Head.BLANKING) {
            this.head = Head.BLANKING_LAST;
        }
        if (this.settingStrings && this.refused == null) {
            // A value this scan does not read, a number: not known to keep the setting on.
            this.refused = RestoreFailure.stringsNotStandard(this.statementLine);
        }
        this.settingStrings = false;
        this.pendingCopy = this.copyFromStdin;
        this.statementStarted = false;
        this.firstWord = null;
        this.previousWord = null;
        this.identifierCount = 0;
        Arrays.fill(this.identifiers, '\0');
        this.parenDepth = 0;
        this.beginDepth = 0;
        this.copyFromStdin = false;
    }

    private void blockComment(int c) {
        this.countLine(c);
        if (this.commentPrevious == '*' && c == '/') {
            this.commentDepth--;
            this.commentPrevious = 0;
            if (this.commentDepth == 0) {
                this.state = State.NORMAL;
            }
        } else if (this.commentPrevious == '/' && c == '*') {
            this.commentDepth++;
            this.commentPrevious = 0;
        } else {
            this.commentPrevious = c;
        }
    }

    private void single(int c) {
        this.countLine(c);
        if (this.escaped) {
            this.escaped = false;
            this.keep(this.literal, c, WORD_CHARS + 1);
        } else if (this.escapeString && c == '\\') {
            this.escaped = true;
        } else if (c == '\'') {
            this.state = State.SINGLE_END;
        } else {
            this.keep(this.literal, c, WORD_CHARS + 1);
        }
    }

    private void dollarOpen(int c) {
        if (isWordStart(c) || (!this.tag.isEmpty() && c >= '0' && c <= '9')) {
            this.tag.append((char) c);
        } else if (c == '$') {
            this.closing = "$" + this.tag + "$";
            this.matched = 0;
            this.state = State.DOLLAR;
        } else {
            // A parameter ($1) or a lone dollar: no quote opened.
            this.state = State.NORMAL;
            this.normal(c);
        }
    }

    private void dollar(int c) {
        this.countLine(c);
        if (c == this.closing.charAt(this.matched)) {
            this.matched++;
            if (this.matched == this.closing.length()) {
                this.state = State.NORMAL;
            }
        } else {
            this.matched = c == '$' ? 1 : 0;
        }
    }

    private void metaName(int c) {
        boolean letter = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
        if (letter) {
            this.metaName.append((char) c);
            if (this.metaName.length() <= WORD_CHARS) {
                return;
            }
        } else if (this.metaName.isEmpty() && c != '\n' && c != ' ' && c != '\t' && c != '\r') {
            // A one-character command: \! \? \. \\ and the like.
            this.metaName.append((char) c);
        }
        String name = this.metaName.toString();
        if (!DUMP_META_COMMANDS.contains(name)) {
            this.find("\\" + name, this.metaLine);
            return;
        }
        this.state = State.META_ARGS;
        if (c == '\n') {
            this.state = State.NORMAL;
            this.normal(c);
        }
    }

    private void copyData(int c) {
        if (c != '\n') {
            if (this.copyLine.length() < 4) {
                this.copyLine.append((char) c);
            }
            return;
        }
        this.line++;
        String text = this.copyLine.toString();
        if (text.equals("\\.") || text.equals("\\.\r")) {
            this.state = State.NORMAL;
        }
        this.copyLine.setLength(0);
    }

    private void countLine(int c) {
        if (c == '\n') {
            this.line++;
        }
    }

    private void find(@NonNull String what, long at) {
        this.refused = RestoreFailure.ownTransaction(what, at);
    }

    /** Appends a character to a text read, up to {@code most} characters. */
    private void keep(@NonNull StringBuilder text, int c, int most) {
        if (text.length() < most) {
            text.append((char) c);
        }
    }

    private static boolean isWordStart(int c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c >= 0x80;
    }

    private static boolean isWordPart(int c) {
        return isWordStart(c) || (c >= '0' && c <= '9') || c == '$';
    }
}
