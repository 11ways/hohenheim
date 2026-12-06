package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.protoblast.testsupport.browser.BoundedAssertions;
import be.elevenways.protoblast.common.time.Now;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Server inventory through the zenit-cms resource routes: the seeded local
 * host, SSH-target validation, and the local-host edit/delete guards.
 */
class HostAdminTest extends HohenheimTestBase {

    /**
     * The BOOT-seeded local host renders in the list, the sidebar and its Overview tab --
     * and rendering the list inserts nothing.
     *
     * AIDEV-NOTE: this used to assert that the LIST RENDER is what seeded the host
     * (ServerResource.listRows opened with ensureLocal()), i.e. it pinned a GET performing
     * an INSERT with full write hooks. The row is an installation invariant and is created
     * by LocalHostSeeder at the SEED boot stage; the render must be read-only, which is
     * why the row count is asserted AROUND the navigation and not merely the status.
     */
    @Test
    void hostInventoryRendersTheLocalHost() {
        // 1. The local host exists BEFORE anything rendered it: the seeder made it at boot.
        Row seeded = Models.get(HostModel.class).find()
            .where(HostModel.NAME.eq("local")).first();
        assertThat(seeded)
            .as("step 1: the local host is seeded at boot, not by a page render")
            .isNotNull();
        long serversBefore = Models.get(HostModel.class).find().count();

        // 2. Rendering the list shows it, and writes nothing.
        navigateToApp("/admin/hosts");
        waitForHydration();

        String body = page.locator("body").textContent();
        assertThat(body).as("step 2: the list page renders").contains("Hosts");
        assertThat(body).as("step 2: and shows the seeded implicit host").contains("local");
        assertThat(Models.get(HostModel.class).find().count())
            .as("step 2: a GET of the host list must INSERT nothing")
            .isEqualTo(serversBefore);

        // 3. The shell sidebar carries the Servers group, which holds the linked servers and the hosts as tabs.
        BoundedAssertions.assertThat(
            page.locator("pl-app-sidebar a[href='/admin/" + HohenheimSlugs.Cluster.CLUSTER + "']")).hasCount(1);

        Row local = Models.get(HostModel.class).find()
            .where(HostModel.NAME.eq("local")).first();
        assertThat(local)
            .as("step 3: and the rendered host is still the same seeded row")
            .isNotNull();
        assertThat((Object) local.get(HostModel.ID)).isEqualTo(seeded.get(HostModel.ID));

        // 4. The row-title target is the bespoke Overview page: structured state, no form.
        navigateToApp("/admin/hosts/" + local.get(HostModel.ID) + "/page/overview");
        waitForHydration();

        assertThat(page.locator(".hh-server-overview").count())
            .as("step 4: the overview page renders").isEqualTo(1);
        assertThat(page.locator(".hh-host-state[data-host-state]").count())
            .as("step 4: with the structured state cell in its header").isEqualTo(1);
        assertThat(page.locator("[data-hh-server-usage] [data-hh-usage-card]").count())
            .as("step 4: and the part saying its processor, memory, network and disks").isEqualTo(4);

        // 5. On a phone the span and its Previous and Next hold one row, the span's words wrapping beside the buttons
        //    (board FO158 screen 4), never the buttons dropping under it.
        page.setViewportSize(390, 844);
        @SuppressWarnings("unchecked")
        Map<String, Object> row = (Map<String, Object>) page.evaluate("() => {"
            + " const usage = document.querySelector('[data-hh-server-usage]');"
            + " const span = usage.querySelector('[data-hh-traffic-span]').getBoundingClientRect();"
            + " const previous = usage.querySelector('[data-hh-traffic-previous]').getBoundingClientRect();"
            + " return {overlap: previous.top < span.bottom && previous.bottom > span.top,"
            + "   beside: previous.left >= span.right}; }");
        assertThat(row).as("step 5: Previous shares the span's row, to its right")
            .containsEntry("overlap", true).containsEntry("beside", true);
        page.setViewportSize(1280, 900);
    }

