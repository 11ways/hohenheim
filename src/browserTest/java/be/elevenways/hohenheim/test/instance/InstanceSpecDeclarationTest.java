package be.elevenways.hohenheim.test.instance;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.RuntimeImageModel;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.database.ManagedDatabase;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceDeclarations;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.instance.ImageOrigin;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a kind DECLARES lands on its spec, and what it declares nothing for carries the
 * tier's documented default -- walked across the three instance kinds.
 *
 * AIDEV-NOTE: written 2026-08-13 with the {@link InstanceSpec} builder that replaced the
 * ladder of five positional convenience constructors, and it is the guard that made the
 * replacement safe to do. The ladder encoded every default POSITIONALLY, so the migration
 * could silently change one (a {@code guestAgent} that flipped to false makes every
 * exec-driven operation refuse by name; an {@code imageOrigin} that flipped to PREPARED
 * stops an image being fetched at all) with nothing failing until a live daemon saw it.
 * The defaults are BEHAVIOUR, not formatting, which is why they are asserted by name here
 * rather than left to whichever live test happens to trip over one.
 */
class InstanceSpecDeclarationTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** OwnerLabels resolves the controller identity out of the database. */

    @Test
    void everyKindCarriesWhatItDeclaresAndTheTierDefaultForWhatItDoesNot() {
        // 1. THE FLOOR: a Docker container declaring nothing but an image. Every
        //    component the kind has no answer for must read as "not declared", never as
        //    an accidental value the driver would then act on.
        InstanceSpec bare = new DockerContainerKind().specFor(7301, Map.of("image", "nginx"));
        assertThat(bare.image()).as("step 1: the declared image lands").isEqualTo("nginx");
        assertThat(bare.command()).as("step 1: no command override").isNull();
        assertThat(bare.env()).as("step 1: no environment").isEmpty();
        assertThat(bare.volumes()).as("step 1: no named volumes").isEmpty();
        assertThat(bare.binds()).as("step 1: no host bind mounts").isEmpty();
        assertThat(bare.publications()).as("step 1: no port publication").isEmpty();
        assertThat(bare.publication()).as("step 1: and its single-publication reading agrees")
            .isNull();
        assertThat(bare.cloudInitUserData()).as("step 1: no cloud-init").isNull();
        assertThat(bare.imageFingerprint()).as("step 1: no pinned fingerprint").isNull();
        assertThat(bare.imageOrigin())
            .as("step 1: the CATALOG origin -- a container image is fetched by reference")
            .isEqualTo(ImageOrigin.CATALOG);
        assertThat(bare.secureBoot()).as("step 1: no Secure Boot claim").isFalse();
        assertThat(bare.guestAgent())
            .as("step 1: the guest-agent claim defaults TRUE -- false makes an exec-driven"
                + " operation refuse by name, so a flipped default is a broken tier")
            .isTrue();
        assertThat(bare.tmpfs()).as("step 1: no RAM-backed scratch").isEmpty();
        assertThat(bare.healthCheck()).as("step 1: no declared health probe").isNull();
        assertThat(bare.rootDiskGb()).as("step 1: root inherited from the image").isNull();
        assertThat(bare.networkLimitMbit()).as("step 1: the wire is unshaped").isNull();
        assertThat(bare.hardening())
            .as("step 1: the kind's DECLARED isolation profile, never an inherited one")
            .isEqualTo(DockerContainerKind.HARDENING);
        assertThat(bare.ownerLabels()).as("step 1: attribution rides the spec").isNotEmpty();

        // 2. The SAME kind with declarations: each lands in its own component, and none
        //    of the step-1 defaults moves as a side effect.
        InstanceSpec declared = new DockerContainerKind().specFor(7302, Map.of(
            "image", "redis", "tag", "7",
            "command", "redis-server --appendonly yes",
            "environment_variables", Map.of("TZ", "UTC"),
            "container_port", 6379, "shm_size_mb", 128, "process_limit", 1024));
        assertThat(declared.image()).as("step 2: the tag is folded into the reference")
            .isEqualTo("redis:7");
        assertThat(declared.command())
            .as("step 2: the command override is split into argv")
            .containsExactly("redis-server", "--appendonly", "yes");
        assertThat(declared.env()).as("step 2: the declared environment").containsEntry("TZ", "UTC");
        assertThat(declared.volumes())
            .as("step 2: the plain container kind mounts no named volume: its volumes are its declared folders")
            .isEmpty();
        assertThat(declared.binds()).as("step 2: and this record declares none").isEmpty();
        assertThat(declared.publication()).as("step 2: the declared port").isNotNull();
        assertThat(declared.publication().containerPort()).as("step 2: on its number")
            .isEqualTo(6379);
        assertThat(declared.guestAgent())
            .as("step 2: and an unrelated default is untouched by all of that").isTrue();
        assertThat(declared.rootDiskGb()).as("step 2: as is this one").isNull();
        assertThat(declared.tmpfs()).as("step 2: the shared memory size is a RAM-backed /dev/shm of that size")
            .isEqualTo(Map.of("/dev/shm", 128L * 1024 * 1024));
        assertThat(declared.limits().processes()).as("step 2: and its own process limit").isEqualTo(1024);

        // 3. THE PAIR THE ARITY TRAP DROPPED: an Incus VM declares root disk AND the
        //    bandwidth ceiling, plus the two booleans no other kind moves. All four are
        //    the components a call site one argument short used to mis-bind.
        InstanceSpec vm = new VmKind().specFor(7303, Map.of(
            "image", "ubuntu/24.04", "root_disk_gb", 40, "network_limit_mbit", 100,
            "secure_boot", true, "guest_agent", false, "cloud_init", "#cloud-config\n"));
        assertThat(vm.rootDiskGb()).as("step 3: the declared root disk").isEqualTo(40);
        assertThat(vm.networkLimitMbit()).as("step 3: the declared bandwidth ceiling")
            .isEqualTo(100);
        assertThat(vm.secureBoot()).as("step 3: the declared Secure Boot requirement").isTrue();
        assertThat(vm.guestAgent())
            .as("step 3: a DECLARED absence of a guest agent, not the default").isFalse();
        assertThat(vm.cloudInitUserData()).as("step 3: the rendered cloud-init")
            .isEqualTo("#cloud-config\n");
        assertThat(vm.publications())
            .as("step 3: a VM is structurally publication-free").isEmpty();

        // 4. An Incus container: the two quota components land, and the absences the kind
        //    calls structural really are absences on the spec the driver receives.
        InstanceSpec container = new SystemContainerKind().specFor(7304, Map.of(
            "image", "images:debian/12", "root_disk_gb", 10, "network_limit_mbit", 50,
            "environment_variables", Map.of("LANG", "C.UTF-8")));
        assertThat(container.rootDiskGb()).as("step 4: the declared root disk").isEqualTo(10);
        assertThat(container.networkLimitMbit()).as("step 4: the declared ceiling").isEqualTo(50);
        assertThat(container.env()).as("step 4: the declared environment")
            .containsEntry("LANG", "C.UTF-8");
        assertThat(container.command()).as("step 4: a system container boots its own init")
            .isNull();
        assertThat(container.volumes()).as("step 4: the rootfs IS the persistent state")
            .isEmpty();
        assertThat(container.publications()).as("step 4: no proxy devices yet").isEmpty();
        assertThat(container.healthCheck())
            .as("step 4: and no health probe -- only a stack service declares one").isNull();

        // 5. A kind declaring RAM-backed mounts of its own beside the shared memory its settings set: both hold, the
        //    ephemeral database's data directory and its /dev/shm, never one replacing the other.
        InstanceSpec database = new DatabaseContainerKind().specFor(7305, Map.of(
            "engine", "postgres", "ephemeral", true, "shm_size_mb", 256));
        assertThat(database.tmpfs().keySet()).as("step 5: its data directory and its shared memory are both mounted")
            .containsExactlyInAnyOrder(ManagedDatabase.Engine.POSTGRES.dataPath(
                ManagedDatabase.Engine.POSTGRES.imageOf(null)), "/dev/shm");

        // 6. A workspace sizes its shared memory on a Docker server; on an Incus server, whose driver mounts none, the
        //    size is refused in words at the write. Its process limit is taken on both.
        Row image = Models.get(RuntimeImageModel.class).createEmptyRow();
        image.set(RuntimeImageModel.NAME, "spec-image");
        image.set(RuntimeImageModel.DOCKER_IMAGE, "hohenheim/spec:1");
        image.set(RuntimeImageModel.BUILD_CONTEXT, "images/spec-image");
        image.set(RuntimeImageModel.ENABLED, true);
        Models.get(RuntimeImageModel.class).save(image);
        Row workspace = record(WorkspaceKind.ID.toString(), Map.of("shm_size_mb", 256, "process_limit", 1024));
        workspace.set(InstanceModel.RUNTIME_IMAGE_ID, image.get(RuntimeImageModel.ID));
        workspace.set(InstanceModel.HOST_ID, HostFixtures.admittedDockerHost("spec-docker", 16_384));
        Models.get(InstanceModel.class).save(workspace);
        assertThat(new WorkspaceKind().specFor(workspace.get(InstanceModel.ID), InstanceModel.settingsOf(workspace))
            .tmpfs()).as("step 6: a workspace's shared memory").isEqualTo(Map.of("/dev/shm", 256L * 1024 * 1024));
        workspace.set(InstanceModel.HOST_ID, HostFixtures.admittedIncusHost("spec-incus"));
        assertThat(refusalsOf(workspace)).as("step 6: refused on Incus").containsExactly("shm_size_not_docker");

        // 7. The size an application is given meets the refusals a container's does: at least 1 MB, and at most its
        //    maximum memory, the 512 MB its releases are capped at where it sets none.
        String application = ApplicationKind.ID.toString();
        assertThat(refusalsOf(record(application, Map.of("image", "nginx", "shm_size_mb", 0))))
            .as("step 7: nothing is no size").containsExactly("shm_size_below_one");
        assertThat(refusalsOf(record(application, Map.of("image", "nginx", "shm_size_mb", 513))))
            .as("step 7: above the memory of its kind").containsExactly("shm_size_above_memory");
        assertThat(refusalsOf(record(application, Map.of("image", "nginx", "shm_size_mb", 513, "memory_limit_mb",
            1024)))).as("step 7: within its own maximum").isEmpty();
    }

    /** @return an unsaved record of the kind with these settings */
    private static Row record(String kind, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, "spec-record");
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        return row;
    }

    /** @return the refusals a create of the record would meet, by their word keys */
    private static List<String> refusalsOf(Row row) {
        return InstanceDeclarations.judge(row, null).all().stream().map(refusal -> refusal.message().key()).toList();
    }
}
