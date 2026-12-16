package be.elevenways.hohenheim.host;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.render.action.InvokeActionState;
import be.elevenways.zenit.cms.common.render.action.PageFormState;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * Making a pool on a server's page (board FO184 screens 1 and 2), every line said by the server: the choice of its kind,
 * and a pool of drives as they are from the last reading of the drives.
 *
 * @param kinds  the choice of a kind (screen 1), null on a kind's own page
 * @param drives the page of a pool of drives as they are (screen 2), null on the choice
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record MakePoolView(@Nullable Kinds kinds, @Nullable Drives drives) {

    /**
     * The choice of a kind.
     *
     * @param kinds  every kind this build knows, in the registry's order
     * @param chosen the kind chosen at first: the first that is made here
     * @param action where Continue goes, with the kind chosen
     * @param cancel where Cancel goes back to: the server's page
     */
    @HawkeyeClass
    public record Kinds(@NonNull List<Kind> kinds, @NonNull String chosen, @NonNull String action,
                        @NonNull String cancel) {
    }

    /**
     * One kind of pool, its words its type's own facts; the card's own words in the reader's language.
     *
     * @param token      its stored token, the choice's value
     * @param protects   what it protects against
     * @param takes      what it does with the drives it takes
     * @param notMadeHere why it is not chosen here, null where it is
     */
    @HawkeyeClass
    public record Kind(@NonNull String token, @NonNull String name, @NonNull String protects,
                       @NonNull Microcopy takes, @Nullable String notMadeHere) {
    }

    /**
     * A pool of drives as they are, before it is made.
     *
     * @param read     Read the drives, or read them again: the slow run that walks every file; null where withheld
     * @param reading  what the page holds: that the drives are not read yet and what reading them takes, or when they
     *                 were read
     * @param toggleAll this page with every drive that may be taken ticked, or none when all are
     * @param drives   every drive the pool may take, as read; empty before a reading
     * @param ticked   how many of them are ticked
     * @param selection the header's tick of them all: none, some or all of those that may be ticked
     * @param pool     the pool of the drives ticked, null before a reading
     * @param folders  the top folders of the drives ticked
     * @param becomes  what they become, null before a reading
     * @param onTwoDrives the paths on two of the drives ticked with other content, null for none
     * @param inNoFolder  the files beside the folders, null for none
     * @param make     the name and Make, the operation's own form; null before a reading
     * @param cancel   where Cancel goes back to: the server's page
     */
    @HawkeyeClass
    public record Drives(@Nullable InvokeActionState read, @NonNull Microcopy reading, @NonNull String toggleAll,
                         @NonNull List<Drive> drives, int ticked, @NonNull String selection, @Nullable Pool pool,
                         @NonNull List<Folder> folders, @Nullable Microcopy becomes, @Nullable Microcopy onTwoDrives,
                         @Nullable Microcopy inNoFolder, @Nullable PageFormState make, @NonNull String cancel) {
    }

    /**
     * One drive as read.
     *
     * @param bay     where it was last seen, as the server's drives table words it ("Not known" where nowhere)
     * @param size    the whole drive's size, null where it was not read
     * @param label   its filesystem's label, null for none
     * @param files   what its filesystem holds, null for none read
     * @param ticked  whether the pool takes it
     * @param toggle  this page with its tick changed, null where it cannot be ticked
     * @param refused why it cannot be ticked, null where it can
     */
    @HawkeyeClass
    public record Drive(@NonNull String serial, @NonNull Microcopy bay, @Nullable Microcopy size,
                        @Nullable String label, @Nullable Microcopy files, boolean ticked, @Nullable String toggle,
                        @Nullable Microcopy refused) {
    }

    /**
     * The pool of the drives ticked.
     *
     * @param count    how many drives, and that nothing is touched yet
     * @param size     its room
     * @param files    as one pool: its files and what is free
     * @param keeps    that every drive keeps its files where they are
     * @param protects what it protects against: its kind's own fact
     */
    @HawkeyeClass
    public record Pool(@NonNull Microcopy count, @NonNull Microcopy size, @NonNull Microcopy files,
                       @NonNull Microcopy keeps, @NonNull Microcopy protects) {
    }

    /**
     * One folder found.
     *
     * @param files what it holds on the drives ticked
     * @param by    who writes it
     */
    @HawkeyeClass
    public record Folder(@NonNull String name, @NonNull Microcopy files, @NonNull Microcopy by) {
    }
}
