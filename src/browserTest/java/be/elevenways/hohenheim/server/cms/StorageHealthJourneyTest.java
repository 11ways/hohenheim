package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.model.HostAlertLatchModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.host.DiskSpace;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.HostMemory;
import be.elevenways.hohenheim.server.host.HostProbe;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.host.StorageHealthSource;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.OutgoingMessage;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.test.support.FakeTransport;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server's storage health, read from what its tools print, said on its page and the dashboard while it is in
 * trouble, and mailed once when a pool, array or drive enters trouble, leaves it or is no longer listed, as a full disk
 * is.
 *
 * AIDEV-NOTE: the ZFS, md and SMART rows are composed in the documented formats (OpenZFS {@code zpool status -p},
 * {@code /proc/mdstat}, smartmontools 7 {@code smartctl -n standby -H} with its exit status, and for an NVMe drive
 * its {@code -H -A -j} JSON as smartmontools' nvmeprint.cpp writes it); the rows marked "as read on" are real output
 * of a real machine. No NVMe output of a real machine is here yet. The test servers carry btrfs only, so
 * StorageHealthLiveTest proves the read itself against a real machine.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class StorageHealthJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final long GIB = 1024L * 1024 * 1024;

    private static final DiskSpace ROOMY = new DiskSpace(100 * GIB, 50 * GIB);

    private static final String HOST = "storage-journey";

    private static final String ADDRESS = "ops@storage-journey.example.test";

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    private static final String OPEN = ". Open de server " + HOST + " in Hohenheim om al zijn opslag te zien.";

    private static final String TANK_HEALTHY = """
          pool: tank
         state: ONLINE
        config:

        	NAME        STATE     READ WRITE CKSUM
        	tank        ONLINE       0     0     0

        errors: No known data errors
        """;

    private static final String TANK_DEGRADED = """
          pool: tank
         state: DEGRADED
        config:

        	NAME        STATE     READ WRITE CKSUM
        	tank        DEGRADED     0     0     3

        errors: No known data errors
        """;

    private static final String SDA_UNJUDGED = "disk sda\nmissing smartctl\n";

    @BeforeAll
    static void boot() throws Exception {
        HohenheimEndpoints.init();
    }

    /** Each row: what one source's lines printed with their exit status, and what the source answers. */
    static Stream<Arguments> recorded() {
        return Stream.of(
            Arguments.of("zfs: a healthy pool and a degraded one, one status", StorageHealthSources.ZFS, """
                  pool: tank
                 state: ONLINE
                  scan: scrub repaired 0B in 00:01:02 with 0 errors on Sun Nov 30 00:25:03 2025
                config:

                    NAME        STATE     READ WRITE CKSUM
                    tank        ONLINE       0     0     0
                      mirror-0  ONLINE       0     0     0
                        sda     ONLINE       0     0     0
                        sdb     ONLINE       0     0     0

                errors: No known data errors

                  pool: vault
                 state: DEGRADED
                status: One or more devices could not be used because the label is missing or
                    invalid.  Sufficient replicas exist for the pool to continue
                    functioning in a degraded state.
                action: Replace the device using 'zpool replace'.
                  scan: none requested
                config:

                    NAME                     STATE     READ WRITE CKSUM
                    vault                    DEGRADED     0     0     0
                      mirror-0               DEGRADED     0     0     0
                        sdc                  ONLINE       0     0     3
                        9876543210123456789  UNAVAIL      0     0     0  was /dev/sdd1

                errors: No known data errors
                """, 0, List.of("tank healthy errors=0 scrubbed=2025-11-30T00:25:03Z", "vault degraded errors=3")),
            Arguments.of("zfs: an online pool with data errors is degraded, an unavailable one faulted",
                StorageHealthSources.ZFS, """
                  pool: data
                 state: ONLINE
                  scan: scrub repaired 0B in 00:00:05 with 2 errors on Mon Dec  1 03:00:00 2025
                config:

                    NAME        STATE     READ WRITE CKSUM
                    data        ONLINE       0     0     0
                      sde       ONLINE       0     0     0

                errors: 2 data errors, use '-v' for a list

                  pool: cold
                 state: UNAVAIL
                status: One or more devices could not be opened.  There are insufficient
                    replicas for the pool to continue functioning.
                config:

                    NAME        STATE     READ WRITE CKSUM
                    cold        UNAVAIL      0     0     0  insufficient replicas
                      sdf       UNAVAIL      0     0     0  cannot open

                errors: No known data errors
                """, 0, List.of("data degraded errors=2 scrubbed=2025-12-01T03:00:00Z", "cold faulted errors=0")),
            Arguments.of("zfs: permanent errors with every counter at zero are degraded", StorageHealthSources.ZFS,
                """
                  pool: rpool
                 state: ONLINE
                status: One or more devices has experienced an error resulting in data
                	corruption.  Applications may be affected.
                action: Restore the file in question if possible.  Otherwise restore the
                	entire pool from backup.
                   see: https://openzfs.github.io/openzfs-docs/msg/ZFS-8000-8A
                  scan: scrub repaired 0B in 00:10:12 with 1 errors on Sun Nov 30 00:34:13 2025
                config:

                	NAME        STATE     READ WRITE CKSUM
                	rpool       ONLINE       0     0     0
                	  sda3      ONLINE       0     0     0

                errors: Permanent errors have been detected in the following files:

                        rpool/data/vm-100-disk-0:<0x1>
                """, 0, List.of("rpool degraded errors=0 scrubbed=2025-11-30T00:34:13Z")),
            Arguments.of("zfs: an online pool whose member counted checksum errors is degraded",
                StorageHealthSources.ZFS, """
                  pool: fast
                 state: ONLINE
                config:

                	NAME        STATE     READ WRITE CKSUM
                	fast        ONLINE       0     0     0
                	  mirror-0  ONLINE       0     0     0
                	    nvme0n1 ONLINE       0     0     0
                	    nvme1n1 ONLINE       0     0     2

                errors: No known data errors
                """, 0, List.of("fast degraded errors=2")),
            Arguments.of("zfs: a resilver in progress is degraded until it ends", StorageHealthSources.ZFS, """
                  pool: tank
                 state: ONLINE
                  scan: resilver in progress since Mon Dec  1 10:00:00 2025
                	1.20T scanned at 1.10G/s, 600G issued at 550M/s, 2.40T total
                	600G resilvered, 25.00% done, 00:57:12 to go
                config:

                	NAME        STATE     READ WRITE CKSUM
                	tank        ONLINE       0     0     0
                	  mirror-0  ONLINE       0     0     0
                	    sda     ONLINE       0     0     0
                	    sdb     ONLINE       0     0     0  (resilvering)

                errors: No known data errors
                """, 0, List.of("tank degraded errors=0")),
            Arguments.of("zfs: a suspended pool is faulted, a removed member degrades", StorageHealthSources.ZFS, """
                  pool: cold
                 state: SUSPENDED
                status: One or more devices are faulted in response to IO failures.
                config:

                	NAME        STATE     READ WRITE CKSUM
                	cold        UNAVAIL      0     0     0  insufficient replicas
                	  sdf       FAULTED      3    12     0  too many errors

                errors: List of errors unavailable: pool I/O is currently suspended

                  pool: warm
                 state: DEGRADED
                config:

                	NAME        STATE     READ WRITE CKSUM
                	warm        DEGRADED     0     0     0
                	  mirror-0  DEGRADED     0     0     0
                	    sdg     ONLINE       0     0     0
                	    sdh     REMOVED      0     0     0

                errors: No known data errors
                """, 0, List.of("cold faulted errors=15", "warm degraded errors=0")),
            Arguments.of("zfs: a spare standing ready and a log device keep a pool healthy", StorageHealthSources.ZFS,
                """
                  pool: tank
                 state: ONLINE
                config:

                	NAME        STATE     READ WRITE CKSUM
                	tank        ONLINE       0     0     0
                	  mirror-0  ONLINE       0     0     0
                	    sda     ONLINE       0     0     0
                	    sdb     ONLINE       0     0     0
                	logs
                	  nvme0n1   ONLINE       0     0     0
                	spares
                	  sdc       AVAIL

                errors: No known data errors
                """, 0, List.of("tank healthy errors=0")),
            Arguments.of("zfs: the module without its tool, as read on a pve container, did not answer",
                StorageHealthSources.ZFS, "missing zpool\n", 0, List.of("unread tool_missing(zpool)")),
            Arguments.of("zfs: no module, no pools", StorageHealthSources.ZFS, "", 0, List.of()),
            Arguments.of("zfs: the module and no pools", StorageHealthSources.ZFS, "no pools available\n", 0,
                List.of()),
            Arguments.of("zfs: a refused zpool did not answer", StorageHealthSources.ZFS,
                "Permission denied the ZFS utilities must be run as root.\n", 1, List.of("unread denied")),
            Arguments.of("zfs: a pool block without its state is unreadable, never healthy", StorageHealthSources.ZFS,
                "  pool: tank\nconfig:\n\ttank 0 0 0\n", 0, List.of("unread unreadable")),
            Arguments.of("btrfs: clean, counted errors, a missing device and no counters", StorageHealthSources.BTRFS,
                """
                fs 6f1c2e5a-0d1b-4c43-9a51-0b2c3d4e5f60 default
                dev 1 missing=0
                write_errs 0
                read_errs 0
                flush_errs 0
                corruption_errs 0
                generation_errs 0
                fs 7a2b3c4d-1e2f-4a5b-8c6d-7e8f9a0b1c2d
                dev 1 missing=0
                write_errs 0
                read_errs 1
                flush_errs 0
                corruption_errs 2
                generation_errs 0
                fs 8b3c4d5e-2f3a-4b5c-9d7e-8f9a0b1c2d3e backup
                dev 1 missing=0
                write_errs 0
                read_errs 0
                flush_errs 0
                corruption_errs 0
                generation_errs 0
                dev 2 missing=1
                write_errs 0
                read_errs 0
                flush_errs 0
                corruption_errs 0
                generation_errs 0
                fs 9c4d5e6f-3a4b-4c5d-8e8f-9a0b1c2d3e4f old
                unreported
                """, 0, List.of("default healthy errors=0", "7a2b3c4d-1e2f-4a5b-8c6d-7e8f9a0b1c2d degraded errors=3",
                    "backup degraded errors=0", "old not_known unreported")),
            Arguments.of("btrfs: a line the read does not know is unreadable", StorageHealthSources.BTRFS,
                "fs d642d88d-15c3-49b5-875f-74bce8ba5241 default\ndev 1 missing=0\nwrite_errs 0 extra\n", 0,
                List.of("unread unreadable")),
            Arguments.of("md: whole, a member short, a failed member and an inactive array", StorageHealthSources.MD,
                """
                Personalities : [raid1] [raid6] [raid5] [raid4]
                md0 : active raid1 sdb1[1] sda1[0]
                      1046528 blocks super 1.2 [2/2] [UU]

                md1 : active raid5 sdc1[0] sdd1[1](F) sde1[2]
                      2093056 blocks super 1.2 level 5, 512k chunk, algorithm 2 [3/2] [U_U]

                md2 : active raid1 sdf1[0]
                      1046528 blocks super 1.2 [2/1] [U_]

                md3 : inactive sdg1[0](S)
                      1046528 blocks super 1.2

                unused devices: <none>
                """, 0, List.of("md0 healthy", "md1 degraded", "md2 degraded", "md3 faulted")),
            Arguments.of("md: no arrays, as read on a pve host", StorageHealthSources.MD,
                "Personalities : \nunused devices: <none>\n", 0, List.of()),
            Arguments.of("md: what is no mdstat is unreadable", StorageHealthSources.MD, "cat: /proc/mdstat: I/O error\n",
                0, List.of("unread unreadable")),
            Arguments.of("smart: ATA and NVMe passed and failing, a SAS OK, and devices that are no drives",
                StorageHealthSources.SMART, """
                disk sda
                disk sdb
                disk zram0
                disk zd16
                disk sdc
                disk nvme0n1
                disk nvme1n1
                == sda
                smartctl 7.4 2023-08-01 r5530 [x86_64-linux-6.8.12-4-pve] (local build)
                Copyright (C) 2002-23, Bruce Allen, Christian Franke, www.smartmontools.org

                === START OF READ SMART DATA SECTION ===
                SMART overall-health self-assessment test result: PASSED

                @@exit 0
                == sdb
                === START OF READ SMART DATA SECTION ===
                SMART overall-health self-assessment test result: FAILED!
                Drive failure expected in less than 24 hours. SAVE ALL DATA.
                See vendor-specific Attribute list for failed Attributes.

                @@exit 24
                == sdc
                === START OF READ SMART DATA SECTION ===
                SMART Health Status: OK

                @@exit 0
                == nvme0n1
                === START OF SMART DATA SECTION ===
                SMART overall-health self-assessment test result: PASSED

                @@exit 0
                == nvme1n1
                === START OF SMART DATA SECTION ===
                SMART overall-health self-assessment test result: FAILED!
                - available spare has fallen below threshold

                @@exit 8
                """, 0, List.of("sda healthy", "sdb failing", "sdc healthy", "nvme0n1 healthy", "nvme1n1 failing")),
            Arguments.of("smart: a PASSED text with exit bit 3 set is failing", StorageHealthSources.SMART,
                "disk sda\n== sda\nSMART overall-health self-assessment test result: PASSED\n@@exit 8\n", 0,
                List.of("sda failing")),
            Arguments.of("smart: a pre-failure attribute at its threshold (bit 4) is failing", StorageHealthSources.SMART,
                "disk sda\n== sda\nSMART overall-health self-assessment test result: PASSED\n@@exit 16\n", 0,
                List.of("sda failing")),
            Arguments.of("smart: a worn NVMe that says FAILED (reliability flag, wear 104%) with its spare above its"
                    + " threshold is healthy", StorageHealthSources.SMART,
                "disk nvme0n1\n" + nvme(0x04, 100, 10, 104, 0), 0, List.of("nvme0n1 healthy errors=0")),
            Arguments.of("smart: an NVMe whose spare is at its threshold is failing", StorageHealthSources.SMART,
                "disk nvme0n1\n" + nvme(0x01, 10, 10, 30, 0), 0, List.of("nvme0n1 failing errors=0")),
            Arguments.of("smart: an NVMe with its spare above its threshold and no warning is healthy, worn or not",
                StorageHealthSources.SMART, "disk nvme0n1\n" + nvme(0, 11, 10, 140, 0), 0,
                List.of("nvme0n1 healthy errors=0")),
            Arguments.of("smart: a read-only NVMe (warning bit 3) is failing", StorageHealthSources.SMART,
                "disk nvme0n1\n" + nvme(0x08, 100, 10, 2, 0), 0, List.of("nvme0n1 failing errors=0")),
            Arguments.of("smart: an NVMe whose power-loss protection failed (warning bit 4) is failing",
                StorageHealthSources.SMART, "disk nvme0n1\n" + nvme(0x10, 100, 10, 2, 0), 0,
                List.of("nvme0n1 failing errors=0")),
            Arguments.of("smart: a warning bit this build does not know (bit 5) fails closed",
                StorageHealthSources.SMART, "disk nvme0n1\n" + nvme(0x20, 100, 10, 2, 0), 0,
                List.of("nvme0n1 failing errors=0")),
            Arguments.of("smart: the reliability flag alone, unworn, is healthy", StorageHealthSources.SMART,
                "disk nvme0n1\n" + nvme(0x04, 100, 10, 20, 0), 0, List.of("nvme0n1 healthy errors=0")),
            Arguments.of("smart: a temperature warning (bit 1) is said and judges nothing", StorageHealthSources.SMART,
                "disk nvme0n1\n" + nvme(0x02, 100, 10, 20, 0), 0, List.of("nvme0n1 healthy errors=0")),
            Arguments.of("smart: media errors on the first reading alert nobody", StorageHealthSources.SMART,
                "disk nvme0n1\n" + nvme(0x04, 100, 10, 104, 7), 0, List.of("nvme0n1 healthy errors=7")),
            Arguments.of("smart: a smartctl older than 7.0 has no JSON, so the NVMe is not known, never failing",
                StorageHealthSources.SMART, """
                disk nvme0n1
                == nvme0n1
                @@parts
                smartctl 6.6 2016-05-31 r4324 [x86_64-linux-4.19.0-27-amd64] (local build)
                Copyright (C) 2002-16, Bruce Allen, Christian Franke, www.smartmontools.org

                =======> UNRECOGNIZED OPTION: j

                Use smartctl -h to get a usage summary

                @@exit 1
                """, 0, List.of("nvme0n1 not_known no_log")),
            Arguments.of("smart: an NVMe whose health log cannot be read is not known, its FAILED word ignored",
                StorageHealthSources.SMART, """
                disk nvme0n1
                == nvme0n1
                @@parts
                {
                  "json_format_version": [1, 0],
                  "smartctl": {"version": [7, 3], "exit_status": 4,
                    "messages": [{"string": "Read NVMe SMART/Health Information failed: NVMe Status 0x4002",
                      "severity": "error"}]},
                  "device": {"name": "/dev/nvme0n1", "type": "nvme", "protocol": "NVMe"},
                  "smart_status": {"passed": false, "nvme": {"value": 4}}
                }
                @@exit 12
                """, 0, List.of("nvme0n1 not_known no_log")),
            Arguments.of("smart: an NVMe asked for its log while asleep is not known as asleep",
                StorageHealthSources.SMART, "disk nvme0n1\n== nvme0n1\n@@parts\n{\"smartctl\": {\"exit_status\": 2,"
                    + " \"messages\": [{\"string\": \"Device is in STANDBY mode, exit(2)\", \"severity\":"
                    + " \"information\"}]}}\n@@exit 2\n", 0, List.of("nvme0n1 not_known asleep")),
            Arguments.of("smart: asleep, an unknown USB bridge, a drive that cannot be opened and no verdict",
                StorageHealthSources.SMART, """
                disk sda
                disk sdb
                disk sdc
                disk sdd
                == sda
                smartctl 7.4 2023-08-01 r5530 [x86_64-linux-6.8.12-4-pve] (local build)
                Copyright (C) 2002-23, Bruce Allen, Christian Franke, www.smartmontools.org

                Device is in STANDBY mode, exit(2)
                @@exit 2
                == sdb
                /dev/sdb: Unknown USB bridge [0x152d:0x0578 (0x214)]
                Please specify device type with the -d option.

                Use smartctl -h to get a usage summary

                @@exit 1
                == sdc
                Smartctl open device: /dev/sdc failed: No such device
                @@exit 2
                == sdd
                === START OF READ SMART DATA SECTION ===
                SMART support is: Unavailable - device lacks SMART capability.
                @@exit 4
                """, 0, List.of("sda not_known asleep", "sdb not_known not_run", "sdc not_known no_open",
                    "sdd not_known no_verdict")),
            Arguments.of("smart: without smartctl, as read on Daystrom, every drive is not known", StorageHealthSources.SMART,
                SDA_UNJUDGED, 0, List.of("sda not_known tool_missing(smartctl)")),
            Arguments.of("smart: without the helper every drive is not known", StorageHealthSources.SMART,
                "disk sda\n" + PrivilegedHelper.MISSING + "\n", 1, List.of("sda not_known helper")),
            Arguments.of("smart: with a helper too old every drive is not known", StorageHealthSources.SMART,
                "disk sda\n" + PrivilegedHelper.TOO_OLD + "\n", 1, List.of("sda not_known helper")),
            Arguments.of("smart: a helper sudo refuses leaves every drive not known", StorageHealthSources.SMART,
                "disk sda\nsudo: a password is required\n", 1, List.of("sda not_known denied")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("recorded")
    void whatAToolPrintsReadsAsDevices(String row, StorageHealthSource source, String printed, int status,
                                       List<String> answer) {
        assertThat(described(source.answer(printed, status))).as(row).containsExactlyElementsOf(answer);
    }

    /** Each row: how a host is reached, and whether its storage is read through a shell on its own machine. */
    static Stream<Arguments> reached() {
        return Stream.of(
            Arguments.of("local, its daemon's socket on this machine", "local-socket", HostModel.MODE_LOCAL, null,
                null, true),
            Arguments.of("an ssh lane to the machine itself", "ssh-lane", HostModel.MODE_SSH, "root@10.0.0.9", null,
                true),
            Arguments.of("Incus over https on another machine, no ssh lane", "incus-elsewhere", HostModel.MODE_LOCAL,
                null, "https://10.0.0.9:8443", false),
            Arguments.of("the controller's own row with its Incus over https", HostModel.LOCAL_HOST_NAME,
                HostModel.MODE_LOCAL, null, "https://127.0.0.1:8443", true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("reached")
    void aHostsStorageIsReadOnlyThroughItsOwnMachinesShell(String row, String name, String mode, String sshTarget,
                                                           String incusUrl, boolean measurable) {
        Row host = Models.get(HostModel.class).createEmptyRow();
        host.set(HostModel.NAME, name);
        host.set(HostModel.MODE, mode);
        host.set(HostModel.SSH_TARGET, sshTarget);
        if (incusUrl != null) {
            host.set(HostModel.RUNTIME, HostModel.RUNTIME_INCUS);
            host.set(HostModel.INCUS_URL, incusUrl);
        }
        assertThat(HostMemory.measurable(host)).as(row).isEqualTo(measurable);
    }

    @Test
    void storageTroubleIsShownWhileItLastsAndMailedOnceEachWay() {
        Db.run(APP.database(), () -> {
            FakeTransport.install();
            FakeTransport.reset();
            Notifications.install(new NotificationDispatcher(Map.of(DeliveryChannel.MAIL,
                List.of(TransportTypes.create("fake://ok", DsnOrigin.OPERATOR))), 1, true));
            NotificationChannelModel channels = Models.get(NotificationChannelModel.class);
            HostModel hosts = Models.get(HostModel.class);
            Row channel = channels.createEmptyRow();
            Row host = hosts.createEmptyRow();
            try {
                channel.set(NotificationChannelModel.NAME, "storage-mail");
                channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_MAIL);
                channel.set(NotificationChannelModel.ADDRESS, ADDRESS);
                channel.set(NotificationChannelModel.LOCALE, "nl");
                channels.save(channel);
                host.set(HostModel.NAME, HOST);
                host.set(HostModel.MODE, HostModel.MODE_SSH);
                hosts.save(host);
                int id = host.get(HostModel.ID);
                String unjudged = "Drive sda: Not known: smartctl is not installed on this server";

                // 1. A first heartbeat with a healthy pool and a drive nobody can judge: no mail, no item, and the
                //    page names both, the drive with why it is not known.
                heartbeat(zfs(TANK_HEALTHY, 0), smart(SDA_UNJUDGED));
                assertThat(mails()).as("step 1: nothing is in trouble, nothing is mailed").isEmpty();
                assertThat(items()).as("step 1: nothing on the dashboard").isEmpty();
                assertThat(rows(id)).as("step 1: the page reads every device")
                    .containsExactly("ZFS pool tank: Healthy", unjudged);

                // 2. The pool degrades, read by a sweep and an operator's Check again at once: both read "healthy"
                //    before, one write wins, one mail in the channel's language; the heartbeat that records it sends
                //    none more, and the dashboard item leads to the host.
                HostStorage.Read degraded = read(zfs(TANK_DEGRADED, 0), smart(SDA_UNJUDGED));
                Row stored = hosts.findById(id);
                HostStorage.Reading before = HostStorage.storedOf(stored);
                List<StorageDevice> devices = HostStorage.merged(before, degraded);
                HostAlerts.Latches sweep = HostAlerts.of(stored);
                HostAlerts.Latches checkAgain = HostAlerts.of(stored);
                HostStorage.alertChanges(sweep, stored, degraded, before, devices);
                HostStorage.alertChanges(checkAgain, stored, degraded, before, devices);
                HostProbe.recordSuccess(HOST, null, ROOMY, null, degraded);
                assertThat(mails()).as("step 2: one mail between two writers, in Dutch, saying what and where")
                    .containsExactly(ADDRESS + " | ZFS-pool tank op " + HOST + ": Aangetast | Aangetast, 3 fouten"
                        + " geteld" + OPEN);
                assertThat(items()).as("step 2: a warning that opens the host")
                    .containsExactly("warning ZFS pool tank on " + HOST + " needs attention | Degraded, 3 errors"
                        + " counted -> /admin/hosts/" + id + "/open");
                assertThat(rows(id)).as("step 2: the page row says it too")
                    .containsExactly("ZFS pool tank: Degraded, 3 errors counted", unjudged);

                // 3. zpool hangs past its timeout: the other sources are read, the pool keeps its trouble with when
                //    it was read, and ZFS as a whole is degraded, mailed once.
                FakeTransport.reset();
                heartbeat(zfs("", 124), smart(SDA_UNJUDGED));
                assertThat(mails()).as("step 3: a hung pool tool is trouble of its own")
                    .containsExactly(ADDRESS + " | ZFS-pool op " + HOST + ": Aangetast | Aangetast: het antwoordde"
                        + " niet binnen 8 seconden" + OPEN);
                List<String> silent = rows(id);
                assertThat(silent).as("step 3: three rows, the drive still read").hasSize(3).endsWith(unjudged);
                assertThat(silent.get(0)).as("step 3: ZFS as a whole")
                    .isEqualTo("ZFS pool: Degraded: it did not answer within 8 seconds");
                assertThat(silent.get(1)).as("step 3: the pool held in its trouble, with when it was read")
                    .startsWith("ZFS pool tank: Degraded, 3 errors counted, as last read ")
                    .endsWith("; not read now: it did not answer within 8 seconds");

                // 4. zpool answers again, the pool still degraded: one mail that ZFS answers, none for the pool.
                FakeTransport.reset();
                heartbeat(zfs(TANK_DEGRADED, 0), smart(SDA_UNJUDGED));
                assertThat(mails()).as("step 4: ZFS answers again, the pool's state unchanged")
                    .containsExactly(ADDRESS + " | ZFS-pool op " + HOST + " antwoordt weer | ZFS-pool op " + HOST
                        + " beantwoordt zijn uitlezingen weer; de toestand van elk apparaat staat op de pagina van de"
                        + " server" + OPEN);
                assertThat(rows(id)).as("step 4: the pool read now")
                    .containsExactly("ZFS pool tank: Degraded, 3 errors counted", unjudged);

                // 5. Degraded, not known, degraded: not known is no judgement, so no second mail, and the pool is
                //    held in its trouble meanwhile.
                FakeTransport.reset();
                heartbeat(zfs("missing zpool\n", 0), smart(SDA_UNJUDGED));
                assertThat(rows(id).get(0)).as("step 5: held while zpool is missing")
                    .startsWith("ZFS pool tank: Degraded, 3 errors counted, as last read ")
                    .endsWith("; not read now: zpool is not installed on this server");
                heartbeat(zfs(TANK_DEGRADED, 0), smart(SDA_UNJUDGED));
                assertThat(mails()).as("step 5: no mail for not known, nor for degraded again").isEmpty();

                // 6. Healthy again: one mail saying so, and the item is gone.
                heartbeat(zfs(TANK_HEALTHY, 0), smart(SDA_UNJUDGED));
                assertThat(mails()).as("step 6: one mail when it clears")
                    .containsExactly(ADDRESS + " | ZFS-pool tank op " + HOST + " is weer gezond | Gezond" + OPEN);
                assertThat(items()).as("step 6: the dashboard is quiet again").isEmpty();

                // 7. A drive fails, falls asleep (not woken, so it keeps its last judgement), cannot be opened, then
                //    passes: failing, not known, healthy sends the recovery.
                FakeTransport.reset();
                heartbeat(zfs(TANK_HEALTHY, 0), smart(drive("SMART overall-health self-assessment test result:"
                    + " FAILED!", 8)));
                assertThat(items()).as("step 7: an error that opens the host")
                    .containsExactly("error Drive sda on " + HOST + " needs attention | Failing -> /admin/hosts/" + id
                        + "/open");
                heartbeat(zfs(TANK_HEALTHY, 0), smart(drive("Device is in STANDBY mode, exit(2)", 2)));
                assertThat(rows(id).get(1)).as("step 7: asleep, it keeps its judgement")
                    .startsWith("Drive sda: Failing, as last read ")
                    .endsWith("; not read now: the drive is asleep and is not woken to be asked");
                assertThat(items()).as("step 7: and its item").hasSize(1);
                heartbeat(zfs(TANK_HEALTHY, 0), smart(drive("Smartctl open device: /dev/sda failed: No such device",
                    2)));
                heartbeat(zfs(TANK_HEALTHY, 0), smart(drive("SMART overall-health self-assessment test result:"
                    + " PASSED", 0)));
                assertThat(mails()).as("step 7: failing once, healthy again once")
                    .containsExactly(ADDRESS + " | Schijf sda op " + HOST + ": Faalt | Faalt" + OPEN,
                        ADDRESS + " | Schijf sda op " + HOST + " is weer gezond | Gezond" + OPEN);

                // 8. The helper is too old for the SMART read: the drive is not known and why, and the heartbeat
                //    goes on and records the rest.
                FakeTransport.reset();
                heartbeat(zfs(TANK_HEALTHY, 0), smart("disk sda\n" + PrivilegedHelper.TOO_OLD + "\n", 1));
                List<String> tooOld = rows(id);
                assertThat(tooOld).as("step 8: the pool read, the drive not").hasSize(2)
                    .startsWith("ZFS pool tank: Healthy");
                assertThat(tooOld.get(1)).as("step 8: why, and when it was last read")
                    .startsWith("Drive sda: Not known: the privileged helper on this server is missing or too old to"
                        + " read it; last read ");
                assertThat((Object) hosts.findById(id).get(HostModel.LAST_ERROR_KIND)).as("step 8: it answered")
                    .isNull();

                // 9. A read cut off before its end records nothing: the stored devices stand.
                HostStorage.Read cut = HostStorage.read(shell(output(false, zfs(TANK_DEGRADED, 0))));
                assertThat(cut).as("step 9: no end, no read").isNull();
                HostProbe.recordSuccess(HOST, null, ROOMY, null, cut);
                assertThat(rows(id)).as("step 9: the stored devices stand").isEqualTo(tooOld);
                assertThat(mails()).as("step 9: nothing mailed").isEmpty();

                // 10. zpool answers without the pool: one mail that it is no longer reported, its row leaves, and
                //     the next heartbeat says nothing more.
                heartbeat(zfs("no pools available\n", 0), smart(drive("SMART Health Status: OK", 0)));
                heartbeat(zfs("no pools available\n", 0), smart(drive("SMART Health Status: OK", 0)));
                assertThat(mails()).as("step 10: one mail, no recovery")
                    .containsExactly(ADDRESS + " | ZFS-pool tank op " + HOST + " wordt niet meer gemeld | De"
                        + " uitlezing van ZFS-pool op " + HOST + " antwoordde zonder: het werd ontkoppeld, verwijderd"
                        + " of uitgetrokken, of is niet meer aangekoppeld" + OPEN);
                assertThat(rows(id)).as("step 10: its row is gone").containsExactly("Drive sda: Healthy");

                // 11. A worn NVMe read by a helper 7 is judged by smartctl's FAILED, latched failing and mailed, as
                //     today. The first reading of its health log (helper 8) judges it healthy: spare above its
                //     threshold, wear 104% and one media error said as quiet facts. Its latch moves to healthy with
                //     no mail (no recovery from a trouble that was never its own) and no item.
                FakeTransport.reset();
                heartbeat(zfs("no pools available\n", 0), smart(sdaAnd("== nvme0n1\n=== START OF SMART DATA SECTION"
                    + " ===\nSMART overall-health self-assessment test result: FAILED!\n- NVM subsystem reliability"
                    + " has been degraded\n@@exit 8\n")));
                assertThat(mails()).as("step 11: by the word, failing and mailed, as a helper 7 judges it")
                    .containsExactly(ADDRESS + " | Schijf nvme0n1 op " + HOST + ": Faalt | Faalt" + OPEN);
                FakeTransport.reset();
                heartbeat(zfs("no pools available\n", 0), smart(sdaAnd(nvme(0x04, 100, 10, 104, 1))));
                assertThat(mails()).as("step 11: rejudged by its log, no mail").isEmpty();
                assertThat(items()).as("step 11: no item").isEmpty();
                assertThat(rows(id)).as("step 11: the facts in the row")
                    .containsExactly("Drive sda: Healthy", "Drive nvme0n1: Healthy, 1 error counted. Spare 100%,"
                        + " alert at 10%. Wear 104%");
                List<Row> latch = Models.get(HostAlertLatchModel.class).find().noCache()
                    .where(HostAlertLatchModel.SERVER_ID.eq(id))
                    .and(HostAlertLatchModel.SUBJECT.eq(StorageHealthSources.SMART.id() + "/nvme0n1")).all();
                assertThat(latch).as("step 11: one latch for the drive").hasSize(1);
                assertThat((Object) latch.get(0).get(HostAlertLatchModel.JUDGED)).as("step 11: it says healthy")
                    .isEqualTo("healthy");

                // 12. Its media errors grow from 1 to 3: failing, one mail and an item saying how many are new.
                heartbeat(zfs("no pools available\n", 0), smart(sdaAnd(nvme(0x04, 100, 10, 104, 3))));
                String grown = "Failing, 3 errors counted, 2 more than when first read. Spare 100%, alert at 10%."
                    + " Wear 104%";
                assertThat(items()).as("step 12: an error item with the facts")
                    .containsExactly("error Drive nvme0n1 on " + HOST + " needs attention | " + grown
                        + " -> /admin/hosts/" + id + "/open");
                List<String> grownMails = mails();
                assertThat(grownMails).as("step 12: one mail").hasSize(1);
                assertThat(grownMails.get(0)).as("step 12: saying how many are new")
                    .startsWith(ADDRESS + " | Schijf nvme0n1 op " + HOST + ": Faalt | Faalt, 3 fouten geteld, 2 meer"
                        + " dan bij de eerste meting. Reserve 100");

                // 13. The count stands at 3: it stays failing (the errors it was accepted at are 1), nothing mailed.
                FakeTransport.reset();
                heartbeat(zfs("no pools available\n", 0), smart(sdaAnd(nvme(0x04, 100, 10, 104, 3))));
                assertThat(mails()).as("step 13: nothing more mailed").isEmpty();
                assertThat(rows(id)).as("step 13: still failing").containsExactly("Drive sda: Healthy",
                    "Drive nvme0n1: " + grown);

                // 14. The count falls to 0 (another drive in its slot): healthy, accepted at 0, and this recovery,
                //     judged by the log both ways, is mailed.
                heartbeat(zfs("no pools available\n", 0), smart(sdaAnd(nvme(0, 100, 10, 0, 0))));
                List<String> recovered = mails();
                assertThat(recovered).as("step 14: one recovery mail").hasSize(1);
                assertThat(recovered.get(0)).as("step 14: with the facts")
                    .startsWith(ADDRESS + " | Schijf nvme0n1 op " + HOST + " is weer gezond | Gezond. Reserve 100");
                assertThat(rows(id)).as("step 14: healthy again").containsExactly("Drive sda: Healthy",
                    "Drive nvme0n1: Healthy. Spare 100%, alert at 10%. Wear 0%");

                // 15. A reading that grew old keeps its trouble, with when it was read, and claims no health; a
                //     read-only NVMe that is also hot says both.
                List<String> stale = new ArrayList<>();
                for (WidgetFact fact : HostOverviewState.storageFacts(new HostStorage.Reading(List.of(
                        StorageDevice.judged(StorageHealthSources.ZFS.id(), "tank", StorageHealth.HEALTHY, 0L, null),
                        StorageDevice.judged(StorageHealthSources.SMART.id(), "sdb", StorageHealth.FAILING, null,
                            null),
                        StorageDevice.ofLog(StorageHealthSources.SMART.id(), "nvme1n1", 0,
                            new StorageDevice.HealthLog(100, 10, 5, 0x0A, 0))), Instant.parse("2026-12-01T10:00:00Z"),
                        false), ENGLISH,
                        Zenit.getMessageResolver())) {
                    stale.add(fact.label() + ": " + fact.value());
                }
                assertThat(stale.get(0)).as("step 15: no health from an old reading")
                    .startsWith("ZFS pool tank: Not known: no newer reading; last read ");
                assertThat(stale.get(1)).as("step 15: the trouble stays")
                    .startsWith("Drive sdb: Failing, as last read ").endsWith("; not read now: no newer reading");
                assertThat(stale.get(2)).as("step 15: a read-only, hot NVMe in words")
                    .startsWith("Drive nvme1n1: Failing. Spare 100%, alert at 10%. Wear 5%. The drive made itself"
                        + " read-only. Temperature above its warning threshold, as last read ");

                // 16. The disk passes the full threshold: one mail, again none while it stays, one more when it turns
                //     critical, and one when it has room again.
                FakeTransport.reset();
                HostProbe.recordSuccess(HOST, null, new DiskSpace(100 * GIB, 12 * GIB), null, null);
                HostProbe.recordSuccess(HOST, null, new DiskSpace(100 * GIB, 11 * GIB), null, null);
                HostProbe.recordSuccess(HOST, null, new DiskSpace(100 * GIB, 3 * GIB), null, null);
                HostProbe.recordSuccess(HOST, null, ROOMY, null, null);
                List<String> subjects = new ArrayList<>();
                for (OutgoingMessage sent : FakeTransport.sent()) {
                    subjects.add(sent.messageAs(MailEnvelope.class).getSubject());
                }
                assertThat(subjects).as("step 16: full, critical, roomy: three mails").hasSize(3);
                assertThat(subjects.get(0)).as("step 16: full").startsWith("De schijf van " + HOST + " is voor 88");
                assertThat(subjects.get(1)).as("step 16: critical").startsWith("De schijf van " + HOST + " is voor 97");
                assertThat(subjects.get(2)).as("step 16: room again").isEqualTo("De schijf van " + HOST
                    + " heeft weer ruimte");

                // 17. The server's removal takes its latches with it.
                HardDeletes.row(hosts, host);
                assertThat(Models.get(HostAlertLatchModel.class).find().noCache()
                    .where(HostAlertLatchModel.SERVER_ID.eq(id)).all()).as("step 17: no latch outlives its server")
                    .isEmpty();
            } finally {
                Notifications.install(null);
                FakeTransport.reset();
                if (channel.get(NotificationChannelModel.ID) != null) {
                    HardDeletes.row(channels, channel);
                }
                if (host.get(HostModel.ID) != null) {
                    HardDeletes.row(hosts, host);
                }
            }
        });
    }

    /** What one source's lines printed, and their exit status. */
    private record Part(StorageHealthSource source, String printed, int status) {
    }

    private static Part zfs(String printed, int status) {
        return new Part(StorageHealthSources.ZFS, printed, status);
    }

    private static Part smart(String printed) {
        return smart(printed, 0);
    }

    private static Part smart(String printed, int status) {
        return new Part(StorageHealthSources.SMART, printed, status);
    }

    /** @return what the SMART lines print for drive sda: its answer, then smartctl's exit status */
    private static String drive(String answer, int exit) {
        return "disk sda\n== sda\n" + answer + "\n@@exit " + exit + "\n";
    }

    /** @return what the SMART lines print for drive sda, healthy, and then nvme0n1 as {@code nvmeAnswer} says */
    private static String sdaAnd(String nvmeAnswer) {
        return "disk sda\ndisk nvme0n1\n== sda\nSMART Health Status: OK\n@@exit 0\n" + nvmeAnswer;
    }

    /**
     * @return what the SMART lines of a helper 8 print for nvme0n1: the parts marker, smartctl 7.4's
     *         {@code -H -A -j} answer composed in its documented JSON (smartmontools nvmeprint.cpp), and its exit
     *         status, bit 3 for any warning bit as smartctl sets it
     */
    private static String nvme(int warning, int spare, int threshold, int used, long errors) {
        int exit = warning != 0 ? 8 : 0;
        return "== nvme0n1\n@@parts\n" + """
            {
              "json_format_version": [1, 0],
              "smartctl": {"version": [7, 4], "exit_status": %d},
              "device": {"name": "/dev/nvme0n1", "info_name": "/dev/nvme0n1", "type": "nvme", "protocol": "NVMe"},
              "smart_status": {"passed": %s, "nvme": {"value": %d}},
              "nvme_smart_health_information_log": {
                "critical_warning": %d,
                "temperature": 41,
                "available_spare": %d,
                "available_spare_threshold": %d,
                "percentage_used": %d,
                "data_units_read": 812345678,
                "data_units_written": 923456789,
                "media_errors": %d,
                "num_err_log_entries": 12
              }
            }
            """.formatted(exit, warning == 0, warning, warning, spare, threshold, used, errors) + "@@exit " + exit
            + "\n";
    }

    /** @return the whole read's output: every source's part (an absent one printing nothing), and its end */
    private static String output(boolean ended, Part... parts) {
        StringBuilder out = new StringBuilder();
        for (StorageHealthSource source : StorageHealthSources.REGISTRY) {
            Part part = Stream.of(parts).filter(each -> each.source() == source).findFirst()
                .orElse(new Part(source, "", 0));
            out.append(HostStorage.MARK).append(source.id()).append('\n').append(part.printed()).append('\n')
                .append(HostStorage.STATUS).append(part.status()).append('\n');
        }
        if (ended) {
            out.append(HostStorage.MARK).append(HostStorage.END).append('\n');
        }
        return out.toString();
    }

    /** @return a shell that answers every script with {@code output} */
    private static HostShell shell(String output) {
        return (script, timeoutSeconds) -> new HostShell.Result(0, output);
    }

    private static HostStorage.Read read(Part... parts) {
        return HostStorage.read(shell(output(true, parts)));
    }

    /** One heartbeat of the journey's host, its disk roomy and its storage read as {@code parts} print. */
    private static void heartbeat(Part... parts) {
        HostProbe.recordSuccess(HOST, null, ROOMY, null, read(parts));
    }

    /** @return every mail the outbox sent, as "address | subject | text" */
    private static List<String> mails() {
        List<String> mails = new ArrayList<>();
        for (OutgoingMessage sent : FakeTransport.sent()) {
            MailEnvelope mail = sent.messageAs(MailEnvelope.class);
            mails.add(sent.route() + " | " + mail.getSubject() + " | " + mail.getTextBody());
        }
        return mails;
    }

    /** @return the storage items on the dashboard about the journey's host, as "severity title | detail -> target" */
    private static List<String> items() {
        List<AttentionItem> items = new ArrayList<>();
        HostAttention.storageInTrouble(items);
        List<String> words = new ArrayList<>();
        for (AttentionItem item : items) {
            String title = item.title().resolve(ENGLISH, Zenit.getMessageResolver());
            if (title.contains(" on " + HOST + " ")) {
                words.add(item.severity().key() + " " + title + " | "
                    + (item.detail() == null ? "" : item.detail().resolve(ENGLISH, Zenit.getMessageResolver()))
                    + (item.target() == null ? "" : " -> " + item.target().toUrl()));
            }
        }
        return words;
    }

    /** @return the host page's storage rows, as "label: value" */
    private static List<String> rows(int id) {
        List<String> rows = new ArrayList<>();
        for (WidgetFact fact : HostOverviewState.storageFacts(
                HostStorage.storedOf(Models.get(HostModel.class).findById(id)), ENGLISH, Zenit.getMessageResolver())) {
            rows.add(fact.label() + ": " + fact.value());
        }
        return rows;
    }

    /** @return the answer as one line per device, "name state [errors=N] [scrubbed=instant] [reason(tool)]" */
    private static List<String> described(StorageHealthSource.Answer answer) {
        if (!answer.answered()) {
            return List.of("unread " + answer.reason().token() + (answer.tool() == null ? ""
                : "(" + answer.tool() + ")"));
        }
        List<String> devices = new ArrayList<>();
        for (StorageDevice device : answer.devices()) {
            StringBuilder words = new StringBuilder(device.name() == null ? "-" : device.name())
                .append(' ').append(device.state().token());
            if (device.errors() != null) {
                words.append(" errors=").append(device.errors());
            }
            if (device.scrubbedAt() != null) {
                words.append(" scrubbed=").append(device.scrubbedAt());
            }
            if (device.reason() != null) {
                words.append(' ').append(device.reason().token());
                if (device.tool() != null) {
                    words.append('(').append(device.tool()).append(')');
                }
            }
            devices.add(words.toString());
        }
        return devices;
    }
}
