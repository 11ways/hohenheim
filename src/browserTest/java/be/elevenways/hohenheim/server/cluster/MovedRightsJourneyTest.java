package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.RecordGrantModel;
import be.elevenways.zenit.auth.server.AuthModels;
import be.elevenways.zenit.auth.server.RecordGrantOrphans;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.peer.HeldRow;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.peer.PeerRecords;
import be.elevenways.zenit.server.peer.PeerWire;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.telling;
import static be.elevenways.hohenheim.server.cluster.ClusterJourneys.toldApp;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a person was given on a thing that moved between servers, while this master does not know yet where it stands.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class MovedRightsJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app().withSetting(HohenheimSettings.Cluster.NAME, "Robbedoes");

    private long generation;

    @AfterEach
    void forgetServers() {
        ClusterJourneys.awaitSyncs();
        for (Row linked : LinkedServers.all()) {
            ClusterRecords.forget(linked.get(LinkedServerModel.ID));
        }
        Models.get(LinkedServerModel.class).find().delete();
    }

    @Test
    void aRightWaitsWhileItIsNotKnownWhereItsThingStands() {
        String kuifje = ClusterJourneys.plant("Kuifje", "https://kuifje.moved.test").toString();
        String merlina = ClusterJourneys.plant("Merlina", "https://merlina.moved.test").toString();
        UUID ann = ApiSupport.user("ann@moved.test", "Ann Moved");

        // 1. Ann holds the console of an app on Kuifje.
        this.tells(kuifje, toldApp("57", "AP7001"));
        RecordGrants.grant(GrantSubjectType.USER, ann, InstanceModel.MODEL_ID, held(kuifje, "57"),
            HohenheimCapabilities.CONSOLE, true);

        // 2. It moved to Merlina, which has not told of it yet: the nightly sweep leaves her right alone, which gives
        //    her nothing on whatever Kuifje names so next.
        this.tells(kuifje);
        MovedGrants.arrived();
        RecordGrantOrphans.purge(AuthModels.datasource());
        assertThat(rightsOf(ann)).as("step 2: THE ASSERTION -- it waits under the app's code")
            .containsExactly(HeldRow.waitingKey("AP7001") + " " + HohenheimCapabilities.CONSOLE);

        // 3. Merlina tells of it, under another key: she holds it there.
        this.tells(merlina, toldApp("8", "AP7001"));
        MovedGrants.arrived();
        assertThat(rightsOf(ann)).as("step 3: it followed the app")
            .containsExactly(held(merlina, "8") + " " + HohenheimCapabilities.CONSOLE);

        // 4. An app of this server leaves before its new server told of it: its trash takes no right with it.
        int own = ApiSupport.instance("moved-own-app");
        String code = RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(own));
        RecordGrants.grant(GrantSubjectType.USER, ann, InstanceModel.MODEL_ID, own, HohenheimCapabilities.POWER, true);
        MovedGrants.leaving(InstanceModel.MODEL_ID, List.of(own));
        // A sync of any server between that and its trash gives nothing back to a record on its way out.
        MovedGrants.arrived();
        Models.get(InstanceModel.class).delete(Models.get(InstanceModel.class).findById(own));
        assertThat(rightsOf(ann)).as("step 4: it waits").contains(HeldRow.waitingKey(code) + " "
            + HohenheimCapabilities.POWER);
        this.tells(kuifje, toldApp("90", code));
        MovedGrants.arrived();
        assertThat(rightsOf(ann)).as("step 4: and is hers on Kuifje").containsExactlyInAnyOrder(held(kuifje, "90")
            + " " + HohenheimCapabilities.POWER, held(merlina, "8") + " " + HohenheimCapabilities.CONSOLE);

        // 5. Merlina's database is put back, and it gave the key to a new app before an administrator goes on with
        //    it: Ann has nothing on that one, and hers again once Merlina has her app back.
        PeerWire putBack = telling(1, toldApp("8", "AP7050"));
        PeerRecords.sync(merlina, putBack);
        PeerRecords.accept(merlina, putBack, difference -> { });
        assertThat(rightsOf(ann)).as("step 5: nothing on the app that has the key now")
            .contains(HeldRow.waitingKey("AP7001") + " " + HohenheimCapabilities.CONSOLE)
            .noneMatch(right -> right.startsWith(held(merlina, "8")));
        this.tells(merlina, toldApp("8", "AP7050"), toldApp("9", "AP7001"));
        MovedGrants.arrived();
        assertThat(rightsOf(ann)).as("step 5: on her own").contains(held(merlina, "9") + " "
            + HohenheimCapabilities.CONSOLE);

        // 6. Merlina deletes it. A week later the right still waits while one server is not in step, whatever it may
        //    have; once every server is and none has the app, it is known to be gone and the right ends.
        this.tells(merlina, toldApp("8", "AP7050"));
        Duration offset = Now.offset();
        try {
            Now.setOffset(offset.plus(MovedGrants.WAITS).plusHours(1));
            inStep(merlina);
            MovedGrants.arrived();
            assertThat(rightsOf(ann)).as("step 6: Kuifje is not in step").hasSize(2);
            inStep(kuifje);
            MovedGrants.arrived();
            assertThat(rightsOf(ann)).as("step 6: what is gone ends, what stands stays").containsExactly(
                held(kuifje, "90") + " " + HohenheimCapabilities.POWER);
        } finally {
            Now.setOffset(offset);
        }
    }

    private static String held(String peer, String key) {
        return HeldRow.of(peer, key).subjectKey();
    }

    /** @return every right given to the person, as "record right" */
    private static List<String> rightsOf(UUID person) {
        return Models.get(RecordGrantModel.class).find().noCache().where(RecordGrantModel.SUBJECT_ID.eq(person)).all()
            .stream().map(grant -> grant.get(RecordGrantModel.RECORD_ID) + " "
                + grant.get(RecordGrantModel.CAPABILITY)).toList();
    }

    private static void inStep(String peer) {
        Models.get(LinkedServerModel.class).find().where(LinkedServerModel.ID.eq(UUID.fromString(peer)))
            .assign(LinkedServerModel.IN_STEP_SINCE, Now.instant()).updateAll();
    }

    /** The server tells of exactly these apps, as its next sync takes them in. */
    private void tells(String peer, SharedRow... apps) {
        PeerRecords.sync(peer, telling(10 + ++this.generation, apps));
    }
}
