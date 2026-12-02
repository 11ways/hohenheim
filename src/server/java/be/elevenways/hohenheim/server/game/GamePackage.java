package be.elevenways.hohenheim.server.game;

import be.elevenways.hohenheim.server.instance.EnvironmentWhen;
import be.elevenways.hohenheim.server.instance.OwnedFilePart;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a game package declares, read from its document by {@link GamePackages#parse}: how the server is asked, the
 * facts it tells, the actions sent to it, the cards its app's Play tab draws, and, for a proxy or a server behind one,
 * where the proxy keeps its backends and how a backend takes the proxy's forwarding secret. Nothing here names a game.
 *
 * @param text        the document as its author wrote it, which an export hands back unchanged
 * @param name        the package's own name, the author's words
 * @param headline    the count fact the app's overview and list say, null for none
 * @param asks        the ways of asking, by name, in document order
 * @param facts       the facts, by name, in document order
 * @param actions     the actions, by name, in document order
 * @param cards       the Play tab's cards, in order
 * @param lists       the Players tab's lists, by name, in document order; none draws no Players tab
 * @param commands    the actions Play offers as buttons by the console, in order; each asks at most one input
 * @param proxy       the config file of a proxy that takes backends, null for an app that is no proxy
 * @param proxySecret how a server behind a proxy takes the proxy's forwarding secret, the first that holds for how
 *                    it runs; empty for one that declares no way
 * @param files       the parts of the app's own config files that are Hohenheim's ({@code "files"}), in document
 *                    order; the proxy's file is not among them ({@link #ownedParts})
 * @param basis       what it builds on and what it declares over that, null for a package building on none
 * @param snapshot    how its server is held still for a snapshot of its folders, null for a package that says
 *                    nothing of it (the app is then stopped for the snapshot's instant)
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record GamePackage(@NonNull String text, @NonNull String name, @Nullable String headline,
                          @NonNull Map<String, Ask> asks, @NonNull Map<String, Fact> facts,
                          @NonNull Map<String, Action> actions, @NonNull List<Card> cards,
                          @NonNull Map<String, PlayerList> lists, @NonNull List<String> commands,
                          @Nullable ProxyConfigFile proxy, @NonNull List<SecretWay> proxySecret,
                          @NonNull List<OwnedFilePart> files, @Nullable Basis basis, @Nullable Snapshot snapshot) {

    /**
     * How the server is held still for a snapshot of its folders: lines that pause its writing before the snapshot
     * and resume it after, sent through the console's writer (an action's lane).
     *
     * AIDEV-NOTE: an empty {@code before} says the server needs no pause (it writes nothing that a snapshot could
     * tear): the snapshot is taken as it runs. A package saying nothing at all is no such statement.
     *
     * @param before the lines sent before the snapshot, in order
     * @param after  the lines sent after it, in order, also when the snapshot or the backup failed
     * @param waitFor what the server says once the {@code before} lines took effect, null to wait for nothing
     * @param within how long the {@code wait} may take before the snapshot is refused
     */
    public record Snapshot(@NonNull List<String> before, @NonNull List<String> after, @Nullable Pattern waitFor,
                           @NonNull Duration within) {

        /** @return whether the server's writing is paused for the snapshot, rather than read as it runs */
        public boolean pauses() {
            return !this.before.isEmpty();
        }
    }

    /** @return every part of the app's config files Hohenheim owns: the proxy's tables first, then {@link #files} */
    public @NonNull List<OwnedFilePart> ownedParts() {
        List<OwnedFilePart> parts = new ArrayList<>();
        if (this.proxy != null) {
            parts.add(this.proxy.part());
        }
        parts.addAll(this.files);
        return List.copyOf(parts);
    }

    /**
     * One way a server behind a proxy takes the proxy's forwarding secret: the app variable it is handed in, while
     * the app's environment holds what {@code when} names.
     *
     * @param when     what the app's environment must hold for it
     * @param variable the app variable the secret is handed in (the template's file or environment reads it)
     * @param label    the author's words saying how the server takes it, told when it is handed
     */
    public record SecretWay(@NonNull EnvironmentWhen when, @NonNull String variable, @NonNull String label) {

        /** @return whether the environment the app starts with holds what this way names */
        public boolean holdsFor(@NonNull Map<String, String> environment) {
            return this.when.holdsFor(environment);
        }
    }

    /** @return the way a server whose environment is {@code environment} takes the secret, null for none */
    public @Nullable SecretWay secretWayFor(@NonNull Map<String, String> environment) {
        return this.proxySecret.stream().filter(way -> way.holdsFor(environment)).findFirst().orElse(null);
    }

    /**
     * What a package builds on ({@code "extends"}) and what it declares over it.
     *
     * @param parent     the parent as the package names it (a starter's name or a template's code)
     * @param parentName the parent package's own name
     * @param added      the entries it declares that its parent has not, each {@code section.name} (a card by its
     *                   title, a quick command by its action)
     * @param changed    the entries it declares in its parent's place, spelled alike
     */
    public record Basis(@NonNull String parent, @NonNull String parentName, @NonNull Set<String> added,
                        @NonNull Set<String> changed) {

        /** @return how this package marks {@code section.name} over its parent, null for its parent's own */
        public @Nullable Mark markOf(@NonNull String section, @NonNull String name) {
            String entry = section + "." + name;
            return this.added.contains(entry) ? Mark.ADDED : this.changed.contains(entry) ? Mark.CHANGED : null;
        }
    }

    /** How a package building on another marks one of its entries. */
    public enum Mark {
        ADDED,
        CHANGED
    }

    /**
     * One way of asking the running server.
     *
     * @param protocol  the registered protocol that asks
     * @param port      the name of the app's published port it asks on, null for a protocol that asks on none
     * @param every     how long an answer stands before it is asked again
     * @param settings  the protocol's own settings, as declared; a setting the protocol reads as a variable NAME holds
     *                  the name, never the value
     */
    public record Ask(@NonNull String name, @NonNull GameAsk protocol, @Nullable String port, @NonNull Duration every,
                      @NonNull Map<String, String> settings) {
    }

    /**
     * One fact the server tells.
     *
     * @param type    how its answer reads as a value
     * @param label   the author's words for it
     * @param ask     the {@link Ask} it is read from
     * @param read    the path into a structured answer, null when it is read from a line's answer
     * @param maximum the path to the most it can be, for a count; null for none
     * @param send    the line sent for it, null when it is read from a structured answer
     * @param pattern the pattern whose first group is the value and whose optional second group the maximum, null when
     *                the whole answer is the value or it is read from a structured answer
     * @param each    whether every match of the pattern is one entry (its first group), for an answer listing names
     *                in sentences of their own rather than after one colon
     */
    public record Fact(@NonNull String name, @NonNull GameFactType type, @NonNull String label, @NonNull String ask,
                       @Nullable String read, @Nullable String maximum, @Nullable String send,
                       @Nullable Pattern pattern, boolean each) {
    }

    /**
     * One action: a line sent to the server, its holes filled from typed inputs.
     *
     * @param label   the author's words for it
     * @param send    the line, holes named after its inputs ({@code {player}}, {@code {text}})
     * @param inputs  what it asks for, by kind, in order
     * @param right   the capability a sender needs
     * @param confirm whether it destroys something, so it is confirmed before it runs
     */
    public record Action(@NonNull String name, @NonNull String label, @NonNull String send,
                         @NonNull Map<GameInputKind, Input> inputs, @NonNull String right, boolean confirm) {
    }

    /**
     * One input of an action.
     *
     * @param label    the author's words for it
     * @param optional whether the line may be sent without it
     */
    public record Input(@NonNull String label, boolean optional) {
    }

    /**
     * One card of the Play tab.
     *
     * @param widget  the registered widget type that draws it
     * @param title   the author's words over it
     * @param facts   the facts it shows, in order
     * @param actions the actions it offers, in order
     */
    public record Card(@NonNull Identifier widget, @NonNull String title, @NonNull List<String> facts,
                       @NonNull List<String> actions) {
    }

    /**
     * One list of the Players tab: the names a players fact holds, each with a menu of actions.
     *
     * @param label   the author's words for it
     * @param fact    the players fact whose names are its rows
     * @param actions the actions each row's menu offers, each filling the player alone
     * @param add     the action its own field sends with a typed name ("add to whitelist"), null for none
     * @param side    whether it stands in the card beside the main one instead of being a view of the main one
     * @param columns the facts each row shows a column of beside the player ("online for", "operator"), in order,
     *                at most one per fact type ({@link GameFactType#playerColumn})
     * @param toggle  the switch the list stands under (the whitelist on or off), null for none
     */
    public record PlayerList(@NonNull String name, @NonNull String label, @NonNull String fact,
                             @NonNull List<String> actions, @Nullable String add, boolean side,
                             @NonNull List<String> columns, @Nullable ListSwitch toggle) {
    }

    /**
     * The switch of a list: a switch fact saying whether it is on, and the actions turning it on and off.
     *
     * @param fact the switch fact its state is read from
     * @param on   the action that turns it on
     * @param off  the action that turns it off
     */
    public record ListSwitch(@NonNull String fact, @NonNull String on, @NonNull String off) {
    }

    /** @return the facts read from one ask, in document order */
    public @NonNull List<Fact> factsOf(@NonNull String askName) {
        return this.facts.values().stream().filter(fact -> fact.ask().equals(askName)).toList();
    }

    /**
     * @return whether only the Players tab's lists show the fact (their rows, a column of them, their switch), so a
     *         round asks it only while someone has that tab open; a fact the headline or a card shows is asked
     *         whenever the app is watched
     */
    public boolean listOnly(@NonNull String fact) {
        if (fact.equals(this.headline) || this.cards.stream().anyMatch(card -> card.facts().contains(fact))) {
            return false;
        }
        return this.lists.values().stream().anyMatch(list -> list.fact().equals(fact) || list.columns().contains(fact)
            || list.toggle() != null && list.toggle().fact().equals(fact));
    }

    /** @return the list that stands beside the main card, null for none */
    public @Nullable PlayerList sideList() {
        return this.lists.values().stream().filter(PlayerList::side).findFirst().orElse(null);
    }

    /** @return the lists the main card switches between, in document order */
    public @NonNull List<PlayerList> mainLists() {
        return this.lists.values().stream().filter(list -> !list.side()).toList();
    }
}
