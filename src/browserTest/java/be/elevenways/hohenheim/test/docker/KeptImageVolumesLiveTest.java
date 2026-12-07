package be.elevenways.hohenheim.test.docker;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StackModel;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.DockerStreamConnection;
import be.elevenways.hohenheim.server.docker.DockerStreamTransport;
import be.elevenways.hohenheim.server.docker.DockerTransport;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.docker.ProcessDockerTransport;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.KeptOldVolumes;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.NetworkPosture;
import be.elevenways.hohenheim.server.runtime.VolumeSnapshotSupport;
import be.elevenways.hohenheim.server.security.WorkloadNetworkPolicy;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveRemoteHost;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * What an app writes where its image declares a volume (a Dockerfile's VOLUME) that it mounts nothing at is the app's
 * data, on the live remote Docker host (Daystrom): the driver mounts a kept volume of the workload's own name there,
 * which survives the remake and the destroy of its container, travels by its logical name in a snapshot and a move,
 * and goes only with the app's delete with its data.
 *
 * AIDEV-NOTE: the remake is the driver's own create over a container of the same record, the one every moved app's
 * restart, a shared folder's change and a remake on claims run (InstanceService.createPrepared). Measured on Daystrom
 * 2026-12-06 before kept volumes: a file in redis's /data was gone after that remake. Every Daystrom name this class
 * makes starts with {@code sf2e-}, {@code sf2g-} or {@code sf2h-}, its server row included.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs the enrolled remote host; runs via `zenit-dev test --all`
class KeptImageVolumesLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** An image that declares {@code VOLUME /data} and keeps running on its own. */
    private static final String IMAGE = "redis:7-alpine";

    /** The server row the runtime judges its Docker data disk's room on. */
    private static final String SERVER = "sf2e-daystrom";

    @TempDir
    Path captures;

    @Test
    void whatAnImageVolumeHoldsIsTheAppsDataUntilItsDeleteWithItsData() {
        LiveRemoteHost remote = LiveRemoteHost.requireAvailable();
        live(remote, () -> {
            DockerClient docker = remote.docker();
            DockerInstanceRuntime runtime = runtime(docker);
            InstanceSpec spec = spec("sf2e-kept-999301", 999_301);
            InstanceSpec moved = spec("sf2e-moved-999304", 999_304);
            String handle = spec.handle();
            String kept = DockerInstanceRuntime.keptImageVolumeName(handle, "/data");
            try {
                // 1. Made and started: /data is the kept volume of the workload's own name, no anonymous one.
                runtime.start(runtime.create(spec));
                assertThat(volumeMountsOf(docker, handle)).as("step 1: THE ASSERTION, /data is the kept volume")
                    .containsExactly("/data=" + kept);
                Map<String, String> logical = runtime.imageVolumes(spec);
                assertThat(logical).as("step 1: the image's volume by its logical name, the same for every handle")
                    .containsExactly(Map.entry(DockerInstanceRuntime.keptImageLogical("/data"), "/data"))
                    .isEqualTo(runtime.imageVolumes(moved));

                // 2. The app writes there.
                assertThat(docker.exec(handle, List.of("sh", "-c", "echo kept-across-remake > /data/sf2e-marker"))
                    .exitCode()).as("step 2: written").isZero();

                // 3. Its container is made again by the driver's create over it, as a restart of a moved app makes
                //    it, and started: the file is still there.
                runtime.stop(handle, 5);
                runtime.start(runtime.create(spec));
                assertThat(docker.exec(handle, List.of("cat", "/data/sf2e-marker")).output().trim())
                    .as("step 3: THE ASSERTION, what it wrote survived the remake").isEqualTo("kept-across-remake");
                assertThat(volumeMountsOf(docker, handle)).as("step 3: on the same kept volume")
                    .containsExactly("/data=" + kept);

                // 3b. Stopped, its files are reached through its files sibling, which mounts the same kept volume:
                //     the file the app wrote is listed, and a file written there is the app's once it starts again.
                runtime.stop(handle, 5);
                String sibling = runtime.browsableHandle(spec);
                assertThat(sibling).as("step 3b: a sibling, the app being stopped").isNotEqualTo(handle);
                assertThat(volumeMountsOf(docker, sibling)).as("step 3b: the sibling mounts the kept volume")
                    .containsExactly("/data=" + kept);
                assertThat(runtime.listDirectory(sibling, "/data", 100)).extracting(InstanceFileSupport.Entry::name)
                    .as("step 3b: THE ASSERTION, the files view lists what the app wrote").contains("sf2e-marker");
                runtime.writeFile(sibling, "/data/sf2e-through-files", "written-while-stopped".getBytes(
                    StandardCharsets.UTF_8), "0644", spec.ownerLabels());
                runtime.start(handle);
                // The driver's start and destroy end a sibling only beside a handle of its own scope, which this
                // test's prefixed one is not: it goes here as they end it beside a real app's.
                docker.removeContainer(sibling, true);
                assertThat(docker.exec(handle, List.of("cat", "/data/sf2e-through-files")).output().trim())
                    .as("step 3b: THE ASSERTION, the app sees what the files view wrote")
                    .isEqualTo("written-while-stopped");

                // 4. A snapshot captures the kept volume by its logical name; what is written after it is gone once
                //    it is restored as a snapshot restore does (destroy, the volume removed for the restore, made
                //    again, the payload written back).
                runtime.stop(handle, 5);
                List<VolumeSnapshotSupport.CapturedVolume> captured = runtime.captureVolumes(spec, logical,
                    this.captures, 64L * 1024 * 1024);
                assertThat(captured).extracting(VolumeSnapshotSupport.CapturedVolume::name)
                    .as("step 4: the image's volume captured").containsExactlyElementsOf(logical.keySet());
                runtime.start(handle);
                assertThat(docker.exec(handle, List.of("sh", "-c", "echo after > /data/sf2e-after")).exitCode())
                    .as("step 4: written after the snapshot").isZero();
                Map<String, Path> tars = new LinkedHashMap<>();
                captured.forEach(each -> tars.put(each.name(), each.file()));
                runtime.destroy(handle);
                assertThat(volumeNames(docker)).as("step 4: THE ASSERTION, the destroy keeps the app's data")
                    .contains(kept);
                runtime.removeVolumesForRestore(spec, logical, logical.keySet());
                runtime.create(spec);
                runtime.restoreVolumes(spec, logical, tars);
                runtime.start(handle);
                assertThat(List.of(docker.exec(handle, List.of("cat", "/data/sf2e-marker")).output().trim(),
                        docker.exec(handle, List.of("test", "-e", "/data/sf2e-after")).exitCode() != 0))
                    .as("step 4: THE ASSERTION, restored to what the snapshot held, only")
                    .containsExactly("kept-across-remake", true);

                // 5. Moved: a workload of another record (another handle, as a move's landing is) gets the payload
                //    under the same logical name into its own kept volume.
                runtime.create(moved);
                runtime.restoreVolumes(moved, runtime.imageVolumes(moved), tars);
                runtime.start(moved.handle());
                assertThat(docker.exec(moved.handle(), List.of("cat", "/data/sf2e-marker")).output().trim())
                    .as("step 5: THE ASSERTION, the moved app's kept volume holds the data")
                    .isEqualTo("kept-across-remake");

                // 6. Deleted with its data, the app's kept volume goes; nothing of another record's.
                runtime.destroy(handle);
                assertThat(runtime.removeImageVolumes(spec)).as("step 6: removed").containsExactly(kept);
                assertThat(volumeNames(docker)).as("step 6: THE ASSERTION, gone with the delete with its data")
                    .doesNotContain(kept)
                    .contains(DockerInstanceRuntime.keptImageVolumeName(moved.handle(), "/data"));
            } finally {
                runtime.destroy(handle);
                runtime.destroy(moved.handle());
                runtime.removeImageVolumes(spec);
                runtime.removeImageVolumes(moved);
            }
        });
    }

    /**
     * A container an older Hohenheim made, its /data on an anonymous volume and a second one nested under it, keeps what
     * it wrote there when the driver's create remakes it: a copy that ends short is refused with the old container and
     * its volumes as they were; a whole one carries /data alone, owner and mode included, the nested volume kept.
     */
    @Test
    void whatAnOlderContainerHeldInAnAnonymousVolumeIsCarriedIntoTheKeptOne() {
        LiveRemoteHost remote = LiveRemoteHost.requireAvailable();
        live(remote, () -> {
            CutArchiveReads transport = new CutArchiveReads(remote.dockerTransport());
            DockerClient docker = new DockerClient(transport);
            DockerInstanceRuntime runtime = runtime(docker);
            InstanceSpec spec = spec("sf2e-carry-999302", 999_302);
            String handle = spec.handle();
            String kept = DockerInstanceRuntime.keptImageVolumeName(handle, "/data");
            List<String> anonymous = new ArrayList<>();
            InstanceSpec moving = spec("sf2e-moving-999305", 999_305);
            InstanceSpec landed = spec("sf2e-landed-999306", 999_306);
            InstanceSpec service = spec("sf2g-service-999308", 999_308);
            String preLowered = "sf2g-stack-999307-web";
            InstanceSpec stopped = spec("sf2h-service-999309", 999_309);
            String rerun = "sf2h-stack-999310-web";
            InstanceSpec beside = spec("sf2h-beside-999311", 999_311);
            List<String> helpers = List.of("sf2h-seed-999311", "sf2h-read-999311");
            try {
                // 1. Made as a Hohenheim before kept volumes made it (no mount at /data, a volume of its own at
                //    /data/nested), started, and written to in both.
                docker.ensureImage(IMAGE, null);
                docker.createContainer(handle, new LinkedHashMap<>(Map.of("Image", IMAGE, "Labels", spec.ownerLabels(),
                    "HostConfig", Map.of("Mounts", List.of(Map.of("Type", "volume", "Target", "/data/nested"))))),
                    DockerContainerKind.HARDENING);
                docker.startContainer(handle);
                Map<String, String> before = mountsByPath(docker, handle);
                assertThat(before).as("step 1: /data and /data/nested on volumes other than the kept one")
                    .containsOnlyKeys("/data", "/data/nested").doesNotContainValue(kept);
                anonymous.addAll(before.values());
                assertThat(docker.exec(handle, List.of("sh", "-c", "echo carried > /data/sf2e-old"
                    + " && chown 999:1000 /data/sf2e-old && chmod 640 /data/sf2e-old"
                    + " && echo deep > /data/nested/sf2e-deep")).exitCode())
                    .as("step 1: written").isZero();
                // 1b. Stopped, its files view reaches the anonymous volume it still runs on, never an empty kept one.
                docker.stopContainer(handle, 5);
                String sibling = runtime.browsableHandle(spec);
                assertThat(mountsByPath(docker, sibling)).as("step 1b: THE ASSERTION, the sibling mounts that volume")
                    .containsEntry("/data", before.get("/data"));
                assertThat(runtime.listDirectory(sibling, "/data", 100)).extracting(InstanceFileSupport.Entry::name)
                    .as("step 1b: listing the file").contains("sf2e-old");

                // 2. A remake whose read of the old volume ends short is refused naming the path, and the old
                //    container, its volumes and its file stay as they were; no carrier is left.
                transport.cutNextArchiveRead(1200);
                Throwable refused = catchThrowable(() -> runtime.create(spec));
                assertThat(refused).as("step 2: THE ASSERTION, refused naming the path")
                    .isInstanceOf(DockerInstanceRuntime.CarryFailed.class).hasMessageContaining("/data");
                assertThat(List.of(mountsByPath(docker, handle), exists(docker, handle + "-carry"),
                        volumeNames(docker).containsAll(before.values())))
                    .as("step 2: THE ASSERTION, the old container and its volumes as they were, no carrier")
                    .containsExactly(before, false, true);
                docker.startContainer(handle);
                assertThat(docker.exec(handle, List.of("cat", "/data/sf2e-old")).output().trim())
                    .as("step 2: its file as it was").isEqualTo("carried");

                // 3. Made again whole by the driver's create, as a restart remakes it, and started: the file is in
                //    the kept volume as it was written; the nested volume was not walked into it and is kept,
                //    the carried one removed.
                runtime.stop(handle, 5);
                runtime.start(runtime.create(spec));
                assertThat(volumeMountsOf(docker, handle)).as("step 3: on the kept volume").containsExactly(
                    "/data=" + kept);
                assertThat(docker.exec(handle, List.of("stat", "-c", "%u:%g %a %n", "/data/sf2e-old")).output().trim())
                    .as("step 3: THE ASSERTION, carried with its owner and mode").isEqualTo("999:1000 640 /data/sf2e-old");
                assertThat(docker.exec(handle, List.of("cat", "/data/sf2e-old")).output().trim())
                    .as("step 3: THE ASSERTION, its content").isEqualTo("carried");
                assertThat(docker.exec(handle, List.of("test", "-e", "/data/nested/sf2e-deep")).exitCode())
                    .as("step 3: THE ASSERTION, the nested volume's file was not walked into /data").isNotZero();
                List<String> volumes = volumeNames(docker);
                assertThat(List.of(volumes.contains(before.get("/data")), volumes.contains(before.get("/data/nested"))))
                    .as("step 3: THE ASSERTION, the carried volume removed, the nested one kept unread")
                    .containsExactly(false, true);

                // 4. (SF2f) Another such container is moved: its volume is captured by the logical name of the kept
                //    one, its removal on the source carries what it held into the source's kept volume first (never
                //    removed unread), and the payload lands in the destination's own kept volume.
                docker.createContainer(moving.handle(), new LinkedHashMap<>(Map.of("Image", IMAGE,
                    "Labels", moving.ownerLabels())), DockerContainerKind.HARDENING);
                docker.startContainer(moving.handle());
                String movingAnonymous = mountsByPath(docker, moving.handle()).get("/data");
                anonymous.add(movingAnonymous);
                assertThat(docker.exec(moving.handle(), List.of("sh", "-c", "echo moved > /data/sf2e-moved"))
                    .exitCode()).as("step 4: written").isZero();
                runtime.stop(moving.handle(), 5);
                Map<String, String> logical = runtime.imageVolumes(moving);
                Map<String, Path> tars = new LinkedHashMap<>();
                runtime.captureVolumes(moving, logical, this.captures, 64L * 1024 * 1024)
                    .forEach(each -> tars.put(each.name(), each.file()));
                runtime.destroy(moving.handle());
                String movingKept = DockerInstanceRuntime.keptImageVolumeName(moving.handle(), "/data");
                assertThat(List.of(volumeNames(docker).contains(movingKept),
                        volumeNames(docker).contains(movingAnonymous)))
                    .as("step 4: THE ASSERTION, the source's removal carried it into its kept volume, the old one gone")
                    .containsExactly(true, false);
                runtime.create(landed);
                runtime.restoreVolumes(landed, runtime.imageVolumes(landed), tars);
                runtime.start(landed.handle());
                assertThat(docker.exec(landed.handle(), List.of("cat", "/data/sf2e-moved")).output().trim())
                    .as("step 4: THE ASSERTION, the moved app reads it in its own kept volume").isEqualTo("moved");

                // 5. (SF2g) A stack service as an older Hohenheim's deployer ran it, before services were apps: named
                //    for its stack, labelled with the stack's record, /data on an anonymous volume holding a file. The
                //    stack deploy's retirement of it carries the file into the service app's kept volume before the
                //    container goes, then removes the carried volume; the app made after it reads the file.
                docker.createContainer(preLowered, new LinkedHashMap<>(Map.of("Image", IMAGE,
                    "Labels", OwnerLabels.of(StackModel.MODEL_ID, 999_307))), DockerContainerKind.HARDENING);
                docker.startContainer(preLowered);
                String preLoweredAnonymous = mountsByPath(docker, preLowered).get("/data");
                anonymous.add(preLoweredAnonymous);
                assertThat(docker.exec(preLowered, List.of("sh", "-c", "echo served > /data/sf2g-service"))
                    .exitCode()).as("step 5: written").isZero();
                assertThat(DockerInstanceRuntime.retireOwned(docker, preLowered, StackModel.MODEL_ID, 999_307, service,
                    DockerInstanceRuntime.roomOn(SERVER, docker), SERVER)).as("step 5: retired").isTrue();
                String serviceKept = DockerInstanceRuntime.keptImageVolumeName(service.handle(), "/data");
                assertThat(List.of(exists(docker, preLowered), volumeNames(docker).contains(preLoweredAnonymous),
                        volumeNames(docker).contains(serviceKept)))
                    .as("step 5: THE ASSERTION, the old container gone, its anonymous volume carried and removed")
                    .containsExactly(false, false, true);
                runtime.start(runtime.create(service));
                assertThat(docker.exec(service.handle(), List.of("cat", "/data/sf2g-service")).output().trim())
                    .as("step 5: THE ASSERTION, the service app reads it in its kept volume").isEqualTo("served");

                // 6. (SF2h) Another such predecessor, RUNNING, whose copy of /data ends short: its retirement fails
                //    naming the path, and the container it stopped for the copy runs again with its file; neither the
                //    fresh nor the kept volume the carry made is left, and its note on the server's list is withdrawn.
                //    Retired again, it goes and the file is in the kept volume.
                docker.createContainer(rerun, new LinkedHashMap<>(Map.of("Image", IMAGE,
                    "Labels", OwnerLabels.of(StackModel.MODEL_ID, 999_310))), DockerContainerKind.HARDENING);
                docker.startContainer(rerun);
                String rerunAnonymous = mountsByPath(docker, rerun).get("/data");
                anonymous.add(rerunAnonymous);
                assertThat(docker.exec(rerun, List.of("sh", "-c", "echo running > /data/sf2h-run")).exitCode())
                    .as("step 6: written").isZero();
                String stoppedKept = DockerInstanceRuntime.keptImageVolumeName(stopped.handle(), "/data");
                transport.cutNextArchiveRead(1200);
                Throwable cut = catchThrowable(() -> DockerInstanceRuntime.retireOwned(docker, rerun,
                    StackModel.MODEL_ID, 999_310, stopped, DockerInstanceRuntime.roomOn(SERVER, docker), SERVER));
                assertThat(cut).as("step 6: THE ASSERTION, refused naming the path")
                    .isInstanceOf(DockerInstanceRuntime.CarryFailed.class).hasMessageContaining("/data");
                Row server = Models.get(HostModel.class).findByName(SERVER);
                assertThat(List.of(running(docker, rerun),
                        docker.exec(rerun, List.of("cat", "/data/sf2h-run")).output().trim(),
                        volumeNames(docker).contains(stoppedKept), volumeNames(docker).contains(stoppedKept + "-next"),
                        exists(docker, stopped.handle() + "-carry"), KeptOldVolumes.onServer(server).stream()
                            .anyMatch(note -> note.volume().equals(rerunAnonymous))))
                    .as("step 6: THE ASSERTION, it runs again with its file; no kept, fresh or carrier left, no note")
                    .containsExactly(true, "running", false, false, false, false);
                assertThat(DockerInstanceRuntime.retireOwned(docker, rerun, StackModel.MODEL_ID, 999_310, stopped,
                    DockerInstanceRuntime.roomOn(SERVER, docker), SERVER)).as("step 6: retired again").isTrue();
                runtime.start(runtime.create(stopped));
                assertThat(List.of(exists(docker, rerun), docker.exec(stopped.handle(), List.of("cat",
                        "/data/sf2h-run")).output().trim(), volumeNames(docker).contains(stoppedKept + "-next")))
                    .as("step 6: THE ASSERTION, gone, its file in the kept volume, no fresh one left")
                    .containsExactly(false, "running", false);

                // 7. (SF2h) An app's container with /data on an anonymous volume holding a file, while the app's kept
                //    volume there is already on the daemon holding a file of its own: its remake copies nothing over
                //    it, the new container mounts the kept volume as it was, and the old volume is kept with its file,
                //    noted on the server's list (no app row names the record) rather than removed.
                String besideKept = DockerInstanceRuntime.keptImageVolumeName(beside.handle(), "/data");
                docker.createContainer(helpers.get(0), new LinkedHashMap<>(Map.of("Image", IMAGE,
                    "Labels", beside.ownerLabels(), "HostConfig", Map.of("Mounts", List.of(Map.of("Type", "volume",
                        "Source", besideKept, "Target", "/data", "VolumeOptions",
                        Map.of("Labels", beside.ownerLabels())))))), DockerContainerKind.HARDENING);
                docker.startContainer(helpers.get(0));
                assertThat(docker.exec(helpers.get(0), List.of("sh", "-c", "echo kept > /data/sf2h-kept")).exitCode())
                    .as("step 7: the kept volume written").isZero();
                docker.removeContainer(helpers.get(0), true);
                docker.createContainer(beside.handle(), new LinkedHashMap<>(Map.of("Image", IMAGE,
                    "Labels", beside.ownerLabels())), DockerContainerKind.HARDENING);
                docker.startContainer(beside.handle());
                String besideAnonymous = mountsByPath(docker, beside.handle()).get("/data");
                anonymous.add(besideAnonymous);
                assertThat(docker.exec(beside.handle(), List.of("sh", "-c", "echo old > /data/sf2h-old")).exitCode())
                    .as("step 7: the old volume written").isZero();
                runtime.stop(beside.handle(), 5);
                runtime.start(runtime.create(beside));
                docker.createContainer(helpers.get(1), new LinkedHashMap<>(Map.of("Image", IMAGE,
                    "HostConfig", Map.of("Mounts", List.of(Map.of("Type", "volume", "Source", besideAnonymous,
                        "Target", "/old"))))), DockerContainerKind.HARDENING);
                docker.startContainer(helpers.get(1));
                assertThat(List.of(mountsByPath(docker, beside.handle()).get("/data"),
                        docker.exec(beside.handle(), List.of("cat", "/data/sf2h-kept")).output().trim(),
                        docker.exec(beside.handle(), List.of("test", "-e", "/data/sf2h-old")).exitCode() != 0,
                        docker.exec(helpers.get(1), List.of("cat", "/old/sf2h-old")).output().trim(),
                        KeptOldVolumes.onServer(Models.get(HostModel.class).findByName(SERVER)).stream()
                            .anyMatch(note -> note.volume().equals(besideAnonymous))))
                    .as("step 7: THE ASSERTION, on the kept volume as it was, nothing copied over it; the old volume"
                        + " kept with its file and noted")
                    .containsExactly(besideKept, "kept", true, "old", true);
            } finally {
                for (String helper : helpers) {
                    if (exists(docker, helper)) {
                        docker.removeContainer(helper, true);
                    }
                }
                if (exists(docker, rerun)) {
                    docker.removeContainer(rerun, true);
                }
                runtime.destroy(handle);
                runtime.removeImageVolumes(spec);
                for (InstanceSpec each : List.of(moving, landed, service, stopped, beside)) {
                    runtime.destroy(each.handle());
                    runtime.removeImageVolumes(each);
                }
                if (exists(docker, preLowered)) {
                    docker.removeContainer(preLowered, true);
                }
                for (String volume : anonymous) {
                    try {
                        docker.removeVolume(volume, true);
                    } catch (DockerClient.ApiException gone) {
                        // removed by the remake already
                    }
                }
            }
        });
    }

    /** A live body: it runs against the served app's database, the test's server row enrolled and pinned. */
    @FunctionalInterface
    private interface LiveBody {
        void run() throws IOException;
    }

    private static void live(LiveRemoteHost remote, LiveBody body) {
        Db.run(APP.database(), () -> {
            try {
                Row host = remote.enrol(SERVER);
                assertThat(HostKeys.scanAndPin(host).fingerprint()).as("setup: the operator's key")
                    .isEqualTo(remote.fingerprint());
                HostKeys.confirm(Models.get(HostModel.class).findByName(SERVER));
                body.run();
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
        });
    }

    private static DockerInstanceRuntime runtime(DockerClient docker) {
        return new DockerInstanceRuntime(docker, new WorkloadNetworkPolicy((args, stdin) -> {
            throw new AssertionError("a shared-bridge workload asks no nft");
        }, () -> true), NetworkPosture.SHARED_BRIDGE, Egress.OPEN, null, SERVER);
    }

    private static InstanceSpec spec(String handle, int instanceId) {
        return InstanceSpec.builder(handle, IMAGE, ResourceLimits.none(), DockerContainerKind.HARDENING,
            OwnerLabels.of(InstanceModel.MODEL_ID, instanceId)).build();
    }

    /** @return the container's volume mounts as {@code <destination>=<volume name>} */
    private static List<String> volumeMountsOf(DockerClient docker, String handle) throws IOException {
        List<String> mounts = new ArrayList<>();
        mountsByPath(docker, handle).forEach((path, name) -> mounts.add(path + "=" + name));
        return mounts;
    }

    /** @return the container's volume names by destination */
    private static Map<String, String> mountsByPath(DockerClient docker, String handle) throws IOException {
        Map<String, String> mounts = new LinkedHashMap<>();
        if (docker.inspectContainer(handle).get("Mounts") instanceof List<?> listed) {
            for (Object each : listed) {
                if (each instanceof Map<?, ?> mount && "volume".equals(mount.get("Type"))) {
                    mounts.put(String.valueOf(mount.get("Destination")), String.valueOf(mount.get("Name")));
                }
            }
        }
        return mounts;
    }

    private static List<String> volumeNames(DockerClient docker) throws IOException {
        List<String> names = new ArrayList<>();
        for (Object each : docker.listVolumes()) {
            if (each instanceof Map<?, ?> volume) {
                names.add(String.valueOf(volume.get("Name")));
            }
        }
        return names;
    }

    private static boolean exists(DockerClient docker, String container) throws IOException {
        try {
            docker.inspectContainer(container);
            return true;
        } catch (DockerClient.ApiException e) {
            if (e.isNotFound()) {
                return false;
            }
            throw e;
        }
    }

    private static boolean running(DockerClient docker, String container) throws IOException {
        return docker.inspectContainer(container).get("State") instanceof Map<?, ?> state
            && Boolean.TRUE.equals(state.get("Running"));
    }

    /** The real daemon's transport, whose next archive read can be made to end after so many bytes. */
    private static final class CutArchiveReads implements DockerTransport, DockerStreamTransport {

        private final ProcessDockerTransport real;

        private volatile long cut = -1;

        CutArchiveReads(ProcessDockerTransport real) {
            this.real = real;
        }

        void cutNextArchiveRead(long bytes) {
            this.cut = bytes;
        }

        @Override
        public byte[] roundTrip(byte[] request, long timeoutMs) throws IOException {
            return this.real.roundTrip(request, timeoutMs);
        }

        @Override
        public byte[] roundTrip(byte[] request, long timeoutMs, long maxResponseBytes) throws IOException {
            return this.real.roundTrip(request, timeoutMs, maxResponseBytes);
        }

        @Override
        public @NonNull DockerStreamConnection openStream(byte @NonNull [] request, long connectTimeoutMs)
                throws IOException {
            DockerStreamConnection connection = this.real.openStream(request, connectTimeoutMs);
            String line = new String(request, 0, Math.min(request.length, 512), StandardCharsets.ISO_8859_1);
            long after = this.cut;
            if (after < 0 || !line.startsWith("GET ") || !line.split("\r\n", 2)[0].contains("/archive?")) {
                return connection;
            }
            this.cut = -1;
            return new DockerStreamConnection() {
                private long left = after;

                @Override
                public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
                    if (this.left <= 0) {
                        return -1;
                    }
                    int read = connection.read(buffer, offset, (int) Math.min(length, this.left));
                    if (read > 0) {
                        this.left -= read;
                    }
                    return read;
                }

                @Override
                public void write(byte @NonNull [] data) throws IOException {
                    connection.write(data);
                }

                @Override
                public void close() {
                    connection.close();
                }

                @Override
                public boolean isReleased() {
                    return connection.isReleased();
                }

                @Override
                public @NonNull String diagnostics() {
                    return connection.diagnostics();
                }
            };
        }
    }
}