    /**
     * The Hosts list's status line under a host's name reads as one run: "seen 2 hours ago" stays text in its cell, the
     * time following the words, never standing as a column of its own beside them; it names no runtime (board FO158
     * screen 5), the daemon and its version being the server page's facts.
     */
    @Test
    void theHostStatusLineIsOneRunOfWordsAndTime() {
        // 1. A host whose daemon answered two hours ago, at the width where the name column wraps its status line.
        Row host = Models.get(HostModel.class).createEmptyRow();
        host.set(HostModel.NAME, "status-line-host");
        host.set(HostModel.RUNTIME, HostModel.RUNTIME_DOCKER);
        host.set(HostModel.MODE, HostModel.MODE_LOCAL);
        host.set(HostModel.CAPABILITIES, new LinkedHashMap<>(Map.of("docker_version", "29.7.1")));
        host.set(HostModel.LAST_SEEN_AT, Now.instant().minus(Duration.ofHours(2)));
        Models.get(HostModel.class).save(host);
        try {
            page.setViewportSize(1280, 900);
            navigateToApp("/admin/hosts");
            waitForHydration();

            // 2. The time follows the words in the same run: it starts on or below the words' last line.
            @SuppressWarnings("unchecked")
            Map<String, Object> line = (Map<String, Object>) page.evaluate("() => {"
                + " const cell = [...document.querySelectorAll('pl-table-row')]"
                + "   .find(r => r.textContent.includes('status-line-host')).querySelector('.hh-host-state');"
                + " const time = cell.querySelector('pl-relative-time');"
                + " const words = document.createRange();"
                + " words.setStart(cell, 0); words.setEndBefore(time);"
                + " const rects = [...words.getClientRects()].filter(r => r.width > 0);"
                + " const last = rects[rects.length - 1];"
                + " return {text: cell.textContent.replace(/\\s+/g, ' ').trim(),"
                + "   lastWordsTop: last.top, timeTop: time.getClientRects()[0].top}; }");
            assertThat((String) line.get("text")).as("step 2: the line says when it was seen, no runtime")
                .contains("seen").contains("ago").doesNotContain("Docker").doesNotContain("29.7.1");
            assertThat(((Number) line.get("timeTop")).doubleValue())
                .as("step 2: the time follows the words' last line, not a column beside them")
                .isGreaterThanOrEqualTo(((Number) line.get("lastWordsTop")).doubleValue() - 1);
        } finally {
            HardDeletes.row(Models.get(HostModel.class), Models.get(HostModel.class).findById(
                host.get(HostModel.ID)));
        }
    }

    /** SSH-target round trip, argument-injection refusal and the implicit local host's guards. */
    @Test
    void hostWritesRoundTripAndGuardTheLocalHost() throws Exception {
        var create = adminPostForm("/admin/hosts/new", "name=edge-9&ssh_target=deploy%40edge9.example");
        assertThat(create.statusCode()).isIn(200, 302, 303);

        Row row = Models.get(HostModel.class).find()
            .where(HostModel.NAME.eq("edge-9")).first();
        assertThat(row).isNotNull();
        assertThat((String) row.get(HostModel.SSH_TARGET)).isEqualTo("deploy@edge9.example");
        assertThat((String) row.get(HostModel.MODE)).isEqualTo("ssh");
        Integer id = row.get(HostModel.ID);

        var update = adminPostEdit("/admin/hosts/" + id, "name=edge-9&ssh_target=ops%40edge9.example");
        assertThat(update.statusCode()).isIn(200, 302, 303);

        Row updated = Models.get(HostModel.class).findById(id);
        assertThat((String) updated.get(HostModel.SSH_TARGET)).isEqualTo("ops@edge9.example");

        // An argument-injecting SSH target is refused outright.
        adminPostForm("/admin/hosts/new", "name=evil&ssh_target=-oProxyCommand%3Dcalc");
        Row evil = Models.get(HostModel.class).find()
            .where(HostModel.NAME.eq("evil")).first();
        assertThat(evil).isNull();

        Row local = Models.get(HostModel.class).find()
            .where(HostModel.NAME.eq("local")).first();
        assertThat(local).isNotNull();
        Integer localId = local.get(HostModel.ID);

        var smuggled = assertNotStale(adminPostEdit("/admin/hosts/" + localId,
            "name=local&ssh_target=evil%40host"));
        assertThat(smuggled.statusCode())
            .as("the local host's save lands with its read-only ssh_target withheld, not refused as stale")
            .isIn(302, 303);
        Row after = Models.get(HostModel.class).findById(localId);
        assertThat((Object) after.get(HostModel.SSH_TARGET))
            .as("the implicit local host must not accept an SSH target")
            .isNull();

        adminPostForm("/admin/hosts/" + localId + "/delete", confirmed(""));
        assertThat(Models.get(HostModel.class).findById(localId))
            .as("the implicit local host must not be deletable")
            .isNotNull();
    }

