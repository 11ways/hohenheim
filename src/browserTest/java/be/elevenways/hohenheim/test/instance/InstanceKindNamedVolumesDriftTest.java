package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.NamedVolumeSettings;
import be.elevenways.hohenheim.server.database.DatabaseContainerKind;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.instance.InstanceKindHandler;
import be.elevenways.hohenheim.server.instance.InstanceKinds;
import be.elevenways.hohenheim.server.instance.StaticSiteKind;
import be.elevenways.hohenheim.server.instance.SystemContainerKind;
import be.elevenways.hohenheim.server.instance.VmKind;
import be.elevenways.hohenheim.server.instance.WorkspaceKind;
import be.elevenways.hohenheim.server.stack.StackServiceKind;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every instance kind says what a deploy of an older Hohenheim may have left of it in Docker named volumes, and does
 * what it says: a kind whose named volumes move names them and mounts folders, one that keeps them mounts them still,
 * and every other names none; the rollback's moved check reads the keys the moves take away.
 *
 * AIDEV-NOTE: R14 U4 (2026-12-02): no kind may mount a new empty folder over data an older deploy left in a named
 * volume. The declaration is abstract on the kind seam (no default), so a new kind does not compile without it; this
 * step holds each answer to the kind's behaviour.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class InstanceKindNamedVolumesDriftTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @Test
    void everyKindSaysWhatAnOlderDeployLeftInNamedVolumesAndDoesIt() throws IOException {
        // Settings as an older Hohenheim stored them, every key it named a named volume by present at once.
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("image", "fixture/legacy");
        legacy.put("engine", "postgres");
        legacy.put(NamedVolumeSettings.KEY, Map.of("data", "/data"));
        legacy.put(DatabaseContainerKind.LEGACY_DATA_VOLUME, "fixture-legacy-data");

        // 1. The registry holds every production kind, each with its declaration.
        Map<String, InstanceKindHandler.NamedVolumes> declared = new TreeMap<>();
        for (String id : InstanceKinds.kindsWhere(kind -> true)) {
            declared.put(id, InstanceKinds.getHandler(id).namedVolumes());
        }
        assertThat(declared).as("step 1: THE ASSERTION, the production kinds' declarations")
            .containsEntry(DockerContainerKind.ID.toString(), InstanceKindHandler.NamedVolumes.MOVED)
            .containsEntry(DatabaseContainerKind.ID.toString(), InstanceKindHandler.NamedVolumes.MOVED)
            .containsEntry(StackServiceKind.ID.toString(), InstanceKindHandler.NamedVolumes.KEPT)
            .containsEntry(WorkspaceKind.ID.toString(), InstanceKindHandler.NamedVolumes.NONE)
            .containsEntry(ApplicationKind.ID.toString(), InstanceKindHandler.NamedVolumes.NONE)
            .containsEntry(ReleaseKind.ID.toString(), InstanceKindHandler.NamedVolumes.NONE)
            .containsEntry(StaticSiteKind.ID.toString(), InstanceKindHandler.NamedVolumes.NONE)
            .containsEntry(SystemContainerKind.ID.toString(), InstanceKindHandler.NamedVolumes.NONE)
            .containsEntry(VmKind.ID.toString(), InstanceKindHandler.NamedVolumes.NONE);

        // 2-4. Each kind does what it declares.
        Set<String> takenAway = new TreeSet<>();
        int instanceId = 7400;
        for (Map.Entry<String, InstanceKindHandler.NamedVolumes> each : declared.entrySet()) {
            String id = each.getKey();
            InstanceKindHandler kind = InstanceKinds.getHandler(id);
            Map<String, InstanceKindHandler.NamedVolume> toMove = kind.namedVolumesToMove(++instanceId, legacy);
            switch (each.getValue()) {
                case MOVED -> {
                    // 2. Its deploy mounts folders, so the move carries what the older deploy left, by name, and takes
                    //    the key that named it out of its settings.
                    assertThat(kind.supportsVolumes()).as("step 2: %s mounts Hohenheim folders", id).isTrue();
                    assertThat(toMove).as("step 2: %s names the named volumes its move carries", id).isNotEmpty();
                    Set<String> dropped = new TreeSet<>(legacy.keySet());
                    dropped.removeAll(kind.withoutNamedVolumes(legacy).keySet());
                    assertThat(dropped).as("step 2: %s's move takes a key out of its settings", id).isNotEmpty();
                    takenAway.addAll(dropped);
                }
                case KEPT -> {
                    // 3. It mounts its named volumes still, and nothing reads them as owed a move.
                    assertThat(kind.specFor(instanceId, legacy).volumes())
                        .as("step 3: %s mounts its Docker named volumes", id).isNotEmpty();
                    assertThat(toMove).as("step 3: %s is never owed a move", id).isEmpty();
                }
                case NONE -> assertThat(toMove).as("step 4: %s names no named volume to move", id).isEmpty();
            }
        }

        // 5. The rollback refuses over a move (R14): its moved check reads exactly the keys the moves take away.
        assertThat(takenAway).as("step 5: the moves take these keys away")
            .isEqualTo(new TreeSet<>(List.of(NamedVolumeSettings.KEY, DatabaseContainerKind.LEGACY_DATA_VOLUME)));
        String rollback = Files.readString(Path.of("tools/deploy-host.sh"));
        for (String key : takenAway) {
            assertThat(rollback).as("step 5: THE ASSERTION, the rollback's moved check reads %s", key)
                .contains("p.settings, '\\$." + key + "'").contains("n.settings, '\\$." + key + "'");
        }
    }
}
