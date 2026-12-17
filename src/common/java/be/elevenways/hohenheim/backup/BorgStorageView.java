package be.elevenways.hohenheim.backup;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.secret.SecretRef;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A Borg repository's page (board FO144 3a to 3c): the repository, what it holds, what uses it and, to an
 * administrator, its key and passphrase behind a recorded press.
 *
 * @param added      "Borg repository, added by Mira Voss on 02-11-2026"
 * @param silent     that the repository has not answered since a time, null while it answers
 * @param repository the Repository card's facts, in the board's order
 * @param holds      what the repository stores, said as not read yet before its first whole read
 * @param holdsLine  how many backups of how much app data that is, null before a whole read said both
 * @param held       the Holds card's facts under the figure
 * @param users      the apps and databases that keep backups here, empty for none
 * @param key        the Repository key panel, null for a reader who may not be shown it
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@HawkeyeClass
public record BorgStorageView(@NonNull Microcopy added, @Nullable Microcopy silent, @NonNull List<Fact> repository,
                              @NonNull Microcopy holds, @Nullable Microcopy holdsLine, @NonNull List<Fact> held,
                              @NonNull List<User> users, @Nullable Key key) {

    /**
     * One fact of a card.
     *
     * @param mono   whether its value is read as typed (an address, a key's fingerprint)
     * @param detail a muted line under the value, null for none
     */
    @HawkeyeClass
    public record Fact(@NonNull Microcopy label, @NonNull Microcopy value, boolean mono, @Nullable Microcopy detail) {
    }

    /**
     * An app or a database that keeps backups here.
     *
     * @param href   its page, empty for a reader who may not open it
     * @param kind   "App", "Database"
     * @param keeps  "17 backups"
     * @param newest when its newest complete backup here was made, null for none
     */
    @HawkeyeClass
    public record User(@NonNull String key, @NonNull String name, @NonNull String href, @NonNull Microcopy kind,
                       @NonNull Microcopy keeps, @Nullable Microcopy newest) {
    }

    /**
     * The Repository key panel.
     *
     * @param passphrase the passphrase's reveal
     * @param key        the repository key's reveal
     * @param sheet      the sheet's download, recorded as a showing of both
     * @param neverShown whether nobody has been shown the passphrase yet (3c)
     * @param lastShown  "Last shown 02-11-2026 21:08 to Mira Voss.", null before the first showing
     * @param shownTo    what stands under the shown key: to whom, and that it is recorded
     */
    @HawkeyeClass
    public record Key(@NonNull SecretRef passphrase, @NonNull SecretRef key, @NonNull String sheet,
                      boolean neverShown, @Nullable Microcopy lastShown, @NonNull Microcopy shownTo) {
    }
}
