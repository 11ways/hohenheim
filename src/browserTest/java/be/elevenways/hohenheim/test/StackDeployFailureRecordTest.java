package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.*;
import be.elevenways.hohenheim.server.stack.StackRuntime;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.KnownValueRedactor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A failed stack deploy ALWAYS leaves a deployment row carrying the reason, and every
 * surface that says "Failed" says why.
 *
 * Pinned defect (QA 2026-08-29, F3): a stack read "Failed" with "No deployments yet" --
 * the row was minted only once the worker reached {@code runDeploy}, so whatever died
 * before that (or the boot sweep after a restart) stamped the status without a record.
 * The failure forced here needs no daemon: a service depending on a service that does
 * not exist is refused while the spec is resolved from the records, which is the
 * earliest point a deploy can fail.
 */
class StackDeployFailureRecordTest extends HohenheimHttpTestBase {

    private static final String STACK_NAME = "hhfail-" + Long.toHexString(System.nanoTime());

    private static Integer stackId;

    @BeforeAll
    static void seed() {
        Model stacks = Models.get(StackModel.class);
        Row stack = stacks.createEmptyRow();
        stack.set(StackModel.NAME, STACK_NAME);
        stack.set(StackModel.ENABLED, true);
        stack.set(StackModel.HOST_ID, HostModel.localHostId());
        stacks.save(stack);
        stackId = stack.get(StackModel.ID);

        Model services = Models.get(StackServiceModel.class);
        Row service = services.createEmptyRow();
        service.set(StackServiceModel.STACK_ID, stackId);
        service.set(StackServiceModel.NAME, "app");
        service.set(StackServiceModel.ENABLED, true);
        service.set(StackServiceModel.IMAGE, "alpine:latest");
        service.set(StackServiceModel.RESTART_POLICY, "no");
        Row depends = new Row();
        depends.set(StackServiceModel.DEPENDS_SERVICE, "ghost");
        depends.set(StackServiceModel.DEPENDS_CONDITION, StackServiceModel.CONDITION_STARTED);
        service.setRecords(StackServiceModel.DEPENDS_ON, List.of(depends));
        services.save(service);
    }

    @AfterAll
    static void cleanUp() {
        if (stackId == null) {
            return;
        }
        Model deployments = Models.get(StackDeploymentModel.class);
        for (Row row : deployments.find().where(StackDeploymentModel.STACK_ID.eq(stackId)).all()) {
            deployments.delete(row.get(StackDeploymentModel.ID));
        }
        Model services = Models.get(StackServiceModel.class);
        for (Row row : services.find().where(StackServiceModel.STACK_ID.eq(stackId)).all()) {
            services.delete(row.get(StackServiceModel.ID));
        }
        Models.get(StackModel.class).delete(stackId);
    }

