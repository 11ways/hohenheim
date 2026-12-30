package be.elevenways.hohenheim.cluster;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.hohenheim.cluster.ServerPeopleWords.Word;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.action.ActionStyle;
import be.elevenways.zenit.cms.common.render.action.ActionState.ConfirmationState;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.common.data.DataProvider;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Who sees a linked server, on that server's page, and the questions a change of it asks: the page counts and names
 * whoever is picked on it, so it asks them itself.
 *
 * @param name      the server's name
 * @param own       this server's own name
 * @param kept      whether it is kept to people
 * @param keptSince since when, in words, null for an open one
 * @param people    who sees it alone, the reader first; the reader alone for an open one, whom keeping it starts with
 * @param others    the other administrators: they see an open one, and find nothing of a kept one
 * @param change    the press, posted by the card's own forms
 * @param directory everybody who can be picked
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ServerPeopleCard(@NonNull String name, @NonNull String own, boolean kept, @Nullable Microcopy keptSince,
                               @NonNull List<Person> people, @NonNull List<Person> others,
                               @NonNull InvokeActionState change, @NonNull DataProvider directory) {

    /** The two choices, as the change takes them. */
    public static final String CHOSEN = "chosen";
    public static final String EVERYONE = "everyone";

    /**
     * Somebody the card names.
     *
     * @param id            the account
     * @param name          the person's name
     * @param administrator whether they administer this server
     * @param you           whether it is the reader
     */
    @HawkeyeClass
    public record Person(@NonNull String id, @NonNull String name, boolean administrator, boolean you) {
    }

    public ServerPeopleCard {
        people = List.copyOf(people);
        others = List.copyOf(others);
    }

    /** @return the choice that stands */
    public @NonNull String stands() {
        return this.kept ? CHOSEN : EVERYONE;
    }

    /** @return the name of the hidden field by which a refusal is said in its words, no input page opening */
    public @NonNull String unasked() {
        return CmsConfirmation.UNASKED_FIELD;
    }

    /** @return the name of the hidden field saying yes, for a press that asks no question of its own */
    public @NonNull String yes() {
        return CmsConfirmation.FIELD;
    }

    /**
     * @param listed  the people picked before
     * @param picking the items the picker holds now
     * @return the people of both, each once, without who is on the card already
     */
    @NonNull List<Person> picked(@NonNull List<Person> listed, @NonNull List<Map<String, Object>> picking) {
        Set<String> known = new HashSet<>();
        this.people.forEach(person -> known.add(person.id()));
        listed.forEach(person -> known.add(person.id()));
        List<Person> picked = new ArrayList<>(listed);
        for (Map<String, Object> item : picking) {
            String id = String.valueOf(item.get("value"));
            if (known.add(id)) {
                picked.add(new Person(id, String.valueOf(item.get("textValue")),
                    this.others.stream().anyMatch(other -> other.id().equals(id)), false));
            }
        }
        return picked;
    }

    /**
     * @param choice the choice picked on the screen
     * @param added  the people picked with it
     * @return what is asked before it is posted: who keeps seeing the server and who stops, or who sees it from then
     *         on; null while the choice that stands is kept
     */
    @Nullable ConfirmationState question(@NonNull String choice, @NonNull List<Person> added) {
        if (choice.equals(this.stands())) {
            return null;
        }
        if (this.kept) {
            return asked(words(Word.OPEN), words(Word.OPENED), said(Word.SEEING, this.others), words(Word.OPEN_NOW));
        }
        Set<String> staying = new HashSet<>();
        added.forEach(person -> staying.add(person.id()));
        List<Person> losing = this.others.stream().filter(person -> !staying.contains(person.id())).toList();
        int count = added.size() + this.people.size();
        return asked(words(Word.KEEP).withArg("count", count),
            words(Word.STAYING).withArg("count", added.size()).withArg("people", names(added)),
            said(Word.LOSING, losing), words(Word.KEEP_THESE).withArg("count", count));
    }

    /** @return the word about these people, null for nobody */
    private @Nullable Microcopy said(@NonNull Word word, @NonNull List<Person> people) {
        return people.isEmpty() ? null
            : words(word).withArg("count", people.size()).withArg("people", names(people));
    }

    private static @NonNull ConfirmationState asked(@NonNull Microcopy title, @NonNull Microcopy what,
                                                    @Nullable Microcopy whom, @NonNull Microcopy confirm) {
        return new ConfirmationState(title, whom == null ? what : Microcopy.sentences(List.of(what, whom)), confirm,
            Word.CANCEL.copy(), ActionStyle.PRIMARY, null);
    }

    private static @NonNull String names(@NonNull List<Person> people) {
        return String.join(", ", people.stream().map(Person::name).toList());
    }

    private @NonNull Microcopy words(@NonNull Word word) {
        return word.copy().withArg("name", this.name);
    }
}
