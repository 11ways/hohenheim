package be.elevenways.hohenheim.server.database;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.OutputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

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
 * read as a statement. It assumes standard_conforming_strings on, which pg_dump has written since 9.1: a backslash
 * ends no plain string.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class PsqlInputScan extends OutputStream {

    /** The statements whose first word ends or opens a transaction; PREPARE only as PREPARE TRANSACTION. */
    private static final Set<String> TRANSACTION_CONTROL = Set.of("BEGIN", "COMMIT", "END", "ROLLBACK", "ABORT",
        "START");

    /** The meta-commands pg_dump writes itself, which act on psql's own state alone. */
    private static final Set<String> DUMP_META_COMMANDS = Set.of("restrict", "unrestrict");

    /** The words psqlscan.l reads a statement's head by, to know a CREATE [OR REPLACE] FUNCTION or PROCEDURE. */
    private static final Set<String> FUNCTION_HEAD = Set.of("CREATE", "OR", "REPLACE", "FUNCTION", "PROCEDURE");

    /** How much of a word is kept: every keyword this scan reads is shorter. */
    private static final int WORD_CHARS = 32;

    private enum State {
        NORMAL, LINE_COMMENT, BLOCK_COMMENT, SINGLE, SINGLE_END, DOUBLE, DOLLAR_OPEN, DOLLAR, META_NAME, META_ARGS,
        COPY_DATA
    }

    private @NonNull State state = State.NORMAL;
    private long line = 1;
    private @Nullable String found;
    private long foundLine;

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

    /** @return the refusal of what the dump runs that breaks its load's transaction, null while it runs nothing such */
    public @Nullable RestoreFailure refusal() {
        return this.found == null ? null : RestoreFailure.ownTransaction(this.found, this.foundLine);
    }

    @Override
    public void write(int b) {
        if (this.found == null) {
            this.step(b & 0xFF);
        }
    }

    @Override
    public void write(byte @NonNull [] bytes, int offset, int length) {
        for (int i = offset; i < offset + length && this.found == null; i++) {
            this.step(bytes[i] & 0xFF);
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
                    this.state = State.SINGLE;
                } else {
                    this.state = State.NORMAL;
                    this.normal(c);
                }
            }
            case DOUBLE -> {
                this.countLine(c);
                if (c == '"') {
                    this.state = State.NORMAL;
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
            this.statementStarted = true;
        }
        if (this.pendingSlash) {
            this.pendingSlash = false;
            if (c == '*') {
                this.state = State.BLOCK_COMMENT;
                this.commentDepth = 1;
                this.commentPrevious = 0;
                return;
            }
            this.statementStarted = true;
        }
        if (isWordStart(c) || (!this.word.isEmpty() && isWordPart(c))) {
            if (this.word.isEmpty()) {
                this.wordLine = this.line;
                this.wordFirst = !this.statementStarted;
                this.statementStarted = true;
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
            this.statementStarted = true;
            this.escapeString = escapes;
            this.escaped = false;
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
                this.statementStarted = true;
                this.state = State.DOUBLE;
            }
            case '$' -> {
                this.statementStarted = true;
                this.tag.setLength(0);
                this.state = State.DOLLAR_OPEN;
            }
            case '\\' -> {
                this.metaName.setLength(0);
                this.metaLine = this.line;
                this.state = State.META_NAME;
            }
            case '(' -> {
                this.statementStarted = true;
                this.parenDepth++;
            }
            case ')' -> {
                this.statementStarted = true;
                if (this.parenDepth > 0) {
                    this.parenDepth--;
                }
            }
            case ';' -> {
                if (this.parenDepth == 0 && this.beginDepth == 0) {
                    this.endStatement();
                }
            }
            default -> this.statementStarted = true;
        }
    }

    /** One word ended: a statement's first word judged, psql's BEGIN ... END depth and COPY FROM STDIN followed. */
    private void endWord() {
        if (this.word.isEmpty()) {
            return;
        }
        String upper = this.word.toString().toUpperCase(Locale.ROOT);
        this.word.setLength(0);
        if (this.wordFirst) {
            this.firstWord = upper;
            if (TRANSACTION_CONTROL.contains(upper)) {
                this.find(upper, this.wordLine);
                return;
            }
        } else if (this.identifierCount == 1 && "PREPARE".equals(this.firstWord) && "TRANSACTION".equals(upper)) {
            this.find("PREPARE TRANSACTION", this.wordLine);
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
        this.previousWord = upper;
    }

    private void endStatement() {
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
        } else if (this.escapeString && c == '\\') {
            this.escaped = true;
        } else if (c == '\'') {
            this.state = State.SINGLE_END;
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
        this.found = what;
        this.foundLine = at;
    }

    private static boolean isWordStart(int c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c >= 0x80;
    }

    private static boolean isWordPart(int c) {
        return isWordStart(c) || (c >= '0' && c <= '9') || c == '$';
    }
}