    @Test
    void aFailedDeployLeavesItsRowAndReasonEverywhereAndARetryAddsAnother() throws Exception {
        // 1. The deploy fails before it touches any daemon, naming the missing dependency.
        assertThatThrownBy(() -> StackRuntime.get().deploy(stackId, "manual"))
            .as("step 1: the deploy refuses by name")
            .isInstanceOf(IOException.class)
            .hasMessageContaining("ghost");

        // 2. STATE: the stack is failed AND a settled deployment row explains it.
        Row stack = Models.get(StackModel.class).findById(stackId);
        assertThat(stack.get(StackModel.STATUS))
            .as("step 2: the stack reads failed").isEqualTo(StackModel.STATUS_FAILED);
        List<Row> rows = deployments();
        assertThat(rows).as("step 2: exactly one deployment row exists").hasSize(1);
        Row first = rows.get(0);
        assertThat(first.get(StackDeploymentModel.STATUS))
            .as("step 2: it settled as failed").isEqualTo(
                StackDeploymentModel.LIFECYCLE.stored(OperationStatus.FAILED));
        Microcopy stored = StoredRefusalWords.read(first.get(StackDeploymentModel.ERROR));
        assertThat(stored).as("step 2: the failure is stored as words, never as English text").isNotNull();
        assertThat(stored.key())
            .as("step 2: THE ASSERTION, its words are DeployFailure's missing dependency")
            .isEqualTo("deploy_failed_dependency_unknown");
        assertThat((String) first.get(StackDeploymentModel.ERROR))
            .as("step 2: naming the missing dependency").contains("ghost");
        assertThat((String) first.get(StackDeploymentModel.LOG))
            .as("step 2: the log carries the failure line").contains("FAILED:");
        assertThat((Object) first.get(StackDeploymentModel.FINISHED_AT))
            .as("step 2: it is finalized, never left running").isNotNull();

        // 3. SURFACES: the services tab (the front door) states the reason and links the
        //    log; the deployments tab lists the failed row with its error; the stacks
        //    list carries the reason under the Failed badge.
        HttpResponse<String> services = adminGet("/admin/stacks/" + stackId + "/page/services");
        assertThat(services.statusCode()).isEqualTo(200);
        assertThat(services.body())
            .as("step 3: the front door names the failure and links the log")
            .contains("data-stack-failure")
            .contains("which the stack does not hold")
            .contains("/admin/stacks/" + stackId + "/page/deployments");

        HttpResponse<String> history = adminGet("/admin/stacks/" + stackId + "/page/deployments");
        assertThat(history.statusCode()).isEqualTo(200);
        assertThat(history.body())
            .as("step 3: the history shows the failed row with its reason")
            .contains("hh-deploy-error")
            .contains("which the stack does not hold")
            .doesNotContain("No deployments yet");

        HttpResponse<String> list = adminGet("/admin/stacks");
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body())
            .as("step 3: the list explains the Failed badge inline")
            .contains("which the stack does not hold");

        // 3b. A Dutch reader reads the same failure in Dutch: the words are said when they are read, in the reader's
        //     language, never in the language the deploy failed in. The front door says only the reason; the
        //     deployments tab says it too, beside the log, which stays the controller's own English lines.
        HttpResponse<String> dutch = sendRequest(requestTo("/admin/stacks/" + stackId + "/page/services").GET()
            .header("Cookie", sessionCookieHeader(sessionToken)).header("Accept-Language", "nl"));
        assertThat(dutch.statusCode()).isEqualTo(200);
        assertThat(dutch.body())
            .as("step 3b: THE ASSERTION, the Dutch reader reads the failure in Dutch")
            .contains("data-stack-failure").contains("hangt af van de service ghost")
            .doesNotContain("which the stack does not hold");
        HttpResponse<String> dutchHistory = sendRequest(requestTo("/admin/stacks/" + stackId + "/page/deployments")
            .GET().header("Cookie", sessionCookieHeader(sessionToken)).header("Accept-Language", "nl"));
        assertThat(dutchHistory.body()).as("step 3b: and its deployments tab in Dutch too")
            .contains("hangt af van de service ghost");

        // 4. RETRY: a second attempt is a second row; the first stays as history.
        assertThatThrownBy(() -> StackRuntime.get().deploy(stackId, "manual"))
            .isInstanceOf(IOException.class);
        List<Row> afterRetry = deployments();
        assertThat(afterRetry).as("step 4: the retry recorded its own row").hasSize(2);
        assertThat(afterRetry.get(1).get(StackDeploymentModel.ID))
            .as("step 4: the first row survived the retry")
            .isEqualTo(first.get(StackDeploymentModel.ID));

