package be.elevenways.hohenheim.shared;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * THE registry of the ways another machine gives out a shared folder's folder ({@link RemoteFolderKind}): SMB 3 with
 * an account, and NFS by address; an unknown stored token resolves to none, and every reader refuses it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RemoteFolderKinds {

    private static final List<RemoteFolderKind> ALL = new ArrayList<>();

    /** SMB 3, always encrypted, signed in with an account of the other machine (Jelle 2026-12-06, paljas). */
    public static final RemoteFolderKind SMB = register(new Kind("smb", List.of("3", "3.1.1", "3.02", "3.0"),
        "mount.cifs", true, false, false, false, 445));

    /**
     * NFS by address ({@code sec=sys}, FO153), or with Kerberos (sec=krb5, krb5i, krb5p; Kumulus's NAS, krb5p); its
     * machine by name at an address where the name is not to be looked up (Kumulus's /etc/hosts, 2026-12-06).
     */
    public static final RemoteFolderKind NFS = register(new Kind("nfs", List.of("4", "4.2", "4.1", "4.0", "3"),
        "mount.nfs", false, true, true, true, 2049));

    private RemoteFolderKinds() {
    }

    /** @return every kind, in the order the make form offers them */
    public static @NonNull List<RemoteFolderKind> all() {
        return List.copyOf(ALL);
    }

    /** @return the kind stored as {@code token}, null for none or one this build does not know */
    public static @Nullable RemoteFolderKind forToken(@Nullable String token) {
        for (RemoteFolderKind kind : ALL) {
            if (kind.token().equals(token)) {
                return kind;
            }
        }
        return null;
    }

    private static @NonNull RemoteFolderKind register(@NonNull RemoteFolderKind kind) {
        ALL.add(kind);
        return kind;
    }

    /**
     * One kind, its words under {@code sf_remote_<token>} and {@code sf_remote_<token>_lead}.
     *
     * AIDEV-NOTE: "3" for SMB and "4" for NFS take the newest the machine offers (measured on daystrom 2026-12-06:
     * SMB 3.1.1 against Samba 4.22, NFS 4.2 against a Debian 13 server).
     */
    private record Kind(@NonNull String token, @NonNull List<String> versions, @NonNull String mountProgram,
                        boolean signsIn, boolean storesWritersNumbers, boolean offersKerberos, boolean takesAddress,
                        int servedPort)
        implements RemoteFolderKind {

        @Override
        public @NonNull Microcopy label() {
            return HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_" + this.token);
        }

        @Override
        public @NonNull Microcopy description() {
            return HohenheimMicrocopy.SHARED_FOLDER.of("sf_remote_" + this.token + "_lead");
        }

        @Override
        public @NonNull List<String> mountArguments(@NonNull String machine, @Nullable String address,
                                                    @NonNull String path, @Nullable String version,
                                                    @Nullable String options, @Nullable String account) {
            String named = machine.trim();
            // An IPv6 address is written bracketed, as a mount reads a source.
            if (named.indexOf(':') >= 0 && !named.startsWith("[")) {
                named = "[" + named + "]";
            }
            String chosen = version == null || version.isBlank() ? this.versions.get(0) : version.trim();
            List<String> given = new ArrayList<>();
            if (options != null && !options.isBlank()) {
                given.add(options.replace(" ", ""));
            }
            if (this.takesAddress && address != null && !address.isBlank()) {
                given.add("addr=" + address.trim());
            }
            List<String> arguments = new ArrayList<>(List.of(this.token, named, path.trim(), chosen,
                given.isEmpty() ? "-" : String.join(",", given)));
            if (this.signsIn) {
                arguments.add(account == null ? "" : account.trim());
            }
            return List.copyOf(arguments);
        }
    }
}
