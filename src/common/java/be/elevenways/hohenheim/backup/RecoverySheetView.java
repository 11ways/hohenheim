package be.elevenways.hohenheim.backup;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.secret.SecretRef;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * A server's recovery sheet: what a person needs to bring it back on another machine once it is gone.
 *
 * @param warnings what makes the sheet of little or no use now (no archive, its storage on the server itself)
 * @param facts    where its storage is and what its newest recovery archive is
 * @param secrets  the storage's keys, each behind a recorded press; empty where this reader's Hohenheim holds none
 * @param keyNote  what is said of the key beside them, or in their place
 * @param steps    what to do, in order; empty while there is nothing to bring it back from
 * @param download the sheet as one file with its keys, recorded as a showing of them; null where it holds none
 * @param kept     who said they kept it and when, null while nobody did since it last changed
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@HawkeyeClass
public record RecoverySheetView(@NonNull List<Microcopy> warnings, @NonNull List<Fact> facts,
                                @NonNull List<Secret> secrets, @Nullable Microcopy keyNote,
                                @NonNull List<Step> steps, @Nullable String download, @Nullable Microcopy kept) {

    /** One fact, its value as it is typed. */
    @HawkeyeClass
    public record Fact(@NonNull Microcopy label, @NonNull Microcopy value) {
    }

    /** One key of the storage, by its setting's label. */
    @HawkeyeClass
    public record Secret(@NonNull Microcopy label, @NonNull SecretRef ref) {
    }

    /**
     * One step.
     *
     * @param commands the lines to type, null for none
     * @param after    what to know of them, null for nothing
     */
    @HawkeyeClass
    public record Step(@NonNull Microcopy title, @NonNull Microcopy text, @Nullable String commands,
                       @Nullable Microcopy after) {
    }
}
