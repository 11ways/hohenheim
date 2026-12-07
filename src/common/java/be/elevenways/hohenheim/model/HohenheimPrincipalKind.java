package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.sandbox.SandboxPermissions;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.security.PrincipalKind;
import be.elevenways.zenit.common.security.PrincipalKinds;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Set;

/**
 * The principals Hohenheim records beside core's and zenit-auth's: a build hook, a linked server and an app using its
 * sandboxes, each named by its record.
 *
 * AIDEV-NOTE: a hook and a linked server carry no authority of their own (core's StoredRecordPrincipal). A hook is
 * only WHO a deploy is accountable to, so a release started by a hook names the hook instead of a person or the bare
 * system; a linked server is which server a link key proved, the identity of the work its call starts here. An app's
 * sandbox key stands alone and holds exactly {@link SandboxPermissions#USE}: its record is the app's sandbox access
 * row (an app's own row has no UUID a principal can name), and no grant or role raises it.
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public enum HohenheimPrincipalKind implements PrincipalKind {

    /** A build hook's secret URL; its reference id is the hook's id. */
    BUILD_HOOK("build_hook"),

    /** Another Hohenheim presenting its link key; its reference id is its linked server row's id. */
    LINKED_SERVER("linked_server"),

    /** An app presenting its sandbox key; its reference id is the app's sandbox access row's id. */
    APPLICATION("application");

    static {
        PrincipalKinds.declare(values());
    }

    private final Identifier id;

    HohenheimPrincipalKind(@NonNull String path) {
        this.id = HohenheimIds.id(path);
    }

    @Override
    public @NonNull Identifier id() {
        return this.id;
    }

    @Override
    public @NonNull Microcopy label() {
        return switch (this) {
            case BUILD_HOOK -> HohenheimMicrocopy.BUILD_HOOK.of("build_hook_singular");
            case LINKED_SERVER -> HohenheimMicrocopy.LINKED_SERVER.of("linked_server_singular");
            case APPLICATION -> HohenheimMicrocopy.HOHENHEIM.of("sandbox_application_singular");
        };
    }

    @Override
    public boolean anonymous() {
        return false;
    }

    @Override
    public boolean account() {
        return false;
    }

    @Override
    public @NonNull Identifier credentialModel() {
        return switch (this) {
            case BUILD_HOOK -> BuildHookModel.MODEL_ID;
            case LINKED_SERVER -> LinkedServerModel.MODEL_ID;
            case APPLICATION -> SandboxAccessModel.MODEL_ID;
        };
    }

    /** All three are machines: a URL the owner pointed somewhere, another server, an app's code. */
    @Override
    public boolean human() {
        return false;
    }

    /** An app's sandbox key stands alone; a hook and a linked server are only who work is accountable to. */
    @Override
    public boolean standsAlone() {
        return switch (this) {
            case APPLICATION -> true;
            case BUILD_HOOK, LINKED_SERVER -> false;
        };
    }

    @Override
    public @NonNull Set<Permission> ownPermissions() {
        return switch (this) {
            case APPLICATION -> Set.of(SandboxPermissions.USE);
            case BUILD_HOOK, LINKED_SERVER -> Set.of();
        };
    }
}
