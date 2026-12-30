package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.server.host.AccessWalk;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Collection;
import java.util.Set;
import java.util.TreeSet;

/**
 * Who the entries of a shared folder name in their access: the folder's groups, and the user of each program writing
 * in it that holds none of them.
 *
 * AIDEV-NOTE: its user and never its group: the group of a program in none of the folder's is often one of the
 * machine's own (Jellyfin on Gobelijn ran as 8001:100, and 100 is Debian's "users"), and naming it would let everyone
 * in it change the folder; a user is that program alone. A program holding one of the folder's groups needs no name of
 * its own, as every entry names all of them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record FolderNames(@NonNull Set<Integer> groups, @NonNull Set<Long> users) {

    /** Nobody is known to be named. */
    public static final FolderNames NONE = new FolderNames(Set.of(), Set.of());

    static @NonNull FolderNames of(@NonNull Collection<Integer> groups, @NonNull Collection<Long> users) {
        return new FolderNames(new TreeSet<>(groups), new TreeSet<>(users));
    }

    /** @return the walk that names these users and takes the names of {@code leaving} off */
    AccessWalk.@NonNull Users walked(@NonNull Set<Long> leaving) {
        return new AccessWalk.Users(this.users, leaving);
    }
}
