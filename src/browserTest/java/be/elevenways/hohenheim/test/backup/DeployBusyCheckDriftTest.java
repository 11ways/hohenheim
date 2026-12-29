package be.elevenways.hohenheim.test.backup;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.DatabaseDumpModel;
import be.elevenways.hohenheim.model.BackupStatus;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.server.backup.borg.BorgStorageKind;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What {@code tools/deploy-host.sh} asks a server's database before its restart is worded as the models store it.
 *
 * AIDEV-NOTE: the script cannot read the models, and a word renamed there would make every busy server read as quiet;
 * that the question answers right on a database of these columns is deploy-host.test.sh's to prove.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DeployBusyCheckDriftTest {

    @Test
    void theDeployAsksForWorkInTheModelsOwnWords() throws IOException {
        String script = Files.readString(Path.of("tools/deploy-host.sh"));
        String uploading = "x.status = '" + BackupStatus.UPLOADING.key() + "'";

        assertThat(script).as("a backup being sent")
            .contains("FROM " + new InstanceBackupModel().getTableName() + " AS x")
            .contains("x." + InstanceBackupModel.INSTANCE_ID.getName()).contains(uploading);
        assertThat(InstanceBackupModel.STATUS.getName()).as("its status column").isEqualTo("status");
        assertThat(script).as("a dump being sent")
            .contains("FROM " + new DatabaseDumpModel().getTableName() + " AS x")
            .contains("x." + DatabaseDumpModel.DATABASE_NAME.getName());
        assertThat(script).as("an app being copied")
            .contains("FROM " + new InstanceModel().getTableName() + " AS x WHERE x." + InstanceModel.STATUS.getName()
                + " = '" + InstanceModel.STATUS_CAPTURING + "' AND x." + InstanceModel.DELETED_AT.getName()
                + " IS NULL");
        assertThat(script).as("a release under way")
            .contains("FROM " + new ReleaseOperationModel().getTableName() + " AS x WHERE x."
                + ReleaseOperationModel.FINISHED_AT.getName() + " IS NULL");
        assertThat(script).as("a Borg storage, whose helper outlives the restart")
            .contains("JOIN " + new BackupTargetModel().getTableName() + " AS t ON t.id = x."
                + InstanceBackupModel.TARGET_ID.getName())
            .contains("t." + BackupTargetModel.KIND.getName() + " = '" + BorgStorageKind.ID + "'");
    }
}
