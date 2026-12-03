package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.VariableKind;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.game.GamePackages;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Game-server app rows on this machine as a deploy and a status sweep would leave them.
 *
 * AIDEV-NOTE: a helper another test class calls lives on a class like this one, never on a test class: protoblast's
 * ClasspathReload refuses to reload an edited test class that another class file names.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class GameAppRows {

    private GameAppRows() {
    }

    /**
     * A running app on this machine whose ports are the fake server's, asked with the secret its variable holds:
     * made from the template when one is named, else carrying its own package.
     */
    public static int packagedApp(String name, Integer templateId, String ownPackage, FakeMinecraftServer server,
                                  String passwordVariable) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("image", "itzg/minecraft-server");
        settings.put(InstanceKindFields.PLAY_PAGE, true);
        settings.put(PublishedPort.FIELD, Map.of(
            "game", server.port() + ":25565/" + PublishedPort.TCP,
            "rcon", PublishedPort.LOOPBACK + ":" + server.rconPort() + ":25575/" + PublishedPort.TCP));
        if (ownPackage != null) {
            settings.put(GamePackages.SETTING, ownPackage);
        }
        row.set(InstanceModel.SETTINGS, settings);
        row.set(InstanceModel.TEMPLATE_ID, templateId);
        row.set(InstanceModel.HOST_ID, HostModel.localHostId());
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        new InstanceVariables().setValue(id, null, passwordVariable, VariableKind.SECRET.token(), "rcon-g2-secret");
        running(id, InstanceModel.STATUS_RUNNING);
        return id;
    }

    /**
     * Sets the stored status the page reads, as a sweep that saw it would, and when it started: running for 2h46m,
     * starting for 38 seconds.
     */
    public static void running(int instanceId, String status) {
        var update = Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(InstanceModel.STATUS, status);
        if (InstanceModel.STATUS_RUNNING.equals(status)) {
            update = update.assign(InstanceModel.STARTED_AT, Now.instant().minusSeconds(2 * 3600 + 46 * 60));
        } else if (InstanceModel.STATUS_STARTING.equals(status)) {
            update = update.assign(InstanceModel.STARTED_AT, Now.instant().minusSeconds(38));
        }
        update.updateAll();
    }
}
