package be.elevenways.hohenheim.server.source;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.source.GitRefNames;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.protoblast.diagnostic.FileTrees;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.File;
import java.io.IOException;
import java.util.Map;

/**
 * THE control-plane checkout: clone or fetch one ref of a git source into a directory this
 * controller owns, and hand back the commit it landed on.
 *
 * AIDEV-NOTE: extracted from {@code PreviewDeployments} because the
 * application deploy lane needs exactly the same three steps (bind the provider credential,
 * clone-or-fetch, read the commit identity back) and a second copy of them is how the two
 * lanes drift on the one thing that matters -- whether the token ever touches
 * {@code .git/config}. It does not: the credential lives in the environment of the command
 * that needs it and nowhere else.
 *
 * AIDEV-NOTE: the checkout is a BUILD CONTEXT, never a serving directory. The deleted
 * host-user lane checked out into a slot the web server then served from, which is what made
 * a checkout a security boundary; here the bytes only ever reach a sandboxed build.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class GitCheckout {

    private GitCheckout() {
    }

    /** The directory a given owner record's checkouts live in. */
    public static @NonNull File directoryFor(@NonNull Identifier ownerModel, int ownerId) {
        return DataDirectory.resolve("checkouts", ownerModel.getPath(), String.valueOf(ownerId)).toFile();
    }

    /**
     * Remove an owner record's checkout, then its owner-model folder and the checkouts folder once they are empty.
     *
     * AIDEV-NOTE: every end of an owner takes this (a plain delete, Delete with data, a preview's destroy): a
     * checkout is a rebuildable build context, never data, so a soft delete does not keep it until a purge; a
     * restored record clones again on its next deploy. Deleting an application used to leave
     * {@code checkouts/instance/<id>} on the controller forever.
     */
    public static void discard(@NonNull Identifier ownerModel, int ownerId) {
        File checkout = directoryFor(ownerModel, ownerId);
        deleteTree(checkout);
        FileTrees.removeEmptyUpTo(checkout.toPath(), DataDirectory.path());
    }

    /**
     * Materialize {@code ref} of the source into {@code checkout}.
     *
     * AIDEV-NOTE: the URL and the ref are judged HERE, before git runs, with named
     * refusals: a stored value predates every write gate, and a ref may come straight off
     * a forge payload. A LOCAL source (a controller path) is honoured only for an
     * operator-owned owner ({@link SourceOwnership#localSourcesAllowed}); otherwise one
     * tenant's repository URL could name another tenant's checkout directory.
     *
     * @param  sourceSettings the {@code GitSourceSchema} settings of the owning record
     * @return the commit SHA the checkout landed on
     * @throws Violations when no repository is declared, when the URL or the ref may not be
     *         cloned, when the clone or fetch fails, or when the checkout has no commit
     *         identity to build from
     */
    public static @NonNull String materialize(@NonNull Identifier ownerModel, int ownerId,
                                              @NonNull String ref,
                                              @NonNull Map<String, Object> sourceSettings,
                                              @NonNull File checkout) throws Exception {

        GitRepository repo = repositoryFor(ownerModel, ownerId, ref, sourceSettings);
        GitRepository.GitResult result;

        if (checkout.isDirectory() && repo.isMatchingRepo(checkout)) {
            result = repo.fetchAndReset(checkout);
        } else {
            deleteTree(checkout);
            File parent = checkout.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            result = repo.clone(checkout);
        }

        if (!result.success()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_checkout_failed")
                .withArg("reason", result.output()));
        }

        String commit = repo.getCurrentCommit(checkout);

        if (commit == null || commit.isBlank()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_checkout_failed")
                .withArg("reason", "no commit identity"));
        }

        return commit;
    }

    /**
     * The branch a source builds: the one it declares, else the one its repository's HEAD names, asked of the
     * repository now with the bound provider's credentials.
     *
     * AIDEV-NOTE: a blank branch is the field's "repository default"; it was read as "main" once, so a repository
     * whose default is master failed its first deploy with "Remote branch main not found".
     *
     * @throws Violations {@code source_checkout_failed} when the repository cannot be asked or names no branch, or as
     *                    {@link #repositoryFor} refuses
     * @throws DomainRefusal when git is not installed on the controller's machine
     */
    public static @NonNull String branchOf(@NonNull Identifier ownerModel, int ownerId,
                                           @NonNull Map<String, Object> sourceSettings) {
        String declared = GitSourceSchema.declaredBranch(sourceSettings);
        if (declared != null) {
            return declared;
        }
        String named;
        try {
            named = repositoryFor(ownerModel, ownerId, null, sourceSettings).remoteDefaultBranch();
        } catch (IOException unasked) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_checkout_failed")
                .withArg("reason", unasked.getMessage()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_checkout_failed")
                .withArg("reason", "interrupted"));
        }
        if (!GitRefNames.isValid(named)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_checkout_failed")
                .withArg("reason", "the repository names no default branch"));
        }
        return named;
    }

    /**
     * THE repository a record's source names, at {@code ref}, judged before git runs and carrying the bound
     * provider's credentials: what a checkout clones and the scheduled check asks for the branch's head.
     *
     * @param ref the branch it checks out; null for one asked only which branch its remote's HEAD names
     * @throws Violations when no repository is declared, or the URL or the ref may not be cloned
     * @throws DomainRefusal when git is not installed on the controller's machine, before anything is cloned
     */
    public static @NonNull GitRepository repositoryFor(@NonNull Identifier ownerModel, int ownerId,
                                                       @Nullable String ref,
                                                       @NonNull Map<String, Object> sourceSettings) {
        String repoUrl = GitProviders.requireCloneUrl(sourceSettings);
        ServerPrograms.requireOnController(ServerPrograms.GIT, HohenheimMicrocopy.HOST_PROGRAM.of("so_checkout"));

        if (ref != null && !GitRefNames.isValid(ref)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_ref_invalid"));
        }

        if (GitRepository.embeddedCredential(repoUrl) != null) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("repository_url_credential"));
        }

        boolean localAllowed = SourceOwnership.localSourcesAllowed(ownerModel, ownerId);

        if (!GitRepository.isRemoteCloneUrl(repoUrl)
                && !(localAllowed && GitRepository.isLocalCloneUrl(repoUrl))) {
            if (GitRepository.isLocalCloneUrl(repoUrl)) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_repository_local_refused"));
            }
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("source_repository_url_refused"));
        }

        // shallow_clone defaults to true (the field's declared default): only an explicit
        // false asks for the whole history.
        GitRepository repo = new GitRepository(repoUrl, ref,
            RawValues.isOn(sourceSettings, GitSourceSchema.SHALLOW_CLONE, true),
            RawValues.isOn(sourceSettings, GitSourceSchema.SUBMODULES, false), null,
            localAllowed);

        if (GitProviders.bindingOf(sourceSettings) != null) {
            repo.setAccess(() -> {
                try {
                    GitAccess access = GitProviders.access(sourceSettings);
                    return access == null ? GitAccess.NONE : access;
                } catch (Exception e) {
                    Blast.log("CHECKOUT:", ownerModel, ownerId,
                        "provider credential unavailable -", e.getMessage());
                    return GitAccess.NONE;
                }
            });
        }
        return repo;
    }

    /**
     * Remove a checkout tree; a checkout that cannot be replaced is cloned fresh.
     *
     * AIDEV-NOTE: through {@link FileTrees}, which never follows a symlink. The File-based
     * walk this replaced listed a symlinked directory's TARGET, so a repository committing
     * a link to a directory outside its checkout had that directory's contents deleted the
     * next time the checkout was replaced.
     */
    public static void deleteTree(@Nullable File directory) {
        if (directory == null) {
            return;
        }
        try {
            FileTrees.delete(directory.toPath());
        } catch (IOException failure) {
            Blast.log("CHECKOUT: could not remove", directory.getAbsolutePath(), "-",
                failure.getMessage());
        }
    }

}
