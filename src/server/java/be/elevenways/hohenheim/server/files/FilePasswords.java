package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.CapabilityScopes;
import be.elevenways.zenit.auth.model.ApiKeyFormModel;
import be.elevenways.zenit.auth.server.ApiKeyForms;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.event.DomainEvents;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessChanged;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CredentialPresets;
import be.elevenways.zenit.common.security.RecordCapabilityScope;
import be.elevenways.zenit.common.security.Secret;
import org.bouncycastle.crypto.digests.MD4Digest;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * File passwords as the accounts that open a server's served folders over SMB: Hohenheim's {@code nt} key form (the
 * NT hash Samba checks, derived when a file password is minted) and the {@link ServedAccounts} source that makes one
 * account of every usable file password holding it, named {@code k} + its prefix, reaching the folders its key may.
 *
 * AIDEV-NOTE: what a key reaches is the access walk's own answer for the key as a principal (its scopes narrowing its
 * account's grants and the server's management, as an SFTP sign-in is judged), never a second reading of the grant
 * rows. Every key is walked inside one detached unit of work, so keys of one account narrowed alike share one walk:
 * the state's statements stay flat as keys and folders grow (they grow with the accounts holding file passwords).
 *
 * AIDEV-NOTE: the name rule's proof: a prefix is 8 characters of URL-safe base64 in lower case ([a-z0-9_-]), unique
 * among keys by the index auth_api_keys_prefix_unique, so {@code k} + prefix is a valid account name
 * ({@link ServedState#ACCOUNT_RULE}) and two keys never share one. A name that would not fit (a key carried from
 * another install keeps its prefix, but holds no form) is no account: it fails closed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class FilePasswords {

    /** The key form Samba checks a file password by: the MD4 of the token's UTF-16LE bytes. */
    public static final Identifier NT = HohenheimIds.id("nt");

    /** The id of the served-accounts source. */
    public static final Identifier SOURCE = HohenheimIds.id("file_passwords");

    /** A shared folder's files, read and written, as a file password's scopes name them. */
    private static final String FOLDER_READ = CapabilityScopes.format(SharedFolderModel.MODEL_ID,
        HohenheimCapabilities.FILES_READ);

    private static final String FOLDER_WRITE = CapabilityScopes.format(SharedFolderModel.MODEL_ID,
        HohenheimCapabilities.FILES_WRITE);

    /** What an SMB account name of a file password starts with. */
    private static final String NAME_START = "k";

    private static final Pattern ACCOUNT = Pattern.compile(ServedState.ACCOUNT_RULE);

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    static {
        ApiKeyForms.FORMS.add(NT, FilePasswords.class, new ApiKeyForms.Form() {
            @Override
            public boolean appliesTo(ApiKeyForms.@NonNull Key key) {
                return reachesFolders(key);
            }

            @Override
            public byte @NonNull [] derive(@NonNull Secret token) {
                return md4(token);
            }

            @Override
            public @NonNull List<CredentialPresets.Use> shown(@NonNull String prefix) {
                return List.of(new CredentialPresets.Use(HohenheimMicrocopy.SHARED_FOLDER.of("file_password_smb_name"),
                    accountName(prefix)));
            }
        });
        ServedAccounts.REGISTRY.add(SOURCE, FilePasswords.class, new ServedAccounts() {
            @Override
            public @NonNull Identifier id() {
                return SOURCE;
            }

            @Override
            public @NonNull List<Account> of(@NonNull Row server) {
                return accountsOf(server);
            }
        });
    }

    private FilePasswords() {
    }

    /**
     * Writes a server's accounts again once a write changed them: a file password minted (its form stored), and every
     * committed access change that names a person, a shared folder or everyone (a grant given or taken, a key revoked
     * or re-scoped, an account disabled). A key that expires changes nothing anyone writes: the minute's look of
     * ServedFolders finds it gone. Idempotent.
     */
    public static void install() {
        if (!INSTALLED.compareAndSet(false, true)) {
            return;
        }
        ApiKeyFormModel.SCHEMA.addAfterSaveHook(context -> {
            Row form = context.getRow();
            if (form != null && NT.toString().equals(form.get(ApiKeyFormModel.FORM))) {
                ServedFolders.accountsChanged();
            }
        });
        DomainEvents.afterCommit(AccessChanged.class, (change, context) -> {
            if (change.askEveryone() || !change.principals().isEmpty() || change.records().stream()
                    .anyMatch(record -> SharedFolderModel.MODEL_ID.equals(record.model()))) {
                ServedFolders.accountsChanged();
            }
        });
    }

    /** @return the SMB account name of the file password with this prefix */
    public static @NonNull String accountName(@NonNull String prefix) {
        return NAME_START + prefix;
    }

    /** @return the NT hash of a password, 32 lowercase hex digits, as Samba checks it */
    public static @NonNull String ntHash(@NonNull Secret password) {
        return HexFormat.of().formatHex(md4(password));
    }

    /**
     * Whether a key is a file password that opens folders: an account's key naming a shared folder's files among its
     * scopes, as "Make a file password" mints it (InstanceSftpRealm.passwordScopes).
     *
     * AIDEV-NOTE: named, never followed: a key that follows its owner (an assistant's connection, cap:*) covers the
     * folders too, but nobody made it to sign in a computer, so it is no SMB account (measured: the journey's own
     * assistant key became one). A key a principal standing alone owns holds no folder.
     */
    static boolean reachesFolders(ApiKeyForms.@NonNull Key key) {
        return key.accountId() != null && opensFolders(key.scopes());
    }

    /** @return whether a key's scopes name a shared folder's files, as a file password's do */
    public static boolean opensFolders(@NonNull Collection<String> scopes) {
        return scopes.contains(FOLDER_READ) || scopes.contains(FOLDER_WRITE);
    }

    /** @return whether a key's scopes write a shared folder's files, as a file password made to write does */
    public static boolean writesFolders(@NonNull Collection<String> scopes) {
        return scopes.contains(FOLDER_WRITE);
    }

    /** @return one account per usable file password that reaches a shared folder of the server, by name */
    static @NonNull List<ServedAccounts.Account> accountsOf(@NonNull Row server) {
        List<Integer> folders = new ArrayList<>();
        for (Row folder : Models.get(SharedFolderModel.class).findOnServer(server.get(HostModel.ID))) {
            folders.add(folder.get(SharedFolderModel.ID));
        }
        return accountsReaching(folders);
    }

    /** @return one account per usable file password that reaches one of {@code folders}, with those it reaches */
    private static @NonNull List<ServedAccounts.Account> accountsReaching(@NonNull Collection<Integer> folders) {
        if (folders.isEmpty()) {
            return List.of();
        }
        return AccessContext.detachedUnitOfWork(() -> {
            List<ServedAccounts.Account> accounts = new ArrayList<>();
            for (ApiKeyForms.Holder holder : ApiKeyForms.holders(NT)) {
                String name = accountName(holder.prefix());
                if (!ACCOUNT.matcher(name).matches()) {
                    continue;
                }
                AccessContext key = AccessContext.detached(holder.principal());
                Set<Integer> reads = within(HohenheimAccess.capabilityScope(key, SharedFolderModel.MODEL_ID,
                    HohenheimCapabilities.FILES_READ), folders);
                Set<Integer> writes = within(HohenheimAccess.capabilityScope(key, SharedFolderModel.MODEL_ID,
                    HohenheimCapabilities.FILES_WRITE), folders);
                if (!reads.isEmpty() || !writes.isEmpty()) {
                    accounts.add(new ServedAccounts.Account(name, HexFormat.of().formatHex(holder.derived().bytes()),
                        reads, writes));
                }
            }
            return accounts;
        });
    }

    /**
     * @return per shared folder of {@code folders}, the SMB names of the file passwords that may open it: what a
     *         folder's read checks a reader's own passwords against, the same statements however many folders
     */
    public static @NonNull Map<Integer, Set<String>> namesByFolder(@NonNull Collection<Integer> folders) {
        Map<Integer, Set<String>> names = new HashMap<>();
        for (ServedAccounts.Account account : accountsReaching(folders)) {
            for (Integer folder : account.reads()) {
                names.computeIfAbsent(folder, ignored -> new HashSet<>()).add(account.name());
            }
            for (Integer folder : account.writes()) {
                names.computeIfAbsent(folder, ignored -> new HashSet<>()).add(account.name());
            }
        }
        return names;
    }

    /**
     * The reader's own file passwords, each as the line a folder's read says of it: its SMB name, or that it was made
     * before the form existed and cannot be used for SMB.
     *
     * @return in the order the account lists its keys, newest first
     */
    public static @NonNull List<ApiKeyForms.Applying> ofReader(@NonNull AccessContext reader) {
        UUID account = reader.accountId();
        return account == null ? List.of() : ApiKeyForms.applying(account, NT);
    }

    /** @return the folders of {@code folders} the scope holds */
    private static @NonNull Set<Integer> within(@NonNull RecordCapabilityScope scope,
                                                @NonNull Collection<Integer> folders) {
        Set<Integer> held = new LinkedHashSet<>();
        if (scope.isNone()) {
            return held;
        }
        for (Integer folder : folders) {
            if (scope.isAll() || scope.recordIds().contains(String.valueOf(folder))) {
                held.add(folder);
            }
        }
        return held;
    }

    private static byte @NonNull [] md4(@NonNull Secret password) {
        byte[] bytes = password.reveal().getBytes(StandardCharsets.UTF_16LE);
        MD4Digest digest = new MD4Digest();
        digest.update(bytes, 0, bytes.length);
        byte[] hash = new byte[digest.getDigestSize()];
        digest.doFinal(hash, 0);
        return hash;
    }
}