    /**
     * A posture submitted through the resource form must LAND, on the implicit LOCAL
     * host especially: on a single-machine install the local row IS the compute host,
     * placement refuses trusted_only, and the local-row identity guard used to swallow
     * the posture silently while the form reported success. Identity stays immutable.
     */
    @Test
    void postureEditThroughTheFormLandsOnTheLocalHost() throws Exception {
        // 1. Remote hosts: posture rides the ordinary update path. The host is this test's
        //    own, so the journey never depends on another test having run first.
        var edgeCreate = adminPostForm("/admin/hosts/new",
            "name=edge-posture&ssh_target=deploy%40edge-posture.example");
        assertThat(edgeCreate.statusCode()).as("step 1: the remote host is created")
            .isIn(200, 302, 303);
        Row edge = Models.get(HostModel.class).find()
            .where(HostModel.NAME.eq("edge-posture")).first();
        assertThat(edge).as("step 1: the created remote host exists").isNotNull();
        var edgeUpdate = adminPostEdit("/admin/hosts/" + edge.get(HostModel.ID),
            "name=edge-posture&ssh_target=ops%40edge-posture.example&posture=dedicated");
        assertThat(edgeUpdate.statusCode()).isIn(200, 302, 303);
        assertThat((String) Models.get(HostModel.class)
            .findById(edge.get(HostModel.ID)).get(HostModel.POSTURE))
            .as("step 1: a remote host's submitted posture is stored")
            .isEqualTo(HostModel.POSTURE_DEDICATED);

        // 2. The LOCAL host: the identity guard must not swallow the posture. The local row
        //    is shared by every class in this JVM, so it is handed back unchanged below.
        HostFixtures.LocalHostState localBefore = HostFixtures.captureLocal();
        try {
            localPostureLands();
        } finally {
            localBefore.restore();
        }
    }

    /** Steps 2 and 3 of {@link #postureEditThroughTheFormLandsOnTheLocalHost}, on the shared local row. */
    private void localPostureLands() throws Exception {
        Row local = Models.get(HostModel.class).find()
            .where(HostModel.NAME.eq("local")).first();
        assertThat(local).isNotNull();
        Integer localId = local.get(HostModel.ID);
        // A class earlier in this JVM may have admitted the shared local row (HostFixtures.admitLocal leaves it
        // shared_container); start from the default posture, which the caller's restore hands back afterwards.
        local.set(HostModel.POSTURE, HostModel.POSTURE_TRUSTED_ONLY);
        Models.get(HostModel.class).save(local);

        var update = adminPostEdit("/admin/hosts/" + localId,
            "name=local&ssh_target=evil%40intruder.example&posture=shared_container");
        assertThat(update.statusCode()).isIn(200, 302, 303);

        Row updated = Models.get(HostModel.class).findById(localId);
        assertThat((String) updated.get(HostModel.POSTURE))
            .as("step 2: the local host's submitted posture is STORED, not silently"
                + " dropped (the placement gate reads this column)")
            .isEqualTo(HostModel.POSTURE_SHARED_CONTAINER);
        // 2b. And storing it GRANTS nothing. This bare form post is exactly the "boolean
        //     hidden in settings" shape the posture rule refuses to accept as a risk
        //     acknowledgement: it declares the intent and nothing else, so the host is
        //     unacknowledged and takes no tenant container until an operator says so by
        //     name. See HostPostureAcknowledgementTest for the whole journey.
        assertThat(HostModel.postureAcknowledged(updated))
            .as("step 2b: a bare form post is a DECLARATION, never an acknowledgement --"
                + " no actor, no timestamp, no warning version was recorded by it")
            .isFalse();

        // 3. The identity guard itself still holds: the smuggled ssh_target is ignored.
        assertThat((String) updated.get(HostModel.SSH_TARGET))
            .as("step 3: the local host's identity (ssh_target) stays immutable")
            .isNull();
        assertThat((String) updated.get(HostModel.MODE))
            .as("step 3: the local host's mode stays local")
            .isEqualTo("local");
    }
}
