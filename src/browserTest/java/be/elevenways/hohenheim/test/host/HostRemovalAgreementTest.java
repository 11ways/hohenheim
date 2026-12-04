package be.elevenways.hohenheim.test.host;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.server.cms.HostParts;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimCounts;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.ports.PortLedger;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.testsupport.thread.Racers;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The admin resource's dead delete and the removal refusal agree about what holds a host,
 * and the implicit local host row is created exactly once however many first calls race.
 */
class HostRemovalAgreementTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();
    }

    /**
     * A shared database engine and a port claim used to be counted by the removal refusal
     * but not by the resource's delete availability, so the button looked alive and the
     * delete then refused.
     */
    @Test
    void theDeleteButtonIsDeadExactlyWhenTheRemovalRefuses() {
        Db.run(datasource, () -> {
            AccessContext operator = TenantConduits.operator();
            Row host = Models.get(HostModel.class).createEmptyRow();
            host.set(HostModel.NAME, "agree-host");
            Models.get(HostModel.class).save(host);
            int hostId = host.get(HostModel.ID);

            // 1. POSITIVE ANCHOR: an unreferenced host is offered alive.
            assertThat(deleteReason(host, operator))
                .as("step 1: an empty host's delete is available").isNull();

            // 2. A shared database engine on the host: dead, WITH the engine counted, and the
            //    funnel refuses the very same host.
            Row engine = Models.get(DatabaseEngineModel.class).createEmptyRow();
            engine.set(DatabaseEngineModel.NAME, "agree-engine");
            engine.set(DatabaseEngineModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
            engine.set(DatabaseEngineModel.IMAGE, "postgres:16");
            engine.set(DatabaseEngineModel.HOST_ID, hostId);
            engine.set(DatabaseEngineModel.ROOT_USER, "root");
            engine.set(DatabaseEngineModel.ROOT_PASSWORD, "agree-root-pw");
            engine.set(DatabaseEngineModel.STATUS, DatabaseModel.STATUS_ACTIVE);
            Models.get(DatabaseEngineModel.class).save(engine);
            Microcopy byEngine = deleteReason(host, operator);
            assertThat(byEngine).as("step 2: a host carrying a shared engine is not deletable")
                .isNotNull();
            assertThat(byEngine.key()).as("step 2: with the in-use reason").isEqualTo("delete_in_use");
            assertThat(byEngine.args().get("engines")).as("step 2: naming the engine, as a counted phrase")
                .isEqualTo(HohenheimCounts.of("engines", 1L));
            assertThat(byEngine.args().get("workloads"))
                .as("step 2: and counting it in the total").isEqualTo(1L);
            assertThat(violationKeyOf(catchThrowable(() ->
                    Models.get(HostModel.class).delete((Object) hostId))))
                .as("step 2: the removal refuses the same host").isEqualTo("server_in_use");
            Models.get(DatabaseEngineModel.class).delete(engine.get(DatabaseEngineModel.ID));

            // 3. A port claim on the host: the same agreement.
            PortLedger.claim(hostId, "", 47811, "tcp", null, null, "agreement probe");
            Microcopy byPort = deleteReason(host, operator);
            assertThat(byPort).as("step 3: a host holding a port claim is not deletable").isNotNull();
            assertThat(byPort.args().get("ports")).as("step 3: naming the claim, as a counted phrase")
                .isEqualTo(HohenheimCounts.of("port_claims", 1L));
            assertThat(violationKeyOf(catchThrowable(() ->
                    Models.get(HostModel.class).delete((Object) hostId))))
                .as("step 3: and the removal refuses it too").isEqualTo("server_in_use");

            // 4. Released, the trash still keeps an app and a database there: dead in words naming both, which their
            //    Delete for good frees, and the removal refuses the same host in those words.
            PortLedger.releaseKey(PortLedger.claimKeyOf(hostId, "", 47811, "tcp"));
            Row app = Models.get(InstanceModel.class).createEmptyRow();
            app.set(InstanceModel.NAME, "agree-kept-app");
            app.set(InstanceModel.KIND, "hohenheim:docker_container");
            app.set(InstanceModel.SETTINGS, Map.of("image", "alpine", "command", "sleep 60"));
            app.set(InstanceModel.HOST_ID, hostId);
            Models.get(InstanceModel.class).save(app);
            InstanceModel.SOFT_DELETE.trash(app);
            Row database = Models.get(DatabaseModel.class).createEmptyRow();
            database.set(DatabaseModel.NAME, "agree-kept-db");
            database.set(DatabaseModel.ENGINE, DatabaseModel.ENGINE_POSTGRES);
            database.set(DatabaseModel.PLACEMENT, DatabaseModel.PLACEMENT_DEDICATED);
            database.set(DatabaseModel.DB_NAME, "agreekept");
            database.set(DatabaseModel.DB_USER, "agreekept");
            database.set(DatabaseModel.DB_PASSWORD, "agree-kept-pw");
            database.set(DatabaseModel.HOST_ID, hostId);
            database.set(DatabaseModel.STATUS, DatabaseModel.STATUS_ACTIVE);
            Models.get(DatabaseModel.class).save(database);
            DatabaseModel.SOFT_DELETE.trash(database);
            Microcopy byTrash = deleteReason(host, operator);
            assertThat(byTrash).as("step 4: a host the trash keeps things on is not deletable").isNotNull();
            assertThat(byTrash.key()).as("step 4: in the trash's words").isEqualTo("delete_keeps_trash");
            assertThat(byTrash.args().get("kept")).as("step 4: naming what is kept there")
                .isEqualTo("agree-kept-app, agree-kept-db");
            assertThat(violationKeyOf(catchThrowable(() ->
                    Models.get(HostModel.class).delete((Object) hostId))))
                .as("step 4: and the removal refuses it in those words").isEqualTo("server_keeps_trash");

            // 5. Deleted for good, the host is offered alive again and really goes.
            HardDeletes.byId(Models.get(InstanceModel.class), app.get(InstanceModel.ID));
            DatabaseModel.SOFT_DELETE.forceDeleteWhere(Models.get(DatabaseModel.class),
                DatabaseModel.ID.eq((Integer) database.get(DatabaseModel.ID)));
            assertThat(deleteReason(host, operator))
                .as("step 5: with nothing left the delete is available again").isNull();
            Models.get(HostModel.class).delete((Object) hostId);
            assertThat(Models.get(HostModel.class).findById(hostId))
                .as("step 5: and the removal the button promised goes through").isNull();
        });
    }

    private static Microcopy deleteReason(Row row, AccessContext access) {
        OperationPipeline.Offer offer = OperationPipeline.offer(HostParts.DELETE, access, row);
        if (offer instanceof OperationPipeline.Offer.Unavailable unavailable) return unavailable.reason();
        assertThat(offer).as("an available delete is admitted, not silently hidden")
            .isInstanceOf(OperationPipeline.Offer.Available.class);
        return null;
    }

    /** Racing first calls used to insert the local host twice; the loser hit the unique name. */
    @Test
    void concurrentFirstCallsCreateTheLocalHostOnce() throws Exception {
        // 1. Start from a store with NO local host row (the boot seed may have planted one).
        Db.run(datasource, () -> Models.get(HostModel.class).find()
            .where(HostModel.NAME.eq(HostModel.LOCAL_HOST_NAME)).delete());
        assertThat(Db.supply(datasource, () ->
                Models.get(HostModel.class).findByName(HostModel.LOCAL_HOST_NAME)))
            .as("step 1: the local host row is gone").isNull();

        // 2. Eight first calls behind one barrier.
        Set<Integer> ids = new HashSet<>(Racers.race("eight first calls for the local host",
            Duration.ofSeconds(30), 8, slot -> Db.supply(datasource, HostModel::localHostId)).values());

        // 3. Every caller got the same row, and exactly one exists.
        assertThat(ids).as("step 3: every racing caller resolved the same id").hasSize(1);
        assertThat(Db.supply(datasource, () -> Models.get(HostModel.class).find()
                .where(HostModel.NAME.eq(HostModel.LOCAL_HOST_NAME)).count()))
            .as("step 3: and exactly one local host row was written").isEqualTo(1L);
    }

    private static String violationKeyOf(Throwable thrown) {
        assertThat(thrown).as("the delete was refused with Violations").isInstanceOf(Violations.class);
        return ((Violations) thrown).all().get(0).message().key();
    }
}
