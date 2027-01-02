package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.util.Tar;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * The operations of one storage area, asking first whether its data is there: what copies, removes, puts back or judges
 * gone is refused in words while it is not, and what only counts answers "not known".
 *
 * AIDEV-NOTE: found 2026-12-29: an area whose drive is away shows its empty mount point, where a backup reads an empty
 * folder as the app's data and a removal takes "not there" for "gone". Every caller gets its operations from
 * {@link StorageAreas#operations}, so the question is asked here once and no new reader can forget it. A verb added to
 * {@link VolumeOperations}, a default one too, is delegated here by hand, with the question where it reads or removes.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class GuardedVolumeOperations implements VolumeOperations {

    /** Whether an area's data is there, asked of its server each time. */
    interface Judge {

        /**
         * @param making whether only new files are made, which an area that keeps no identity yet and shows none of its
         *               folders takes (a restore puts them there)
         * @throws be.elevenways.zenit.common.validation.Violations naming the area and why its data is not known there
         */
        void require(boolean making);

        /** @return whether its data is known to be there */
        boolean there();
    }

    private final @NonNull VolumeOperations real;
    private final @NonNull Judge judge;

    /** Whether it was found there once by these short-lived operations: what counting and making go by. */
    private boolean found;

    GuardedVolumeOperations(@NonNull VolumeOperations real, @NonNull Judge judge) {
        this.real = real;
        this.judge = judge;
    }

    /** Asked anew every time: what follows copies, removes or replaces. */
    private @NonNull VolumeOperations asked() {
        this.judge.require(false);
        this.found = true;
        return this.real;
    }

    private @NonNull VolumeOperations making() {
        if (!this.found) {
            this.judge.require(true);
        }
        return this.real;
    }

    private boolean known() {
        if (!this.found) {
            this.found = this.judge.there();
        }
        return this.found;
    }

    // -- refused while its data is not there -----------------------------------------------------

    @Override
    public @NonNull String snapshot(@NonNull String hostPath, @NonNull String label) {
        return asked().snapshot(hostPath, label);
    }

    @Override
    public @NonNull String hold(@NonNull String hostPath, @NonNull String label) {
        return asked().hold(hostPath, label);
    }

    @Override
    public void deleteSnapshot(@NonNull String snapshotPath) {
        asked().deleteSnapshot(snapshotPath);
    }

    @Override
    public @NonNull List<FoundCopy> copies(@NonNull String hostPath) {
        return asked().copies(hostPath);
    }

    @Override
    public void revert(@NonNull String hostPath, @NonNull String snapshotPath) {
        asked().revert(hostPath, snapshotPath);
    }

    @Override
    public void destroy(@NonNull String hostPath) {
        asked().destroy(hostPath);
    }

    @Override
    public void pruneOwner(@NonNull String ownerPath) {
        asked().pruneOwner(ownerPath);
    }

    @Override
    public void releaseGroup(@NonNull String hostPath) {
        asked().releaseGroup(hostPath);
    }

    @Override
    public @NonNull InstanceFileSupport folderFiles() {
        return asked().folderFiles();
    }

    @Override
    public void listFiles(@NonNull String hostPath, @Nullable String below, @NonNull OutputStream sink, long maxBytes) {
        asked().listFiles(hostPath, below, sink, maxBytes);
    }

    @Override
    public boolean sharesInto(@NonNull String hostPath, @NonNull String below, @NonNull String target) {
        return asked().sharesInto(hostPath, below, target);
    }

    @Override
    public void split(@NonNull SplitStep step, @NonNull String hostPath, @NonNull String below,
                      @NonNull String target, @Nullable String copy) {
        asked().split(step, hostPath, below, target, copy);
    }

    @Override
    public void readFiles(@NonNull String hostPath, long changedSince, @NonNull OutputStream sink) {
        asked().readFiles(hostPath, changedSince, sink);
    }

    @Override
    public void addFiles(@NonNull String hostPath, @NonNull InputStream tar) {
        asked().addFiles(hostPath, tar);
    }

    @Override
    public long archive(@NonNull String snapshotPath, @NonNull OutputStream sink, long maxBytes) {
        return asked().archive(snapshotPath, sink, maxBytes);
    }

    @Override
    public long archive(@NonNull String snapshotPath, @NonNull Path target, long maxBytes) {
        return asked().archive(snapshotPath, target, maxBytes);
    }

    @Override
    public @NonNull AccessWalk walkAccess(@NonNull String hostPath, boolean repair, boolean close, @Nullable String top,
                                          @Nullable String cursor, int mostEntries, int mostSeconds,
                                          @Nullable Instant since, AccessWalk.@NonNull Users users) {
        return asked().walkAccess(hostPath, repair, close, top, cursor, mostEntries, mostSeconds, since, users);
    }

    @Override
    public @NonNull AccessReach reachAccess(@NonNull String hostPath, @NonNull List<AccessReach.Who> programs,
                                            @Nullable Instant before) {
        return asked().reachAccess(hostPath, programs, before);
    }

    @Override
    public boolean create(@NonNull String hostPath) {
        return making().create(hostPath);
    }

    @Override
    public void restore(@NonNull String hostPath, @NonNull Path source, @Nullable Integer ownerUid, boolean confined) {
        making().restore(hostPath, source, ownerUid, confined);
    }

    @Override
    public void restore(@NonNull String hostPath, @NonNull InputStream source, @Nullable Integer ownerUid,
                        boolean confined) {
        making().restore(hostPath, source, ownerUid, confined);
    }

    // -- not known while its data is not there ---------------------------------------------------

    @Override
    public long usage(@NonNull String hostPath) {
        return known() ? this.real.usage(hostPath) : -1;
    }

    @Override
    public long measure(@NonNull String hostPath, @Nullable Long heldLimit) {
        return known() ? this.real.measure(hostPath, heldLimit) : -1;
    }

    @Override
    public @Nullable CopyRoom copyRoom(@NonNull String copyPath) {
        return known() ? this.real.copyRoom(copyPath) : null;
    }

    @Override
    public @Nullable List<Long> copiesApart(@NonNull List<String> copyPaths) {
        return known() ? this.real.copiesApart(copyPaths) : null;
    }

    @Override
    public @Nullable Boolean present(@NonNull String hostPath) {
        return known() ? this.real.present(hostPath) : null;
    }

    // -- of the machine, or of a folder that must be there for it --------------------------------

    @Override
    public void setQuota(@NonNull String hostPath, @Nullable Long bytes) {
        this.real.setQuota(hostPath, bytes);
    }

    @Override
    public void overwriteInPlace(@NonNull String hostPath) {
        this.real.overwriteInPlace(hostPath);
    }

    @Override
    public @NonNull String holdPath(@NonNull String hostPath, @NonNull String label) {
        return this.real.holdPath(hostPath, label);
    }

    @Override
    public void countAgain(@NonNull String root) {
        this.real.countAgain(root);
    }

    @Override
    public void own(@NonNull String hostPath, int uid) {
        this.real.own(hostPath, uid);
    }

    @Override
    public void ownAs(@NonNull String hostPath, int uid, int gid) {
        this.real.ownAs(hostPath, uid, gid);
    }

    @Override
    public void renumber(@NonNull String hostPath, int uid) {
        this.real.renumber(hostPath, uid);
    }

    @Override
    public void share(@NonNull String hostPath, int group) {
        this.real.share(hostPath, group);
    }

    @Override
    public int claimGroup(@NonNull String hostPath, @Nullable Integer own) {
        return this.real.claimGroup(hostPath, own);
    }

    @Override
    public void mapGroup(@NonNull String hostPath) {
        this.real.mapGroup(hostPath);
    }

    @Override
    public void mapInnerGroup(@NonNull String hostPath, int group) {
        this.real.mapInnerGroup(hostPath, group);
    }

    @Override
    public @NonNull Map<String, Integer> sharedGroups() {
        return this.real.sharedGroups();
    }

    @Override
    public @Nullable Boolean takesGroupsByName(@NonNull String root) {
        return this.real.takesGroupsByName(root);
    }

    @Override
    public Tar.@NonNull Listing listingOf(@NonNull Path archive) throws IOException {
        return this.real.listingOf(archive);
    }

    @Override
    public @Nullable DiskSpace space(@NonNull String path) {
        return this.real.space(path);
    }

    @Override
    public @Nullable RootFacts rootFacts(@NonNull String root, @NonNull Collection<String> folders) {
        return this.real.rootFacts(root, folders);
    }

    @Override
    public long availableBytes(@NonNull String path) {
        return this.real.availableBytes(path);
    }
}
