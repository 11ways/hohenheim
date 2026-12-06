package be.elevenways.hohenheim.test.instance;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.instance.CertificateHandOverOperations;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.instance.CertificateHandOvers;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.tls.CertificatePem;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.TlsCertificateTest;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.testsupport.time.Poll;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.ServedApp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.IOException;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A certificate handed to apps on the REAL daemons of the primary live host: read as files inside a Docker app and an
 * Incus system container, the key readable by its owner alone, refused in words for a VM, written again into both on
 * a renewal after which the Docker app runs again, and taken out of both by a take-back.
 *
 * AIDEV-NOTE: the Docker host and the Incus host are two server records of the ONE machine, each enrolled through
 * the product's own ceremony under a name of its own, as every live class's authorized_keys sweep needs.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: needs a real Docker and Incus daemon; runs via `zenit-dev test --all`
class CertificateHandOverLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    /** Unique per live class: the authorized_keys sweep is keyed on these names. */
    private static final String DOCKER_HOST = "v1-live-cert-docker";
    private static final String INCUS_HOST = "v1-live-cert-incus";

    private static final String NAME = "v1-vpn.hand-over.test";

    private static SqlDatasource datasource;
    private static LiveIncusHost remote;
    private static String enrolledFingerprint;
    private static Boolean savedNftables;
    private static final List<Integer> made = new ArrayList<>();
    private static Integer certificateId;

    @BeforeAll
    static void setUp() {
        remote = LiveIncusHost.requirePrimary();
        datasource = APP.database();
        savedNftables = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NFTABLES_ENABLED);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, true);
        Db.run(datasource, () -> {
            enrolledFingerprint = remote.enrollThroughProduct(INCUS_HOST, "hohenheim-v1-live-cert");
            remote.enrollDockerThroughProduct(DOCKER_HOST);
        });
    }

    @AfterAll
    static void tearDown() {
        if (datasource != null) {
            Db.run(datasource, () -> {
                for (Integer app : made) {
                    try {
                        new InstanceService().destroyWithData(app);
                    } catch (RuntimeException alreadyGone) {
                        System.out.println("=== cleanup: instance " + app + " -> " + alreadyGone.getMessage());
                    }
                }
                if (certificateId != null && Models.get(CertificateModel.class).findById(certificateId) != null) {
                    Models.get(CertificateModel.class).delete(certificateId);
                }
            });
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NFTABLES_ENABLED, savedNftables);
        if (remote == null) {
            return;
        }
        System.out.println("=== cleanup: shared objects -> " + remote.releaseControllerSharedObjects());
        System.out.println("=== cleanup: authorized_keys -> " + remote.releaseAuthorizedKeys());
        if (enrolledFingerprint != null) {
            try {
                remote.removeTrustEntry(enrolledFingerprint);
            } catch (IOException ignored) {
                // nothing enrolled, nothing to remove
            }
        }
    }

    @Test
    void aCertificateIsReadInsideADockerAppAndASystemContainerAgainAfterItsRenewal() throws Exception {
        KeyPair keys = TlsCertificateTest.generateKeyPair();
        KeyPair renewedKeys = TlsCertificateTest.generateKeyPair();
        String renewedPem = TlsCertificateTest.certToPem(
            TlsCertificateTest.generateSelfSignedCert(renewedKeys, NAME)).trim();
        String renewedKey = TlsCertificateTest.keyToPem(renewedKeys).trim();
        Db.run(datasource, () -> {
            AccessContext operator = TenantConduits.operator();
            Row dockerServer = Models.get(HostModel.class).findByName(DOCKER_HOST);
            HostShell shell = HostShell.forHost(dockerServer);
            int incusServer = Models.get(HostModel.class).findByName(INCUS_HOST).get(HostModel.ID);
            Row certificate = certificate(keys);
            InstanceService service = new InstanceService();
            int docker = record("v1-cert-docker", "hohenheim:docker_container", dockerServer.get(HostModel.ID),
                Map.of("image", "alpine", "tag", "3.22", "command", "sleep 3600", "memory_limit_mb", 128));
            int box = record("v1-cert-box", "hohenheim:system_container", incusServer,
                Map.of("image", "alpine/3.22", "memory_limit_mb", 128));
            int vm = record("v1-cert-vm", "hohenheim:vm", incusServer,
                Map.of("image", "alpine/3.22/cloud", "memory_limit_mb", 512));
            String dockerHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, docker);
            String boxHandle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, box);
            service.deploy(docker);
            service.deploy(box);
            String chain = CertificatePem.chainText(certificate.get(CertificateModel.CERTIFICATE_PEM));

            // 1. Handed to the running Docker app: the chain and the key are files inside it, the key mode 600.
            assertThat(CertificateHandOvers.handOver(row(docker), new CertificateHandOverOperations.HandOverInput(
                    NAME, "/certs", "restart"), operator).written())
                .as("step 1: written into the Docker app now").isTrue();
            assertThat(shell.run("docker exec " + dockerHandle + " cat /certs/fullchain.pem").text().trim())
                .as("step 1: the chain inside the Docker app").isEqualTo(chain.trim());
            assertThat(shell.run("docker exec " + dockerHandle + " stat -c %a /certs/privkey.pem").text().trim())
                .as("step 1: the key readable by its owner alone").isEqualTo("600");

            // 2. Handed to the running system container, the same two files inside it.
            assertThat(CertificateHandOvers.handOver(row(box), new CertificateHandOverOperations.HandOverInput(
                    NAME, "/etc/v1-certs", "nothing"), operator).written())
                .as("step 2: written into the system container now").isTrue();
            assertThat(execQuietly(boxHandle, "cat /etc/v1-certs/fullchain.pem").trim())
                .as("step 2: the chain inside the system container").isEqualTo(chain.trim());
            assertThat(execQuietly(boxHandle, "stat -c %a /etc/v1-certs/privkey.pem").trim())
                .as("step 2: the key readable by its owner alone").isEqualTo("600");

            // 3. A VM cannot take files before it starts: refused in words, nothing handed over.
            Violations refused = catchThrowableOfType(Violations.class, () -> CertificateHandOvers.handOver(row(vm),
                new CertificateHandOverOperations.HandOverInput(NAME, "/certs", "restart"), operator));
            assertThat((Object) refused).as("step 3: the VM is refused").isNotNull();
            assertThat(refused.all().getFirst().message().key()).as("step 3: as an app that takes no files")
                .isEqualTo("certificate_hand_over_no_files");

            // 4. A renewal writes the new chain into both, and the Docker app is restarted.
            String startedBefore = shell.run("docker inspect -f '{{.State.StartedAt}}' " + dockerHandle).text().trim();
            certificate.set(CertificateModel.CERTIFICATE_PEM, renewedPem);
            certificate.set(CertificateModel.PRIVATE_KEY_PEM, renewedKey);
            Models.get(CertificateModel.class).save(certificate);
            String renewed = CertificatePem.chainText(renewedPem).trim();
            Poll.until("the renewal reached both apps", Duration.ofSeconds(90), Duration.ofSeconds(2),
                () -> renewed.equals(shell.run("docker exec " + dockerHandle + " cat /certs/fullchain.pem").text()
                    .trim()) && renewed.equals(execQuietly(boxHandle, "cat /etc/v1-certs/fullchain.pem").trim())
                    && !startedBefore.equals(shell.run("docker inspect -f '{{.State.StartedAt}}' " + dockerHandle)
                    .text().trim()));

            // 5. A take-back takes the files out of both.
            CertificateHandOvers.takeBack(row(docker), "/certs", operator);
            CertificateHandOvers.takeBack(row(box), "/etc/v1-certs", operator);
            assertThat(shell.run("docker exec " + dockerHandle + " test -e /certs/fullchain.pem").ok())
                .as("step 5: gone from the Docker app").isFalse();
            assertThat(execQuietly(boxHandle, "test -e /etc/v1-certs/privkey.pem && echo held || echo gone").trim())
                .as("step 5: gone from the system container").isEqualTo("gone");
        });
    }

    private static Row certificate(KeyPair keys) {
        try {
            CertificateModel certificates = Models.get(CertificateModel.class);
            Row cert = certificates.createEmptyRow();
            cert.set(CertificateModel.NICE_NAME, NAME);
            cert.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_CUSTOM);
            cert.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
            cert.set(CertificateModel.DOMAIN_NAMES_TEXT, NAME);
            cert.set(CertificateModel.CERTIFICATE_PEM, TlsCertificateTest.certToPem(
                TlsCertificateTest.generateSelfSignedCert(keys, NAME)).trim());
            cert.set(CertificateModel.PRIVATE_KEY_PEM, TlsCertificateTest.keyToPem(keys).trim());
            certificates.save(cert);
            certificateId = cert.get(CertificateModel.ID);
            return cert;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static int record(String name, String kind, int hostId, Map<String, Object> settings) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, kind);
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(settings));
        row.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(row);
        int id = row.get(InstanceModel.ID);
        made.add(id);
        return id;
    }

    private static Row row(int id) {
        return Models.get(InstanceModel.class).findById(id);
    }

    private static String execQuietly(String handle, String command) {
        try {
            return remote.exec(handle, command);
        } catch (IOException notReady) {
            return "";
        }
    }
}
