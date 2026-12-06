package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Stats tab renders for an instance on every runtime, running or not: the part a server's page draws (hh-usage),
 * read from the apps' kept figures.
 *
 * Pinned defect (QA 2026-08-29, F2): the tab was a 500 for every running instance -- the
 * template handed a ref straight to a chart's List property, and the only render test ever
 * written asked a STOPPED instance. The Incus host below is the case the finding named; the
 * Docker one proves nothing is per runtime.
 */
class InstanceStatsPageTest extends HohenheimHttpTestBase {

    private static final String PREFIX = "statspage-";

    private static Integer incusHostId;
    private static Integer incusInstanceId;
    private static Integer dockerInstanceId;
    private static Integer stoppedInstanceId;

    /**
     * AIDEV-NOTE: deliberately NO {@code HostFixtures.admitLocal()} here. The stats page
     * reads the host's RUNTIME only, and admitting the shared local host would leak into
     * every class in this JVM (ProjectOwnershipTest expects it unadmitted, so a tenant
     * deploy is refused by PLACEMENT rather than reaching a daemon). The Incus host is a
     * private row that is deleted again below.
     */
    @BeforeAll
    static void seed() {
        Model servers = Models.get(HostModel.class);
        Row incus = servers.createEmptyRow();
        incus.set(HostModel.NAME, PREFIX + "incus");
        incus.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
        incus.set(HostModel.MODE, HostModel.MODE_LOCAL);
        servers.save(incus);
        incusHostId = incus.get(HostModel.ID);

        incusInstanceId = instance(PREFIX + "vm", "hohenheim:system_container", incusHostId,
            InstanceModel.STATUS_RUNNING);
        dockerInstanceId = instance(PREFIX + "web", "hohenheim:docker_container",
            HostModel.localHostId(), InstanceModel.STATUS_RUNNING);
        stoppedInstanceId = instance(PREFIX + "off", "hohenheim:docker_container",
            HostModel.localHostId(), InstanceModel.STATUS_STOPPED);
    }

    @AfterAll
    static void cleanUp() {
        for (Integer id : new Integer[] {incusInstanceId, dockerInstanceId, stoppedInstanceId}) {
            if (id != null) {
                HardDeletes.byId(Models.get(InstanceModel.class), id);
            }
        }
        if (incusHostId != null) {
            Models.get(HostModel.class).delete(incusHostId);
        }
    }

    private static int instance(String name, String kind, Integer serverId, String status) {
        Model instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.HOST_ID, serverId);
        row.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "tag", "latest"));
        row.set(InstanceModel.STATUS, status);
        instances.save(row);
        return row.get(InstanceModel.ID);
    }

    @Test
    void statsTabRendersThePartForAnInstanceOnEveryRuntime() throws Exception {
        // 1. The Incus-hosted instance: the tab renders its three cards; nothing was kept for it, so each graph says so
        //    in words, and the live-only line of before is gone.
        HttpResponse<String> incus = adminGet("/admin/instances/" + incusInstanceId + "/page/stats");
        assertThat(incus.statusCode())
            .as("step 1: the Stats tab of a running Incus-hosted instance renders")
            .isEqualTo(200);
        assertThat(incus.body())
            .as("step 1: the part with its three cards, each graph empty in words")
            .contains("data-hh-app-usage")
            .contains("data-hh-usage-card=\"processor\"").contains("data-hh-usage-card=\"memory\"")
            .contains("data-hh-usage-card=\"network\"")
            .contains("data-hh-usage-empty=\"processor\"").contains("Nothing was kept in this span.")
            .doesNotContain("data-stats-contract").doesNotContain("<pl-sparkline");
        assertThat(incus.body()).as("step 1: an app has no Disks card of the part; its disk card stays")
            .doesNotContain("data-hh-usage-card=\"disks\"");

        // 2. The same page on a Docker-hosted running instance: nothing is per runtime.
        HttpResponse<String> docker = adminGet("/admin/instances/" + dockerInstanceId + "/page/stats");
        assertThat(docker.statusCode())
            .as("step 2: the Docker-hosted instance renders the same part")
            .isEqualTo(200);
        assertThat(docker.body()).contains("data-hh-usage-card=\"processor\"");

        // 3. A stopped instance still shows what was kept of it, and no figure now.
        HttpResponse<String> stopped = adminGet("/admin/instances/" + stoppedInstanceId + "/page/stats");
        assertThat(stopped.statusCode()).isEqualTo(200);
        assertThat(stopped.body())
            .as("step 3: a stopped instance draws its span and says it has no reading now")
            .contains("data-hh-usage-card=\"memory\"").contains("No reading");
    }
}
