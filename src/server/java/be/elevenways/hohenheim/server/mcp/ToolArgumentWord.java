package be.elevenways.hohenheim.server.mcp;

import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * THE argument names the board's words (FO137) gave Hohenheim's tools, each with the name a call may still give, which
 * answers as the new one and is said once ({@code McpCodeTool.Builder#formerArgument}).
 *
 * AIDEV-NOTE: "address" is two members' word: the name a site's argument has now, and the name a hostname's argument
 * had before. A tool takes one of them, never both, so a call giving "address" is never read twice.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public enum ToolArgumentWord {

    /** The machine an app, database or stack runs on (a record SR). */
    SERVER("server", "host"),
    /** Every machine a project's new apps are placed on. */
    SERVERS("servers", "hosts"),
    /** A site (a record S). */
    ADDRESS("address", "site"),
    /** One hostname of a site (a record D). */
    HOSTNAME("hostname", "address"),
    /** A DNS zone (a record Z). */
    DOMAIN("domain", "dns_zone"),
    /** A database server (a record DE). */
    DATABASE_SERVER("database_server", "database_engine"),
    /** An account on Hohenheim's own machine (a record SU). */
    SERVER_ACCOUNT("server_account", "host_account"),
    /** The most sites an owner or project holds. */
    MAX_ADDRESSES("max_addresses", "max_sites");

    private final String word;
    private final String former;

    ToolArgumentWord(@NonNull String word, @NonNull String former) {
        this.word = word;
        this.former = former;
    }

    /** @return the argument's name */
    public @NonNull String word() {
        return this.word;
    }

    /** @return the name the argument had before, which still answers */
    public @NonNull String former() {
        return this.former;
    }
}
