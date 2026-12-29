package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.common.live.Live;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.plumage.component.StateProgress;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A server's System tab (board FO282) as its one live part, every word already in the reader's language.
 *
 * @param check    the heading's "Look for updates", null for a reader who may not
 * @param verdict  what its state asks, null while an install runs
 * @param running  the install going on, null when none
 * @param notes    what is wrong beside the verdict, one line each
 * @param nightly  the nightly switch, null where its server could not be asked
 * @param groups   the updates that wait, the security ones first
 * @param allUrl   the page of every installed package, null where they cannot be read
 * @param allLabel "All 1 412 installed packages"
 * @param lately   the newest installs and changes, newest first
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record SystemCard(@Nullable InvokeActionState check, @Nullable Verdict verdict, @Nullable Running running,
                         List<Note> notes, @Nullable Nightly nightly, List<WaitingGroup> groups,
                         @Nullable String allUrl, String allLabel, List<Past> lately) {

    /**
     * @param action  the one button it asks for, null for none
     * @param second  a last resort beside it, null for none
     * @param effects what the button does, read from the server after the page stands; null where nothing is asked
     */
    @HawkeyeClass
    public record Verdict(String key, String icon, BadgeVariant variant, String title, String under,
                          @Nullable InvokeActionState action, @Nullable InvokeActionState second, Proof proof,
                          @Nullable Live<InstallEffects> effects) {
    }

    /** What an install does, or in {@code trouble} why the server did not say. */
    @HawkeyeClass
    public record InstallEffects(List<Effect> lines, @Nullable String trouble) {
    }

    @HawkeyeClass
    public record Effect(String icon, String words) {
    }

    /**
     * @param asOf   when it stood so, for one that does not move here (a managed server's); empty for one that does
     * @param runUrl the run's own page, null where none is kept here
     */
    @HawkeyeClass
    public record Running(String title, String lead, String asOf, @Nullable String runUrl, List<Step> steps) {
    }

    /** @param state how far it is, in a word */
    @HawkeyeClass
    public record Step(String key, String label, String meta, String icon, BadgeVariant variant,
                       StateProgress progress, String state) {
    }

    @HawkeyeClass
    public record Note(String key, String title, String detail) {
    }

    /**
     * @param press where the switch and its hour are posted, empty for a reader who may not change them
     * @param time  the hour, HH:mm
     * @param note  what it leaves to a person
     * @param proof what a press posts beside its own words
     */
    @HawkeyeClass
    public record Nightly(boolean on, String press, String time, String note, Proof proof) {
    }

    /**
     * @param lead    what installing them does to the apps where their names say it, else empty
     * @param effects the same rehearsed by the server, null where the lead or the verdict says it
     * @param every   what {@code more} draws, which is empty when the first are all
     */
    @HawkeyeClass
    public record WaitingGroup(String key, String title, long count, String lead, @Nullable InvokeActionState action,
                               Proof proof, @Nullable Live<InstallEffects> effects, List<WaitingUpdate> first,
                               List<WaitingUpdate> every, String more) {
    }

    @HawkeyeClass
    public record WaitingUpdate(String name, String what, String now, String next, boolean restart, boolean held) {
    }

    /** @param badge the word for one that went wrong or whose end is not known, empty for any other */
    @HawkeyeClass
    public record Past(String title, String badge, BadgeVariant tone, String meta, @Nullable String runUrl) {
    }

    /** The field that tells an invoke its input was filled in on the tab, so it asks nothing again, and its value. */
    @HawkeyeClass
    public record Proof(String field, String value) {

        public static final Proof PLAIN = new Proof(CmsConfirmation.FIELD, CmsConfirmation.PLAIN_PROOF);
    }
}
