package be.elevenways.hohenheim.shared;

import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * How another machine gives out the folder a shared folder lives on (SharedFolderModel.REMOTE_KIND), one member of
 * {@link RemoteFolderKinds}: its words, the versions it is offered in, whether it signs in, whose numbers its writes
 * carry and what its mount hands the privileged helper.
 *
 * AIDEV-NOTE: the strict shape of every argument is the helper's remote-mount arm alone (the one place a root mount is
 * decided); a member only puts the stored values in the arm's order, and the helper's refusal reaches the operator in
 * words (SharedFolders). A member's password never is an argument: RemoteMounts hands it on stdin.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface RemoteFolderKind {

    /** @return the stored {@code remote_kind} token, and the kind argument of the helper's arm */
    @NonNull String token();

    /** @return its name on the make form's card: "NFS" */
    @NonNull Microcopy label();

    /** @return what it means, under its name: "It allows this server by its address." */
    @NonNull Microcopy description();

    /** @return the versions it is offered in, the first the default */
    @NonNull List<String> versions();

    /** @return the program the server mounts it with, as ServerPrograms declares it: "mount.nfs" */
    @NonNull String mountProgram();

    /** @return whether the other machine asks an account and its password, stored with the folder */
    boolean signsIn();
    /** @return the port a server serving its own shared folders this way listens on: 445 for SMB */
    int servedPort();


    /**
     * Whether what an app writes there is stored under the numbers the app wrote it as (NFS sec=sys), so an app whose
     * numbers are shifted on the server (an unprivileged system container) writes as a number the other machine does
     * not know; false where the other machine stores every write as the signed-in account (SMB).
     */
    boolean storesWritersNumbers();

    /**
     * @return whether a folder of this kind may sign in with Kerberos instead ({@code sec=krb5}, {@code krb5i} or
     *         {@code krb5p} in its options): a principal, its keytab and the server's number its ticket is kept for
     */
    boolean offersKerberos();

    /**
     * @return whether its machine may be given by name with the address it is reached at beside it, so the name is never
     *         looked up (NFS's {@code addr=}: the name stays what its Kerberos principal and the mount carry)
     */
    boolean takesAddress();

    /**
     * @return the helper's arguments after {@code mount|read}: kind, machine, folder there, version, options ("-" for
     *         none, an address as its {@code addr=} option) and, for a kind that signs in, the account; a blank version
     *         is the first of {@link #versions}
     */
    @NonNull List<String> mountArguments(@NonNull String machine, @Nullable String address, @NonNull String path,
                                         @Nullable String version, @Nullable String options,
                                         @Nullable String account);
}
