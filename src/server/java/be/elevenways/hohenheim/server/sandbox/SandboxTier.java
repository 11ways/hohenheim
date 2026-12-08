package be.elevenways.hohenheim.server.sandbox;

import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What a sandbox is to its app: a member of {@link SandboxTiers}, stored on the sandbox by its token.
 *
 * AIDEV-NOTE: every rule that differs between tiers is a member of this interface, so the routes, the sweep, the
 * app's withdrawal and the ledger ask the sandbox's tier and never test which tier it is. A tier this build does not
 * know is never served and never removed by the sweep: its rows wait for a build that knows it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface SandboxTier {

    /** A file moved in or out: its size, and whether a stopped sandbox was started first to move it. */
    record Moved(long bytes, boolean started) {}

    /** @return the token a sandbox row stores and the API names; never changes once a row holds it */
    @NonNull String token();

    /** @return whether the app's budget lets it hold a sandbox of this tier */
    boolean allowedBy(@NonNull SandboxBudget budget);

    /** @return the networks a sandbox of this tier can be put on in this build */
    @NonNull List<SandboxNetwork> networks();

    /** @return whether the budget lets the app put a sandbox of this tier on the network */
    boolean grants(@NonNull SandboxBudget budget, @NonNull SandboxNetwork network);

    /** @return the network a make that names none is put on, null when it must name one */
    @Nullable SandboxNetwork defaultNetwork(@NonNull SandboxBudget budget);

    /**
     * Makes a sandbox of this tier for the app from what the make sent.
     *
     * @param sent the make's JSON object, its tier, network and folders already judged
     * @throws be.elevenways.zenit.common.refusal.DomainRefusal in the contract's words
     */
    @NonNull Row make(@NonNull Row app, @NonNull Map<?, ?> sent, @NonNull SandboxNetwork network);

    /** @return the sandbox started; a running one as it is */
    @NonNull Row start(@NonNull Row sandbox);

    /** @return the sandbox stopped; a stopped one as it is */
    @NonNull Row stop(@NonNull Row sandbox);

    /**
     * Takes the sandbox's use lease for a checked command, starting a stopped sandbox first when {@code mayStart}.
     *
     * @throws be.elevenways.zenit.common.refusal.DomainRefusal SANDBOX_STOPPED for a stopped one it may not start
     */
    @NonNull SandboxRun begin(@NonNull Row sandbox, Sandboxes.@NonNull Command command, boolean mayStart);

    /** @return the name of the file a path names, refused for a path of the wrong shape before anything is read */
    @NonNull String fileNameOf(@Nullable String path);

    /** Puts one file into the sandbox at {@code path}. */
    @NonNull Moved put(@NonNull Row sandbox, @Nullable String path, @NonNull Supplier<byte[]> body,
                       boolean mayStart);

    /** Copies one file of the sandbox to {@code into}, refused past the file limit. */
    @NonNull Moved get(@NonNull Row sandbox, @Nullable String path, @NonNull Path into, boolean mayStart);

    /** @return whether the sandbox is gone; one its server keeps stays being removed, for the sweep */
    boolean destroy(@NonNull Row sandbox);

    /**
     * What the app's withdrawal and move do to one of its sandboxes: a task is destroyed, a computer only stopped.
     *
     * @return whether nothing of it is left running
     */
    boolean withdrawn(@NonNull Row sandbox);

    /**
     * @return the sandbox as its app reads it now; a computer's row is a cache of its guest, corrected from it when
     *         nothing uses it
     */
    @NonNull Row observed(@NonNull Row sandbox);

    /**
     * The sweep of this tier's rows: its idle, stuck and orphaned sandboxes, by this tier's own rule.
     *
     * @return how many it removed or stopped
     */
    int sweep(@NonNull List<Row> sandboxes);

    /** @return what the sandbox holds of its app's task memory budget and its server's sandbox ledger */
    int chargedMb(@NonNull Row sandbox);

    /** @return where a relative file path and a command start, inside the sandbox */
    @NonNull String workPath();

    /** Adds the members only this tier answers to a sandbox as the app reads it, its folders among them. */
    void describe(@NonNull Row sandbox, @NonNull Map<String, Object> body);

    /** @return whether a sandbox of this tier mounts the app's own folders ({@code folders} on its make and change) */
    boolean takesFolders();
}
