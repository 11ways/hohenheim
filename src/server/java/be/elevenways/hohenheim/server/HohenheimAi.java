package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.cms.HohenheimPanel;
import be.elevenways.hohenheim.server.security.SshChecks;
import be.elevenways.zenit.ai.common.model.DataPolicy;
import be.elevenways.zenit.ai.common.model.ModelKind;
import be.elevenways.zenit.ai.common.model.RoutableTask;
import be.elevenways.zenit.ai.common.model.TaskType;
import be.elevenways.zenit.ai.server.cms.AiCatalogPanel;
import be.elevenways.zenit.ai.server.decision.DecisionLane;
import be.elevenways.zenit.ai.server.decision.DecisionService;
import be.elevenways.zenit.ai.server.storage.ZenitModelConfigStore;
import be.elevenways.zenit.ai.server.storage.ZenitModelProviderLinkStore;
import be.elevenways.zenit.ai.server.storage.ZenitModelRoutingStore;
import be.elevenways.zenit.ai.server.storage.ZenitProviderConfigStore;
import be.elevenways.zenit.ai.server.usage.SpendCeilings;

import java.time.Duration;
import java.util.List;

/**
 * Hohenheim's one use of a model, the look at what was started over SSH ({@link SshChecks}): zenit-ai's catalog-backed
 * decision lane, the day's cap over what it spends, and the catalog's own panel at {@code /ai}, where an administrator
 * adds a provider with its key and a model of the kind Decision, and routes the task to it. Until then nothing is asked.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class HohenheimAi {

    /** The AI catalog panel's address. */
    public static final String SLUG = "ai";

    /** What was started on a server tells of the people who work on it, so its provider keeps and learns nothing of it. */
    static final RoutableTask SSH_CHECK = RoutableTask.of(new TaskType("ssh_check"),
        HohenheimMicrocopy.SSH_SIGN_IN.of("check_task"), ModelKind.DECISION).requiring(DataPolicy.ZERO_RETENTION);

    /** Nobody waits for an answer; one that takes longer is asked again later. */
    private static final Duration WITHIN = Duration.ofSeconds(30);

    private HohenheimAi() {
    }

    /** Mounts the catalog's panel and wires the lane, a test's own lane kept. */
    static void install() {
        if (SshChecks.LANE.installedNow() == null) {
            SshChecks.LANE.install(DecisionLane.of("SSH sign-ins", new DecisionService(new ZenitModelRoutingStore(),
                new ZenitModelConfigStore(), new ZenitModelProviderLinkStore(), new ZenitProviderConfigStore(), SSH_CHECK),
                () -> WITHIN));
        }
        SpendCeilings.SEAM.install(SshChecks.INSTANCE);
        AiCatalogPanel.install(HohenheimIds.id("ai"), SLUG, HohenheimMicrocopy.ADMIN.of("ai_title"), HohenheimPanel.ACCESS,
            List.of(SSH_CHECK));
    }
}
