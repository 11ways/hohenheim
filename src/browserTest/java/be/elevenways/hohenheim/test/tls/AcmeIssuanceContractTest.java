package be.elevenways.hohenheim.test.tls;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.tls.AcmeService;
import be.elevenways.hohenheim.server.tls.CertificateAuthority;
import be.elevenways.hohenheim.server.tls.CertificateStore;
import be.elevenways.hohenheim.server.tls.DnsTxtPublishers;
import be.elevenways.hohenheim.server.tls.DnsTxtRecord;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.server.orm.migration.MigrationRunner;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ACME certificate acquisition, hermetically: hohenheim's own acme4j client registers an
 * account, orders, answers an HTTP-01 and a wildcard DNS-01 challenge, signs a real CSR and
 * stores a real certificate -- against {@link FakeAcmeServer}, an RFC 8555 CA in this JVM.
 * Nothing here reaches Let's Encrypt; the test points {@code ssl.acme_directory_url} at
 * loopback, which is the setting this work added because the directory used to be hardcoded.
 *
 * WHAT THIS CANNOT PROVE, so nothing reads it as total coverage:
 *
 * that a REAL CA accepts our requests. A fake directory cannot discover that Let's
 * Encrypt tightened a validation, changed a rate limit, or requires a field we omit;
 * only a staging order against the real service can, and that is deliberately not a
 * test.
 *
 * that the CA can REACH us. The HTTP-01 validator calls the challenge responder
 * in-process, so DNS resolution, port 80 reachability and the proxy's
 * {@code .well-known} route are not exercised here.
 *
 * that a DNS-01 value is really queryable on the internet: the publisher is faked, so
 * the authoritative-DNS serving path and propagation are the DNS tier's own tests.
 *
 * certificate TRUST. The chain is signed by a throwaway CA nothing trusts; what is
 * proven is that the product stores, parses and dates a real X.509 chain.
 */
class AcmeIssuanceContractTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static SqlDatasource datasource;
    private static FakeAcmeServer ca;
    private static AcmeService acme;
    private static RecordingTxtPublisher publisher;
    /** A publisher whose records an order waits the propagation window out for. */
    private static RecordingTxtPublisher propagating;
    private static String savedDirectory;
    private static Integer savedPropagation;

    @BeforeAll
    static void setUp() throws Exception {
        datasource = APP.database();

        ca = new FakeAcmeServer();
        savedDirectory = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Ssl.ACME_DIRECTORY_URL);
        savedPropagation = Zenit.SETTINGS_VALUES.getValue(
            HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL,
            ca.directoryUrl());
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS, 0);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.LETSENCRYPT_EMAIL,
            "acme-test@example.com");

        acme = new AcmeService(new CertificateStore());
        publisher = new RecordingTxtPublisher("recording_txt");
        DnsTxtPublishers.INSTANCE.register(publisher);
        propagating = new RecordingTxtPublisher("recording_txt_propagating", false);
        DnsTxtPublishers.INSTANCE.register(propagating);
    }

    @AfterAll
    static void tearDown() {
        if (ca != null) {
            ca.close();
            ca = null;
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL,
            savedDirectory);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS,
            savedPropagation);
    }

    @Test
    void authorizationAndOrderPollsHonourRetryAfter() {
        Db.run(datasource, () -> {
            int siteId = site("acme-poll-floor");
            domain(siteId, "poll-floor.test");
            ca.validateHttpWith((token, identifier) -> acme.getChallengeResponse(token, identifier) != null);
            List<Duration> waits = new ArrayList<>();
            acme.setPollPauseForTesting(waits::add);
            ca.deferPolls("90");
            try {
                AcmeService.RequestOutcome ordered = acme.requestCertificate(List.of("poll-floor.test"),
                        "ACME poll floor", null, CertificateAuthority.Requester.SYSTEM);
                assertThat(ordered.issued()).as("step 1: Retry-After does not turn a pending poll into a failed order")
                        .isTrue();
                assertThat(waits).as("step 2: authorization and order both respect the CA pacing").hasSize(2);
                for (Duration wait : waits) {
                    // The exact floor is pinned by thePollBudgetDecidesEveryWait; acme4j stamps the CA's instant
                    // on its own clock, so here only the floor winning over the cadence is observable.
                    assertThat(wait).as("step 2: the CA wait floors the three-second cadence")
                            .isGreaterThan(Duration.ofSeconds(3));
                }
                // 3. The DNS authorization path obeys the same CA pacing, without changing propagation policy.
                domain(siteId, "*.poll-dns.test");
                ca.validateDnsWith((token, identifier) ->
                        publisher.valueOf("_acme-challenge." + identifier + ".") != null);
                waits.clear();
                ca.deferPolls("90");
                AcmeService.RequestOutcome dns = acme.requestCertificate(List.of("*.poll-dns.test"),
                        "ACME DNS poll floor", null, CertificateModel.CHALLENGE_DNS, publisher.id(),
                        CertificateAuthority.Requester.SYSTEM);
                assertThat(dns.issued()).as("step 3: pending DNS polling still issues the certificate").isTrue();
                assertThat(waits).as("step 3: DNS authorization and order both pace their polls").hasSize(2);
                for (Duration wait : waits) {
                    assertThat(wait).as("step 3: DNS poll uses the CA floor").isGreaterThan(Duration.ofSeconds(3));
                }
            } finally {
                acme.setPollPauseForTesting(Pace.Pause.REAL);
                ca.deferPolls(null);
            }
        });
    }

    /** Every poll wait is the cadence floored by the CA; only the CA's longer waits spend the attempt's budget. */
    @Test
    void thePollBudgetDecidesEveryWait() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        AcmeService.PollBudget polls = new AcmeService.PollBudget();

        // 1. No CA instant, one already past or one inside the cadence polls at the three-second cadence, however
        //    often: cadence polling never spends the budget.
        for (int poll = 0; poll < 1_000; poll++) {
            assertThat(polls.next(now, null)).as("step 1: the cadence").isEqualTo(Duration.ofSeconds(3));
        }
        assertThat(polls.next(now, now.minusSeconds(10)))
                .as("step 1: a past CA instant never shortens the cadence").isEqualTo(Duration.ofSeconds(3));
        assertThat(polls.next(now, now.plusSeconds(2)))
                .as("step 1: a CA instant inside the cadence keeps it").isEqualTo(Duration.ofSeconds(3));

        // 2. A CA instant past the cadence floors the wait exactly and is charged: 90 of the 300 seconds.
        assertThat(polls.next(now, now.plusSeconds(90))).as("step 2: ninety seconds, exactly")
                .isEqualTo(Duration.ofSeconds(90));

        // 3. A CA wait past what is left ends the attempt, a year away or just one second past the 210 left.
        assertThatThrownBy(() -> polls.next(now, now.plus(Duration.ofDays(365))))
                .as("step 3: a year-long CA wait ends the attempt").isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("polling budget");
        assertThatThrownBy(() -> polls.next(now, now.plusSeconds(211)))
                .as("step 3: just past what is left ends it too").isInstanceOf(IllegalStateException.class);

        // 4. With 2 s left, a poll without a named wait still polls at the cadence; only a CA wait longer than the
        //    cadence can be refused.
        assertThat(polls.next(now, now.plusSeconds(208))).as("step 4: spends all but two seconds")
                .isEqualTo(Duration.ofSeconds(208));
        assertThat(polls.next(now, null)).as("step 4: no named wait with 2 s left still polls")
                .isEqualTo(Duration.ofSeconds(3));
        assertThat(polls.next(now, now.plusSeconds(2))).as("step 4: a named wait inside the cadence still polls")
                .isEqualTo(Duration.ofSeconds(3));
        assertThatThrownBy(() -> polls.next(now, now.plusSeconds(4)))
                .as("step 4: a CA wait past the cadence and the 2 s left ends the attempt")
                .isInstanceOf(IllegalStateException.class);
    }

    /**
     * A multi-hostname HTTP-01 order whose CA validates each name slowly, naming no wait, polls far past the budget
     * at the cadence and issues: the budget bounds only the waits a CA names.
     */
    @Test
    void aSlowMultiHostnameHttpOrderPollsAtTheCadencePastTheBudget() {
        Db.run(datasource, () -> {
            int siteId = site("acme-slow-http");
            List<String> hostnames = List.of("slow-a.test", "slow-b.test", "slow-c.test");
            for (String hostname : hostnames) {
                domain(siteId, hostname);
            }
            ca.validateHttpWith((token, identifier) -> acme.getChallengeResponse(token, identifier) != null);
            List<Duration> waits = new ArrayList<>();
            Duration offset = Now.offset();
            // Each recorded wait moves the clock, so the order runs through the time a real CA would take.
            acme.setPollPauseForTesting(wait -> {
                waits.add(wait);
                Now.setOffset(Now.offset().plus(wait));
            });
            ca.validateSlowly(35);
            try {
                // 1. Three names, each answered pending for 35 cadence polls: 315 s, past the 5-minute budget.
                AcmeService.RequestOutcome ordered = acme.requestCertificate(hostnames, "ACME slow HTTP",
                        null, CertificateAuthority.Requester.SYSTEM);
                assertThat(ordered.issued()).as("step 1: slow validation still issues the certificate").isTrue();
                assertThat(waits).as("step 1: every authorization poll waited the cadence").hasSize(105)
                        .allMatch(Duration.ofSeconds(3)::equals);
                assertThat(waits.stream().reduce(Duration.ZERO, Duration::plus))
                        .as("step 1: the order outlasted the budget").isGreaterThan(Duration.ofMinutes(5));

                // 2. The stored certificate is active.
                Row row = latestCertificateNamed("ACME slow HTTP");
                assertThat((String) row.get(CertificateModel.STATUS)).as("step 2: an active certificate")
                        .isEqualTo(CertificateModel.STATUS_ACTIVE);
            } finally {
                acme.setPollPauseForTesting(Pace.Pause.REAL);
                ca.validateSlowly(0);
                Now.setOffset(offset);
            }
        });
    }

    /**
     * A CA that asks for more than the order attempt's polling budget ends the attempt at once: nothing sleeps
     * through the flight, and the renewal retry owns the next attempt.
     */
    @Test
    void aCaWaitPastThePollBudgetEndsTheAttempt() {
        Db.run(datasource, () -> {
            int siteId = site("acme-poll-budget");
            domain(siteId, "poll-budget.test");
            ca.validateHttpWith((token, identifier) -> acme.getChallengeResponse(token, identifier) != null);
            List<Duration> waits = new ArrayList<>();
            acme.setPollPauseForTesting(waits::add);
            ca.deferPolls("3600");
            try {
                // 1. The order attempt fails instead of sleeping an hour.
                AcmeService.RequestOutcome ordered = acme.requestCertificate(List.of("poll-budget.test"),
                        "ACME poll budget", null, CertificateAuthority.Requester.SYSTEM);
                assertThat(ordered.issued()).as("step 1: the attempt ends").isFalse();
                assertThat(waits).as("step 1: no poll wait was taken at all").isEmpty();

                // 2. The row records why and hands the next attempt to the renewal retry.
                Row row = latestCertificateNamed("ACME poll budget");
                assertThat((String) row.get(CertificateModel.STATUS)).as("step 2: an error, not pending")
                        .isEqualTo(CertificateModel.STATUS_ERROR);
                assertThat((String) row.get(CertificateModel.RENEWAL_ERROR)).as("step 2: the reason names the budget")
                        .contains("polling budget");
                assertThat((Integer) row.get(CertificateModel.ERROR_COUNT)).as("step 2: one failure counted")
                        .isEqualTo(1);
                assertThat((Instant) row.get(CertificateModel.NEXT_ATTEMPT_AT)).as("step 2: the retry is scheduled")
                        .isNotNull();
            } finally {
                acme.setPollPauseForTesting(Pace.Pause.REAL);
                ca.deferPolls(null);
            }
        });
    }

    /**
     * The whole HTTP-01 acquisition: account, order, challenge answered by the product's own
     * responder, CSR, chain, stored row -- and the account key reused rather than re-minted.
     */
    @Test
    void anHttpOrderIssuesARealCertificateAndStoresIt() {
        Db.run(datasource, () -> {
            int siteId = site("acme-http");
            domain(siteId, "acme.test");

            // The CA validates by asking the PRODUCT: the responder must answer the token
            // for the ordered hostname and must REFUSE the same token for a hostname it was
            // never offered -- the gate that stops one order's token authorizing any host.
            List<String> answered = new ArrayList<>();
            List<String> refused = new ArrayList<>();
            ca.validateHttpWith((token, identifier) -> {
                String response = acme.getChallengeResponse(token, identifier);
                if (response != null && response.startsWith(token + ".")) {
                    answered.add(identifier);
                }
                if (acme.getChallengeResponse(token, "somewhere-else.test") == null) {
                    refused.add(identifier);
                }
                return response != null && response.startsWith(token + ".");
            });

            // 1. The order succeeds and yields a stored certificate row.
            AcmeService.RequestOutcome ordered = acme.requestCertificate(List.of("acme.test"),
                "ACME http order", null, CertificateAuthority.Requester.SYSTEM);
            assertThat(ordered.issued()).as("step 1: the order produced a certificate row")
                .isTrue();
            int certId = ordered.certificateId();

            // 2. THE PRODUCT'S OWN RESPONDER answered the challenge, and refused the token
            //    for an unordered hostname while doing it.
            assertThat(answered)
                .as("step 2: hohenheim's challenge responder answered for the ordered name")
                .containsExactly("acme.test");
            assertThat(refused)
                .as("step 2: and refused the SAME token for a hostname it never offered")
                .containsExactly("acme.test");

            // 3. STATE: a real X.509 chain, dated, keyed and active on the row.
            Row stored = Models.get(CertificateModel.class).findById(certId);
            assertThat((String) stored.get(CertificateModel.STATUS))
                .as("step 3: the certificate is active")
                .isEqualTo(CertificateModel.STATUS_ACTIVE);
            String pem = stored.get(CertificateModel.CERTIFICATE_PEM);
            assertThat(pem).as("step 3: a certificate chain was stored").isNotNull();
            X509Certificate leaf = leafOf(pem);
            assertThat(subjectAltNames(leaf))
                .as("step 3: whose SANs are exactly the ordered names")
                .containsExactly("acme.test");
            assertThat((String) stored.get(CertificateModel.PRIVATE_KEY_PEM))
                .as("step 3: with the key the CSR was signed by")
                .contains("PRIVATE KEY");
            assertThat((Instant) stored.get(CertificateModel.EXPIRES_ON))
                .as("step 3: and the expiry read off the CERTIFICATE, not guessed")
                .isEqualTo(leaf.getNotAfter().toInstant())
                .isAfter(Now.instant().plus(80, ChronoUnit.DAYS));
            assertThat((Instant) stored.get(CertificateModel.ISSUED_ON))
                .as("step 3: issuance is stamped").isNotNull();

            // 4. The CA really walked the protocol; nothing here short-circuited.
            assertThat(ca.requests())
                .as("step 4: every RFC 8555 step was served")
                .contains("/directory", "/new-account", "/new-order");
            assertThat(ca.requests().stream().anyMatch(p -> p.startsWith("/challenge/")))
                .as("step 4: including a triggered challenge").isTrue();
            assertThat(ca.requests().stream().anyMatch(p -> p.startsWith("/certificate/")))
                .as("step 4: and a downloaded certificate").isTrue();

            // 5. The ACCOUNT KEY is persisted and REUSED: a second order must not register
            //    a second account (a new account per order is how a CA rate-limits you out).
            int accountRows = accountKeyRows();
            assertThat(accountRows).as("step 5: exactly one account key row exists")
                .isEqualTo(1);
            domain(siteId, "second.test");
            AcmeService.RequestOutcome second = acme.requestCertificate(List.of("second.test"),
                "ACME second order", null, CertificateAuthority.Requester.SYSTEM);
            assertThat(second.issued()).as("step 5: the second order also succeeded")
                .isTrue();
            assertThat(accountKeyRows())
                .as("step 5: and reused the stored account key rather than minting another")
                .isEqualTo(accountRows);
        });
    }

    /**
     * DNS-01 for a WILDCARD: the TXT record is published under the BASE identifier (the ACME
     * identifier of {@code *.x} is {@code x}), the value is the challenge digest, and the
     * record is removed again whatever happens, an order its runner's stop ends included -- a
     * left-behind TXT is a standing authorization for anyone who can order.
     */
    @Test
    void aWildcardDnsOrderPublishesTheDigestAndCleansItUp() {
        Db.run(datasource, () -> {
            int siteId = site("acme-wild");
            domain(siteId, "*.wild.test");
            publisher.published.clear();
            publisher.removed.clear();

            // The CA accepts only when a value for the name it would look up was really
            // published. The lookup is by the RR name the CA would query, which is what
            // makes "published under the wrong name" a FAILING order rather than a pass.
            // AIDEV-NOTE: the RR name acme4j hands the publisher is FULLY QUALIFIED
            // ("_acme-challenge.wild.test."), so the lookup a CA would do carries the
            // trailing dot too. A publisher that wrote the name verbatim into a zone without
            // normalizing it would create the wrong owner name; the internal publisher
            // strips it (InternalDnsTxtPublisher.relativeOwner).
            ca.validateDnsWith((token, identifier) ->
                publisher.valueOf("_acme-challenge." + identifier + ".") != null);
            assertThat(publisher.published)
                .as("precondition: nothing is published before the order starts").isEmpty();

            AcmeService.RequestOutcome wildcard = acme.requestCertificate(List.of("*.wild.test"),
                "ACME wildcard", null, CertificateModel.CHALLENGE_DNS, publisher.id(),
                CertificateAuthority.Requester.SYSTEM);

            // 1. The order succeeded through the DNS-01 lane.
            assertThat(wildcard.issued())
                .as("step 1: the wildcard order produced a certificate; published so far: %s",
                    publisher.published.stream().map(DnsTxtRecord::name).toList())
                .isTrue();
            int certId = wildcard.certificateId();

            // 2. The record name drops the wildcard label -- publishing under
            //    "_acme-challenge.*.wild.test" would never validate.
            assertThat(publisher.published)
                .as("step 2: exactly one TXT record was published")
                .hasSize(1);
            assertThat(publisher.published.get(0).name())
                .as("step 2: under the BASE identifier of the wildcard SAN, fully qualified")
                .isEqualTo("_acme-challenge.wild.test.")
                .doesNotContain("*");
            assertThat(publisher.published.get(0).value())
                .as("step 2: carrying the challenge digest (a base64url SHA-256)")
                .hasSize(43)
                .matches("[A-Za-z0-9_-]+");

            // 3. It is REMOVED again: the TXT value authorizes issuance for the name, so
            //    leaving it published outlives the order it belonged to.
            assertThat(publisher.removed)
                .as("step 3: the TXT record was cleaned up")
                .extracting(DnsTxtRecord::name)
                .containsExactly("_acme-challenge.wild.test.");

            // 4. STATE: the stored certificate really carries the wildcard SAN.
            Row stored = Models.get(CertificateModel.class).findById(certId);
            assertThat(subjectAltNames(leafOf(stored.get(CertificateModel.CERTIFICATE_PEM))))
                .as("step 4: the issued certificate covers the wildcard")
                .containsExactly("*.wild.test");
            assertThat((String) stored.get(CertificateModel.CHALLENGE_TYPE))
                .as("step 4: recorded as the DNS-01 order it was")
                .isEqualTo(CertificateModel.CHALLENGE_DNS);

            // 5. The same order through a publisher whose records need the 30-second propagation window, run on a
            //    runner of its own: inside that window the runner's stop begins, and the order ends well inside the
            //    stop's budget, so nothing of it is left to write once its owner closes the datasource.
            domain(siteId, "*.stopped.test");
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS, 30);
            JobRunnerGroup owner = new JobRunnerGroup("acme-stop");
            JobRunnerGroup.Member orders = owner.member("acme-stop-orders", JobRunnerGroup.StopMode.DRAIN);
            AtomicReference<AcmeService.RequestOutcome> stopped = new AtomicReference<>();
            try {
                orders.get().fireAndForget(() -> Db.run(datasource, () -> stopped.set(acme.requestCertificate(
                    List.of("*.stopped.test"), "ACME stopped", null, CertificateModel.CHALLENGE_DNS, propagating.id(),
                    CertificateAuthority.Requester.SYSTEM))));
                Poll.until("step 5: the order published its record and waits out the window", Duration.ofSeconds(10),
                    () -> !propagating.published.isEmpty());
                Now.Stopwatch stopping = Now.stopwatch();
                assertThat(owner.stop(RuntimeJobs.STOP_TIMEOUT_MS))
                    .as("step 5: the order's runner ended within the stop's budget").isEmpty();
                assertThat(Duration.ofNanos(stopping.elapsedNanos()))
                    .as("step 5: long before its window would have passed").isLessThan(Duration.ofSeconds(5));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("step 5: the stop was interrupted", interrupted);
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.DNS_PROPAGATION_SECONDS, 0);
            }

            // 6. It removed what it published, through the publisher it used.
            assertThat(propagating.published).extracting(DnsTxtRecord::name)
                .as("step 6: the one record of the stopped order").containsExactly("_acme-challenge.stopped.test.");
            assertThat(propagating.removed).as("step 6: is removed again").containsExactlyElementsOf(
                propagating.published);

            // 7. Its row stays as a stopped process leaves it: pending, holding no certificate and no failure, and
            //    the renewal sweep takes it up once it is stale.
            assertThat(stopped.get().issued()).as("step 7: the stopped order issued nothing").isFalse();
            Row stoppedRow = latestCertificateNamed("ACME stopped");
            assertThat(stopped.get().certificateId()).as("step 7: it names its own row")
                .isEqualTo(stoppedRow.get(CertificateModel.ID));
            assertThat((String) stoppedRow.get(CertificateModel.STATUS)).as("step 7: the row stays pending")
                .isEqualTo(CertificateModel.STATUS_PENDING);
            assertThat((String) stoppedRow.get(CertificateModel.CERTIFICATE_PEM)).as("step 7: with no certificate")
                .isNull();
            assertThat((String) stoppedRow.get(CertificateModel.RENEWAL_ERROR))
                .as("step 7: and no failure: a stop is no CA's refusal").isNull();
            assertThat(AcmeService.findRenewalCandidates(Models.get(CertificateModel.class),
                    Now.instant().plus(Duration.ofDays(1))))
                .extracting(row -> (Object) row.get(CertificateModel.ID))
                .as("step 7: a day later the renewal sweep orders it again")
                .contains((Object) stoppedRow.get(CertificateModel.ID));
        });
    }

    /**
     * The refusals, which are what make the successes mean anything: a validation the CA
     * fails and an order the CA rejects at finalize must both leave NO certificate and a
     * recorded reason -- never a row that looks issued.
     */
    @Test
    void aRefusedOrderStoresNoCertificateAndRecordsWhy() {
        Db.run(datasource, () -> {
            int siteId = site("acme-refused");
            domain(siteId, "refused.test");
            domain(siteId, "badcsr.test");

            // 1. THE CA CANNOT VALIDATE: the shape of a host that is not actually reachable.
            ca.refuseValidation(true);
            AcmeService.RequestOutcome failed = acme.requestCertificate(List.of("refused.test"),
                "ACME refused", null, CertificateAuthority.Requester.SYSTEM);
            ca.refuseValidation(false);
            assertThat(failed.issued())
                .as("step 1: a refused order reports failure").isFalse();

            Row refusedRow = latestCertificateNamed("ACME refused");
            assertThat(failed.certificateId())
                .as("step 1: and names the very row it stamped, so a caller reads THAT reason")
                .isEqualTo(refusedRow.get(CertificateModel.ID));
            assertThat((String) refusedRow.get(CertificateModel.STATUS))
                .as("step 1: the row is stamped error, not left looking pending")
                .isEqualTo(CertificateModel.STATUS_ERROR);
            assertThat((String) refusedRow.get(CertificateModel.CERTIFICATE_PEM))
                .as("step 1: and holds NO certificate").isNull();
            assertThat((String) refusedRow.get(CertificateModel.RENEWAL_ERROR))
                .as("step 1: the failure names the challenge and the identifier")
                .contains("refused.test");
            assertThat((Instant) refusedRow.get(CertificateModel.NEXT_ATTEMPT_AT))
                .as("step 1: with a backed-off retry rather than a tight loop")
                .isAfter(Now.instant());

            // 2. The CA rejects at FINALIZE, after the authorizations passed: a different
            //    failure point that must land in the same recorded shape.
            ca.validateHttpWith((token, identifier) ->
                acme.getChallengeResponse(token, identifier) != null);
            ca.refuseFinalize(true);
            AcmeService.RequestOutcome rejected = acme.requestCertificate(List.of("badcsr.test"),
                "ACME rejected", null, CertificateAuthority.Requester.SYSTEM);
            ca.refuseFinalize(false);
            assertThat(rejected.issued())
                .as("step 2: a finalize rejection reports failure too").isFalse();
            Row rejectedRow = latestCertificateNamed("ACME rejected");
            assertThat((String) rejectedRow.get(CertificateModel.CERTIFICATE_PEM))
                .as("step 2: no certificate was stored").isNull();
            assertThat((String) rejectedRow.get(CertificateModel.RENEWAL_ERROR))
                .as("step 2: and the CA's own problem detail is what got recorded")
                .contains("rejected the certificate signing request");
        });
    }

    @Test
    void aTestLaneOrdersFromNoCertificateAuthorityButAFakeOnTheLoopback() {
        Db.run(datasource, () -> {
            int siteId = site("acme-test-lane");
            String[] real = {"", "https://acme-v02.api.letsencrypt.org/directory"};
            int asked = ca.requests().size();
            try {
                for (int i = 0; i < real.length; i++) {
                    // 1. Let's Encrypt by default, then a real directory by address: refused before any network call,
                    //    the order stored as failed with why.
                    String hostname = "test-lane-" + i + ".test";
                    domain(siteId, hostname);
                    Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, real[i]);
                    AcmeService.RequestOutcome refused = acme.requestCertificate(List.of(hostname),
                        "ACME test lane " + i, null, CertificateAuthority.Requester.SYSTEM);
                    assertThat(refused.issued()).as("step 1: " + real[i] + " is never ordered from").isFalse();
                    assertThat((String) latestCertificateNamed("ACME test lane " + i)
                            .get(CertificateModel.RENEWAL_ERROR))
                        .as("step 1: the stored failure says a test orders from a fake only")
                        .contains("fake certificate authority on the loopback");
                }
            } finally {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Ssl.ACME_DIRECTORY_URL, ca.directoryUrl());
            }

            // 2. Neither reached the fake either: the refusal came before anything was asked of any CA.
            assertThat(ca.requests()).as("step 2: no request was made").hasSize(asked);
        });
    }

    // -- fixture plumbing -----------------------------------------------------

    private static int site(String slug) {
        Row site = Models.get(SiteModel.class).createEmptyRow();
        site.set(SiteModel.NAME, "ACME contract " + slug);
        site.set(SiteModel.SLUG, slug);
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:redirect");
        site.set(SiteModel.SETTINGS, Map.of("target", "https://example.com"));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        Models.get(SiteModel.class).save(site);
        return site.get(SiteModel.ID);
    }

    private static void domain(int siteId, String hostname) {
        Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, siteId);
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, hostname.startsWith("*.")
            ? "wildcard" : "exact");
        domain.set(SiteDomainModel.FORCE_SSL, false);
        Models.get(SiteDomainModel.class).save(domain);
    }

    private static int accountKeyRows() {
        return Models.get(CertificateModel.class).find()
            .where(CertificateModel.PROVIDER.eq(CertificateModel.PROVIDER_ACME_ACCOUNT))
            .all().size();
    }

    private static Row latestCertificateNamed(String niceName) {
        return Models.get(CertificateModel.class).find()
            .where(CertificateModel.NICE_NAME.eq(niceName))
            .first();
    }

    private static X509Certificate leafOf(String pem) {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(
                    pem.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception malformed) {
            throw new IllegalStateException("the stored chain is not a certificate", malformed);
        }
    }

    private static List<String> subjectAltNames(X509Certificate certificate) {
        List<String> names = new ArrayList<>();
        try {
            var alternatives = certificate.getSubjectAlternativeNames();
            if (alternatives != null) {
                for (List<?> entry : alternatives) {
                    if (entry.size() > 1) {
                        names.add(String.valueOf(entry.get(1)));
                    }
                }
            }
        } catch (Exception unreadable) {
            throw new IllegalStateException(unreadable);
        }
        return names;
    }
}
