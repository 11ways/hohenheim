package be.elevenways.hohenheim.server.proxy.auth;

import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class SiteSignInsTest {
    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @Test
    void pressureCanAdmitAnotherFactButNeverSuppressANewVisitor() throws Exception {
        Duration offset = Now.offset();
        JobRunner requests = JobRunner.create("sign-ins");
        try {
            assertThat(SiteSignIns.firstInWindow("old")).isTrue();
            for (int i = 0; i < 10_000; i++) {
                assertThat(SiteSignIns.firstInWindow("visitor-" + i)).as("1: new visitor").isTrue();
            }
            assertThat(SiteSignIns.firstInWindow("visitor-9999")).as("2: recent repeat").isFalse();
            CountDownLatch start = new CountDownLatch(1);
            List<CompletableFuture<Boolean>> answers = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                answers.add(requests.callAsync(() -> {
                    start.await();
                    return SiteSignIns.firstInWindow("old");
                }));
            }
            start.countDown();
            CompletableFuture.allOf(answers.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);
            assertThat(answers.stream().filter(CompletableFuture::join).count())
                .as("3: one new fact on the evicted visitor's return").isOne();
            Now.setOffset(offset.plusMinutes(14));
            assertThat(SiteSignIns.firstInWindow("old")).isFalse();
            Now.setOffset(offset.plus(SiteSignIns.COALESCE));
            assertThat(SiteSignIns.firstInWindow("old")).as("4: repeats never postpone expiry").isTrue();
        } finally {
            requests.shutdownNow();
            Now.setOffset(offset);
        }
    }
}
