package be.elevenways.hohenheim.server.runtime;

import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * A group a guest's own database holds for a shared folder it writes in: the folder's number, under the name Hohenheim
 * gives it there (SharedFolders.guestGroupName).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record GuestGroup(int number, @NonNull String name) {

    /** The prefix of every name Hohenheim gives such a group: a group of the guest's so named is Hohenheim's to remove. */
    public static final String PREFIX = "hohenheim-";
}