        // 5. A deploy the controller died under: the boot sweep settles its running row
        //    with the one reason a restart can give, so the tab never shows a row that
        //    is "running" forever beside a stack that is "failed".
        Model deployments = Models.get(StackDeploymentModel.class);
        Row interrupted = deployments.createEmptyRow();
        interrupted.set(StackDeploymentModel.STACK_ID, stackId);
        interrupted.set(StackDeploymentModel.STATUS, StackDeploymentModel.LIFECYCLE.stored(OperationStatus.RUNNING));
        interrupted.set(StackDeploymentModel.REASON, "manual");
        interrupted.set(StackDeploymentModel.STARTED_AT, Now.instant());
        deployments.save(interrupted);
        Models.get(StackModel.class).find().where(StackModel.ID.eq(stackId))
            .assign(StackModel.STATUS, StackModel.STATUS_DEPLOYING).updateAll();

        StackRuntime.get().resetInterruptedDeploys();

        Row swept = deployments.findById(interrupted.get(StackDeploymentModel.ID));
        assertThat(swept.get(StackDeploymentModel.STATUS))
            .as("step 5: the interrupted row settled as failed")
            .isEqualTo(StackDeploymentModel.LIFECYCLE.stored(OperationStatus.FAILED));
        Microcopy restarted = StoredRefusalWords.read(swept.get(StackDeploymentModel.ERROR));
        assertThat(restarted == null ? null : restarted.key())
            .as("step 5: with the restart named as the reason, in words")
            .isEqualTo("deploy_failed_interrupted");
        assertThat((String) swept.get(StackDeploymentModel.LOG))
            .as("step 5: and its log ends with the restart's line")
            .endsWith("FAILED: " + StackRuntime.INTERRUPTED_BY_RESTART + "\n");
        assertThat(Models.get(StackModel.class).findById(stackId).get(StackModel.STATUS))
            .as("step 5: and the stack no longer claims to be deploying")
            .isNotEqualTo(StackModel.STATUS_DEPLOYING);

        // 6. A stack secret the failure quotes is stored REDACTED: the missing dependency is named by a value the
        //    service's environment declares, so the refusal quotes it; the row's error and log keep the placeholder.
        //    Each row a secret: a plain one, and (W3b review 9) ones holding a quote, a backslash and a control
        //    character, which the stored line escapes, so each argument value is redacted before the line is written.
        Model serviceModel = Models.get(StackServiceModel.class);
        for (String secret : List.of("ghost-hunter2-stack-secret", "ghost-\"hunter2\"-quoted",
                "ghost\\hunter2\\backslashed", "ghost-hunter2\t-tabbed")) {
            Row service = serviceModel.find().where(StackServiceModel.STACK_ID.eq(stackId)).first();
            Row quotingDependency = new Row();
            quotingDependency.set(StackServiceModel.DEPENDS_SERVICE, secret);
            quotingDependency.set(StackServiceModel.DEPENDS_CONDITION, StackServiceModel.CONDITION_STARTED);
            service.setRecords(StackServiceModel.DEPENDS_ON, List.of(quotingDependency));
            service.set(StackServiceModel.ENVIRONMENT, Map.of("API_TOKEN", secret));
            serviceModel.save(service);
            assertThatThrownBy(() -> StackRuntime.get().deploy(stackId, "manual"))
                .isInstanceOf(IOException.class);
            Row quoting = deployments().get(0);
            String error = quoting.get(StackDeploymentModel.ERROR);
            assertThat(error)
                .as("step 6 [%s]: THE ASSERTION, the stored error keeps the placeholder, never the stack's secret in"
                    + " any spelling", secret)
                .contains(KnownValueRedactor.PLACEHOLDER)
                .doesNotContain("hunter2");
            assertThat(StoredRefusalWords.read(error)).as("step 6 [%s]: and it reads back as words", secret)
                .isNotNull();
            assertThat((String) quoting.get(StackDeploymentModel.LOG))
                .as("step 6 [%s]: and so does the stored log", secret).contains("FAILED:").doesNotContain("hunter2");
        }
    }

    private static List<Row> deployments() {
        return Models.get(StackDeploymentModel.class).find()
            .where(StackDeploymentModel.STACK_ID.eq(stackId))
            .orderBy(StackDeploymentModel.ID, SortOrder.DESC)
            .all();
    }
}
