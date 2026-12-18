package be.elevenways.hohenheim.server.files;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.ManagePanel;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.auth.CapabilityScopes;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.sftp.server.SftpMount;
import be.elevenways.zenit.sftp.server.SftpRealm;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What an SFTP login's mount name means here: an app's code (AP26) or id, reached exactly as the automation API
 * reaches it, a site's code (S27) for a static-files site serving its own files, or a shared folder's code (SF1) for
 * a folder on its server's own storage.
 *
 * AIDEV-NOTE: the login {@code <email>.<code>} names a record by its code because names are user words and not
 * unique; an app's bare id still signs in (the login before app codes), and a code starts with a letter, so the
 * spellings never collide. {@link #mount} answers null for an id that is not canonical digits, absent, trashed,
 * generated or not readable alike ({@link InstanceFiles#reachableInstance}), for a code naming no live own-files
 * site the caller manages ({@link #reachableSite}), and for a code naming no folder of its server's storage the caller
 * may read ({@link #reachableFolder}), so probing reveals nothing. zenit-sftp asks it at login and again at every
 * request, and the mount it answers lives for that one request: nothing is cached past it, so a grant taken away
 * refuses the very next request of a session already open.
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public final class InstanceSftpRealm implements SftpRealm {

    /** A site's manage, in API key grammar: who manages a site reaches its own files. */
    private static final String SITE_SCOPE = CapabilityScopes.format(SiteModel.MODEL_ID, HohenheimCapabilities.MANAGE);

    /**
     * What an SSH key login is narrowed to: the instance tier's gate, the files of every app and every shared folder
     * and the manage of every site (which only an operator holds, so a tenant's key is never widened by them), the file
     * manager's two capabilities on apps and on shared folders, and a site's manage, in API key grammar.
     *
     * AIDEV-NOTE: the gate is carried because a narrowed credential DENIES every permission it does not declare, and
     * an explicit gate denial precedes every row, the narrowed type-level row included: an operator's files key
     * without it reached nothing, not even an app the operator held a files grant on. Site manage is carried for a
     * site's own files: over SFTP a credential reaches nothing but files, whatever its scopes. The every-site
     * permission is carried because an operator manages a site through it and holds no grant on the record: without
     * it an administrator's key was refused on every site (found on a real server, 2026-11-27).
     */
    public static final List<String> FILE_SCOPES = List.of(ManagePanel.ACCESS.value(),
        HohenheimAccess.FILES_ALL.value(), HohenheimAccess.SITES_MANAGE_ALL.value(), scopeOf(InstanceFiles.READ),
        scopeOf(InstanceFiles.WRITE), SITE_SCOPE, folderScopeOf(InstanceFiles.READ),
        folderScopeOf(InstanceFiles.WRITE), HohenheimAccess.FILES_READ_ALL.value());

    /** The permissions an SFTP credential carries beside its capabilities, as far as its holder holds them. */
    private static final List<Permission> PERMISSIONS = List.of(ManagePanel.ACCESS, HohenheimAccess.FILES_ALL);

    @Override
    public @Nullable SftpMount mount(@NonNull Principal principal, @NonNull String mountName) {
        AccessContext access = AccessContext.detached(principal);
        FileRoot root = rootOf(mountName);
        boolean reachable = switch (root) {
            case null -> false;
            case FileRoot.App app -> InstanceFiles.reachableInstance(access, app.instanceId()) != null;
            case FileRoot.Site site -> reachableSite(access, site.siteId());
            case FileRoot.Folder folder -> reachableFolder(access, folder.folderId());
            // A backup is no SFTP mount: it is browsed and downloaded in the panel alone.
            case FileRoot.Backup backup -> false;
        };
        if (!reachable) {
            return null;
        }
        InstanceFiles files = new InstanceFiles();
        return new InstanceSftpMount(root, files, new FileVerbs(files));
    }

    /**
     * The tree a mount name spells, judging nobody: an app by its code or canonical id, a site or a shared folder by
     * its code.
     *
     * @return null for a name that spells none
     */
    public static @Nullable FileRoot rootOf(@NonNull String mountName) {
        Integer instanceId = instanceIdOf(mountName);
        if (instanceId == null) {
            String key = RecordCodes.keyOfCode(InstanceModel.MODEL_ID, mountName);
            instanceId = key == null ? null : RawValues.parsedInt(key);
        }
        if (instanceId != null) {
            return FileRoot.app(instanceId);
        }
        String key = RecordCodes.keyOfCode(SiteModel.MODEL_ID, mountName);
        Integer siteId = key == null ? null : RawValues.parsedInt(key);
        if (siteId != null) {
            return FileRoot.site(siteId);
        }
        String folderKey = RecordCodes.keyOfCode(SharedFolderModel.MODEL_ID, mountName);
        Integer folderId = folderKey == null ? null : RawValues.parsedInt(folderKey);
        return folderId == null ? null : FileRoot.folder(folderId);
    }

    /** @return the mount name a login names the tree by: its code */
    public static @NonNull String mountNameOf(@NonNull FileRoot root) {
        String key = String.valueOf(root.recordId());
        return Objects.requireNonNull(mountNames(root.model().getModelId(), List.of(key)).get(key));
    }

    /**
     * {@link #mountNameOf} for many trees of one model at once, their codes read in one statement: a record's code,
     * its key where it has none.
     *
     * @return per key as given, in that order, its mount name
     */
    public static @NonNull Map<String, String> mountNames(@NonNull Identifier model,
                                                          @NonNull Collection<String> keys) {
        Map<String, String> codes = RecordCodes.codesUnjudged(model, keys);
        Map<String, String> names = new LinkedHashMap<>();
        for (String key : keys) {
            names.put(key, codes.getOrDefault(key, key));
        }
        return names;
    }

    /**
     * Whether the site is a live static-files site serving its own files and the caller manages it; every refusal
     * answers alike.
     */
    static boolean reachableSite(@NonNull AccessContext access, int siteId) {
        if (!HohenheimAccess.canManageSite(access, siteId)) {
            return false;
        }
        try {
            SiteFiles.requireSite(siteId);
        } catch (Violations off) {
            return false;
        }
        return true;
    }

    /**
     * Whether the folder lies on its server's own storage (another machine's folder is opened on that machine) and the
     * caller may read it; every refusal answers alike.
     */
    static boolean reachableFolder(@NonNull AccessContext access, int folderId) {
        if (!HohenheimAccess.hasFolderCapability(access, folderId, InstanceFiles.READ)) {
            return false;
        }
        Row folder = Models.get(SharedFolderModel.class).findById(folderId);
        return folder != null && !RemoteFolders.isRemote(folder);
    }

    @Override
    public @NonNull List<String> keyScopes() {
        return FILE_SCOPES;
    }

    /**
     * The scopes an SFTP password minted by this holder carries: the gate and the files of every app and shared folder
     * as far as the holder holds them, then read on apps and on shared folders, and write for a holder who may change
     * files, each on the model the holder holds it somewhere (a key never asks for more than its holder has, or minting
     * it is refused: a person given a folder alone holds nothing of an app).
     */
    public static @NonNull List<String> passwordScopes(@NonNull AccessContext holder, boolean write) {
        // A password minted to read carries every file read alone, never FILES_ALL, which writes too.
        List<String> scopes = new ArrayList<>();
        for (Permission permission : List.of(ManagePanel.ACCESS, everyFile(write))) {
            if (holder.hasPermission(permission)) {
                scopes.add(permission.value());
            }
        }
        List<String> capabilities = write ? List.of(InstanceFiles.READ, InstanceFiles.WRITE)
            : List.of(InstanceFiles.READ);
        for (Identifier model : List.of(InstanceModel.MODEL_ID, SharedFolderModel.MODEL_ID)) {
            for (String capability : capabilities) {
                if (HohenheimAccess.reachesAny(holder, model, capability)) {
                    scopes.add(CapabilityScopes.format(model, capability));
                }
            }
        }
        return List.copyOf(scopes);
    }

    /**
     * Whether the API key the reader calls with works as the SFTP password {@link #passwordScopes} describes for the
     * trees of one model: it is a key of its own (never a browser session or an account acting as itself) and covers
     * each of those scopes, the judgement the login's mount makes of the same key.
     *
     * @param model the apps' or the shared folders' model
     */
    public static boolean passwordWorks(@NonNull AccessContext reader, @NonNull Identifier model, boolean write) {
        Principal key = reader.principal();
        if (key.isInteractive() || key.credentialReference() == null) {
            return false;
        }
        for (Permission permission : List.of(ManagePanel.ACCESS, everyFile(write))) {
            if (reader.hasPermission(permission) && !key.coversPermission(permission)) {
                return false;
            }
        }
        return key.coversCapability(model, InstanceFiles.READ)
            && (!write || key.coversCapability(model, InstanceFiles.WRITE));
    }

    /** @return the permission over every file a password carries: read and write, or read alone */
    private static @NonNull Permission everyFile(boolean write) {
        return write ? HohenheimAccess.FILES_ALL : HohenheimAccess.FILES_READ_ALL;
    }

    /**
     * The scopes an SFTP password for a site's own files carries: the held permissions, the manage of every site for
     * an operator who holds it, and a site's manage.
     */
    public static @NonNull List<String> sitePasswordScopes(@NonNull AccessContext holder) {
        List<String> scopes = heldPermissions(holder);
        if (holder.hasPermission(HohenheimAccess.SITES_MANAGE_ALL)) {
            scopes.add(HohenheimAccess.SITES_MANAGE_ALL.value());
        }
        scopes.add(SITE_SCOPE);
        return List.copyOf(scopes);
    }

    private static @NonNull List<String> heldPermissions(@NonNull AccessContext holder) {
        List<String> scopes = new ArrayList<>();
        for (Permission permission : PERMISSIONS) {
            if (holder.hasPermission(permission)) {
                scopes.add(permission.value());
            }
        }
        return scopes;
    }

    /** @return the login name an account signs in to an app's files (its code), a site's or a folder's with */
    public static @NonNull String username(@NonNull String email, @NonNull String mountName) {
        return email + "." + mountName;
    }

    /** @return the instance id a mount name spells canonically (digits, no sign, no leading zero), else null */
    static @Nullable Integer instanceIdOf(@NonNull String mountName) {
        if (mountName.isEmpty() || mountName.length() > 9 || mountName.charAt(0) == '0') {
            return null;
        }
        for (int i = 0; i < mountName.length(); i++) {
            if (mountName.charAt(i) < '0' || mountName.charAt(i) > '9') {
                return null;
            }
        }
        return Integer.parseInt(mountName);
    }

    private static @NonNull String scopeOf(@NonNull String capability) {
        return CapabilityScopes.format(InstanceModel.MODEL_ID, capability);
    }

    private static @NonNull String folderScopeOf(@NonNull String capability) {
        return CapabilityScopes.format(SharedFolderModel.MODEL_ID, capability);
    }
}
