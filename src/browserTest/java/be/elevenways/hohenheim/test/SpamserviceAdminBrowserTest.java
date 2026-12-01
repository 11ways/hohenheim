package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.session.Session;
import be.elevenways.zenit.common.session.SessionToken;
import be.elevenways.zenit.common.flash.FlashLevel;
import be.elevenways.zenit.server.flash.Flash;
import be.elevenways.zenit.test.support.EndpointConduit;
import be.elevenways.zenit.test.support.FlashHandoff;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/** Browser coverage for the spam service's admin pages while none is set, and canonical /admin routes. */
class SpamserviceAdminBrowserTest extends HohenheimTestBase {

    /** With no spam service set, the Abuse protection tab and the reputation page lead to its choice in Settings. */
    @Test
    void noSpamServiceSetAdminJourney() {
        // 1. The tab's address opens Settings, Abuse protection: the one choice of two, nothing chosen.
        navigateToApp("/admin/spamservice");
        waitForHydration();
        assertThat(page.url()).as("step 1: the tab's address leads to the choice").contains("/admin/settings");
        assertThat(page.locator("[data-hh-spam-choice]").count()).as("step 1: the choice is drawn").isEqualTo(1);
        assertThat(page.locator("[data-hh-spam-choice] pl-choice-card").count()).as("step 1: two choices")
            .isEqualTo(2);
        assertThat(page.locator("[data-hh-spam-state]").count()).as("step 1: no state while none is set").isZero();
        assertThat(page.content()).doesNotContain("controller_key");

        // 2. An old link to the reputation page opens the same choice, never a page with nothing to read.
        navigateToApp("/admin/spamservice-reputation");
        waitForHydration();
        assertThat(page.url()).as("step 2: the reputation page's address leads to the choice")
            .contains("/admin/settings");
        assertThat(page.locator("[data-hh-spam-choice]").count()).as("step 2: the choice is drawn").isEqualTo(1);
    }

    /** App-owned Spamservice pages leave flash extraction to the CMS dispatch. */
    @Test
    void appOwnedSpamservicePageRendersThePendingFlash() throws Exception {
        Session session = storedSession();
        // The admin session is shared by the whole JVM, but the base drains its pending flash before each test, so
        // nothing another test left untaken leaks in and the one notice stashed here is all that waits.
        assertThat(FlashHandoff.pending(storedSession()))
            .as("the base drained the shared session before this test").isZero();
        // Stashed the way an untabbed full-page request of this session does, never by writing its layout.
        Flash.stash(EndpointConduit.fullPageRequest().withSession(session),
            HohenheimMicrocopy.SETTINGS.of("saved"), FlashLevel.ERROR);
        Zenit.getSessionStore().save(session);

        // A spam service is set, or the page's address would open Settings instead (board FO138 2a).
        var response = withSpamService(() -> adminGet("/admin/spamservice-reputation"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
            .as("the app-owned page must render the centrally injected flash")
            .contains("data-flash-toast");
        assertThat(FlashHandoff.pending(storedSession())).as("rendering consumed the one-shot flash").isZero();
    }

    /** @return what {@code read} answered while a spam service at an address is set and answers */
    private static <T> T withSpamService(@NonNull Callable<T> read) throws Exception {
        try (FakeSpamservice spam = FakeSpamservice.start(Map.of())) {
            return read.call();
        }
    }

    /** The admin session as the store holds it now, looked up afresh so a render's writes are seen. */
    private static @NonNull Session storedSession() {
        Session session = Zenit.getSessionStore().get(SessionToken.of(sessionToken));
        assertThat(session).as("the session survives the render").isNotNull();
        return session;
    }
}
