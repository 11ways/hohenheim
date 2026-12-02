package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.instance.InstanceFigures;
import be.elevenways.hohenheim.server.instance.PublishedPortProbe;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.Secret;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A protocol Hohenheim speaks to a running server to ask it something, registered in {@link GameAsks}: a package's
 * asks name one, so a new protocol is one registered class and a new game is a new document.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface GameAsk {

    /** @return the id a package names it by */
    @NonNull Identifier id();

    /** @return the protocol in words, as a template's Game page names it */
    @NonNull Microcopy label();

    /**
     * @return true when a fact is asked by a line ({@code send}) and read from its text answer, false when the
     *         protocol answers one structured value its facts {@code read} a path of
     */
    boolean asksLines();

    /** @return whether it asks on one of the app's published ports, which its asks must name; false for none */
    default boolean onPort() {
        return true;
    }

    /**
     * @return whether a fact asked by it must declare the pattern its value is read by: the answer is text the server
     *         says among everything else it says, which only a pattern tells apart
     */
    default boolean needsPattern() {
        return false;
    }

    /** @return the settings a package may declare on an ask of this protocol */
    @NonNull Set<String> settings();

    /**
     * @return the settings whose value names an app variable holding a secret (a password, a token), read from the
     *         app's variables when asked and never written in the document
     */
    @NonNull Set<String> variableSettings();

    /** @return whether a plain setting may hold the value; judged when the package is saved */
    default boolean admits(@NonNull String setting, @NonNull String value) {
        return true;
    }

    /**
     * @return whether a fact asked by it may send {@code line}, beyond being one line: a file's path inside its
     *         folder; judged when the package is saved
     */
    default boolean admitsLine(@NonNull String line) {
        return true;
    }

    /** @return why a fact asked by it on no port went untold when nothing came back; asked only when not onPort */
    default InstanceFigures.@NonNull Why silence() {
        return InstanceFigures.Why.NO_CONSOLE_ANSWER;
    }

    /** @return how a fact sending {@code line} is asked, as a template's Game page says it ("RCON, sending list") */
    default @NonNull Microcopy saysLine(@NonNull String line) {
        return HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_asked_line").withArg("ask", this.label())
            .withArg("line", line);
    }

    /**
     * @return how an ask of this protocol asks, in words, as a template's Game page says it: its port and how often,
     *         a secret named by the app variable holding it, never by its value
     */
    default @NonNull Microcopy says(GamePackage.@NonNull Ask ask) {
        String variable = this.variableSettings().stream().map(ask.settings()::get).filter(Objects::nonNull)
            .findFirst().orElse(null);
        return (variable == null ? HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_ask_on")
            : HohenheimMicrocopy.INSTANCE_TEMPLATE.of("game_page_ask_on_password").withArg("variable", variable))
            .withArg("port", String.valueOf(ask.port())).withArg("every", ask.every());
    }

    /**
     * Whether this asking can be made at all: false when something it needs before sending a line is missing (a
     * password, the port), so nothing would be sent.
     */
    default boolean canAsk(@NonNull Asking asking) {
        return true;
    }

    /**
     * Asks once; every failure, a malformed answer included, is no answer.
     *
     * @return null when the server did not answer
     */
    @Nullable Answer ask(@NonNull Asking asking);

    /**
     * One asking of one ask.
     *
     * @param port     the host port it asks on, null for a protocol not {@link #onPort}
     * @param settings the ask's plain settings, as declared
     * @param secrets  the values of the settings naming an app variable, by setting
     * @param lines    the lines to send, one answer each, for a protocol that {@link #asksLines}
     * @param patterns every pattern the asked facts are read by, each once: a protocol reading text among other
     *                 output waits until each finds its answer
     * @param within   how long the asking may take, connect and answer together
     */
    record Asking(int instanceId, @NonNull PublishedPortProbe lane, @Nullable Integer port,
                  @NonNull Map<String, String> settings, @NonNull Map<String, Secret> secrets,
                  @NonNull List<String> lines, @NonNull List<Pattern> patterns, @NonNull Duration within) {
    }

    /**
     * What one asking answered.
     *
     * @param structure the structured answer, null for a protocol that {@link #asksLines}
     * @param lines     each sent line's answer, in order, null for a line that got none whole while others did; empty
     *                  for a structured answer
     */
    record Answer(@Nullable Map<String, Object> structure, @NonNull List<@Nullable String> lines) {
    }
}
