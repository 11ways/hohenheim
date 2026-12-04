package be.elevenways.hohenheim.source;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.zenit.common.edit.EditContext;
import be.elevenways.zenit.common.edit.FieldOption;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Set;

/**
 * The cluster's part of a Git connection pick ({@link GitProviderRefField}): the connections of other servers a
 * person may be offered here, each by its code, and the translation of a picked code into the connection this server
 * stores under it, bringing it here from its home when it holds none yet.
 *
 * AIDEV-NOTE: the field stores the id of a row of this server (its own connection, or the copy it holds of another
 * server's); a code is only ever what a pick posts. A server outside a cluster (the default) offers nothing more and
 * translates no code it does not hold, failing closed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface GitConnectionPicks {

    /**
     * @param heldHere the ids of the connections this server stores that the picker offers already
     * @return the connections of other servers the person may be offered, each valued by its code, none held here
     */
    @NonNull List<FieldOption<Object>> elsewhere(@NonNull EditContext context, @NonNull Set<Integer> heldHere);

    /**
     * @return the id of the connection this server stores under the code, brought here from its home first when it
     *         holds none yet; null for a code naming no Git connection of the cluster
     * @throws be.elevenways.zenit.common.validation.Violations in words when it cannot be brought; nothing changed
     */
    @Nullable Integer resolve(@NonNull String code, @Nullable EditContext context);

    /** @return what the pick says under itself on the record: a connection its home deleted; null for nothing */
    @Nullable Microcopy note(@NonNull Object record);

    /** A server outside a cluster: nothing more to offer, no code to bring. */
    GitConnectionPicks ALONE = new GitConnectionPicks() {
        @Override
        public @NonNull List<FieldOption<Object>> elsewhere(@NonNull EditContext context,
                                                            @NonNull Set<Integer> heldHere) {
            return List.of();
        }

        @Override
        public @Nullable Integer resolve(@NonNull String code, @Nullable EditContext context) {
            return null;
        }

        @Override
        public @Nullable Microcopy note(@NonNull Object record) {
            return null;
        }
    };

    /** The install's picks, installed once at its boot. */
    PlatformSeam<GitConnectionPicks> SEAM = PlatformSeam.withDefault(GitConnectionPicks.class, ALONE);
}
