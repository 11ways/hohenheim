package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.AttentionItem;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.host.DriveView;
import be.elevenways.hohenheim.host.DrivesView;
import be.elevenways.hohenheim.model.HostAlertLatchModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.host.*;
import be.elevenways.hohenheim.test.AlertMails;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasources;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.delivery.DeliveryChannel;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import be.elevenways.zenit.delivery.server.transport.DsnOrigin;
import be.elevenways.zenit.delivery.server.transport.OutgoingMessage;
import be.elevenways.zenit.delivery.server.transport.TransportTypes;
import be.elevenways.zenit.delivery.test.support.FakeTransport;
import be.elevenways.zenit.notifications.server.NotificationDispatcher;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.zenit.widget.common.data.WidgetFact;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * of a real machine, and the temperature rows marked "recorded from" carry the fields and values of smartctl answers
 * of real drives (a Samsung SSD 860 EVO, smartctl 7.0 {@code -x -j}, in scrutiny's test data; a WD181KRYZ and a
 * FireCuda 530, smartctl 7.3 {@code --all --json}, in netdata's), cut to what the read takes. The rows marked "read
 * on a home server" are composed: their temperatures and limits are real ({@code smartctl -l scttemp} of an IronWolf
 * ST8000VN0022 and an Exos ST20000NM007D, 2026-12-16), the JSON around them is where smartmontools' ataprint.cpp
 * writes those values. StorageHealthLiveTest proves the read itself against a real machine; no drive a test server
 * has reports a temperature (Daystrom's is a virtual disk without smartctl), so no temperature is proven live.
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

    private static final String DRIVES = "drive-journey";

    /** {@code /proc/mdstat} with one part of Hohenheim's pool tank and a mirror of its own (kernel md, md(4)). */
    private static final String MD_TANK = """
        Personalities : [raid1] [raid6] [raid5] [raid4]
        md127 : active raid6 sdd1[3] sdg1[2] sdf1[1] sde1[0]
              268300288 blocks super 1.2 level 6, 512k chunk, algorithm 2 [4/4] [UUUU]

        md0 : active raid1 sdi1[1] sdh1[0]
              1046528 blocks super 1.2 [2/2] [UU]

        unused devices: <none>
        """;

    private static final Part MD_PART = new Part(StorageHealthSources.MD, MD_TANK + "@@md hoh-tank-p1 ../md127\n", 0);

    private static final Part MD_PART_DEGRADED = new Part(StorageHealthSources.MD,
        MD_TANK.replace("[4/4] [UUUU]", "[4/3] [UUU_]") + "@@md hoh-tank-p1 ../md127\n", 0);

    /** A Samsung SSD 860 EVO's {@code smartctl -x -j} answer (smartctl 7.0), recorded, cut to what the read takes. */
    private static final String SAMSUNG_860 = """
        {
          "json_format_version": [1, 0],
          "smartctl": {"version": [7, 0], "exit_status": 0},
          "device": {"name": "/dev/sda", "info_name": "/dev/sda [SAT]", "type": "sat", "protocol": "ATA"},
          "model_name": "Samsung SSD 860 EVO 500GB",
          "user_capacity": {"blocks": 976773168, "bytes": 500107862016},
          "smart_status": {"passed": true},
          "ata_smart_attributes": {"revision": 1, "table": [
            {"id": 5, "name": "Reallocated_Sector_Ct", "value": 100, "worst": 100, "thresh": 10,
              "raw": {"value": 0, "string": "0"}},
            {"id": 187, "name": "Uncorrectable_Error_Cnt", "value": 100, "worst": 100, "thresh": 0,
              "raw": {"value": 0, "string": "0"}},
            {"id": 190, "name": "Airflow_Temperature_Cel", "value": 64, "worst": 43, "thresh": 0,
              "raw": {"value": 36, "string": "36"}}
          ]},
          "temperature": {"current": 36, "power_cycle_min": 28, "power_cycle_max": 57, "lifetime_min": 24,
            "lifetime_max": 57, "op_limit_max": 70, "op_limit_min": 0, "limit_min": 0, "limit_max": 70},
          "ata_sct_status": {"format_version": 3, "sct_version": 256,
            "temperature": {"current": 36, "power_cycle_min": 28, "power_cycle_max": 57, "lifetime_min": 24,
              "lifetime_max": 57, "op_limit_max": 70, "under_limit_count": 0, "over_limit_count": 0}},
          "ata_sct_temperature_history": {"version": 2, "sampling_period_minutes": 1, "logging_interval_minutes": 10,
            "temperature": {"op_limit_min": 0, "op_limit_max": 70, "limit_min": 0, "limit_max": 70}, "size": 128}
        }""";

    /** A WD181KRYZ's {@code smartctl --all --json} answer (smartctl 7.3), recorded, cut to what the read takes. */
    private static final String WD_181 = """
        {
          "json_format_version": [1, 0],
          "smartctl": {"version": [7, 3], "exit_status": 0},
          "device": {"name": "/dev/sda", "info_name": "/dev/sda [SAT]", "type": "sat", "protocol": "ATA"},
          "model_name": "WDC WD181KRYZ-01AGBB0",
          "user_capacity": {"blocks": 35156656128, "bytes": 18000207937536},
          "smart_status": {"passed": true},
          "ata_smart_attributes": {"revision": 16, "table": [
            {"id": 5, "name": "Reallocated_Sector_Ct", "value": 100, "worst": 100, "thresh": 1,
              "raw": {"value": 0, "string": "0"}},
            {"id": 194, "name": "Temperature_Celsius", "value": 43, "worst": 43, "thresh": 0,
              "raw": {"value": 240519741489, "string": "49 (Min/Max 24/56)"}},
            {"id": 197, "name": "Current_Pending_Sector", "value": 100, "worst": 100, "thresh": 0,
              "raw": {"value": 0, "string": "0"}},
            {"id": 198, "name": "Offline_Uncorrectable", "value": 100, "worst": 100, "thresh": 0,
              "raw": {"value": 0, "string": "0"}}
          ]},
          "temperature": {"current": 49}
        }""";

    /** A Seagate FireCuda 530's {@code smartctl --all --json} answer (smartctl 7.3), recorded, cut. */
    private static final String FIRECUDA = """
        {
          "json_format_version": [1, 0],
          "smartctl": {"version": [7, 3], "exit_status": 0},
          "device": {"name": "/dev/nvme0", "info_name": "/dev/nvme0", "type": "nvme", "protocol": "NVMe"},
          "model_name": "Seagate FireCuda 530 ZP4000GM30023",
          "smart_status": {"passed": true, "nvme": {"value": 0}},
          "nvme_smart_health_information_log": {"critical_warning": 0, "temperature": 39, "available_spare": 100,
            "available_spare_threshold": 5, "percentage_used": 0, "data_units_read": 52, "data_units_written": 0,
            "power_on_hours": 3113, "media_errors": 0, "num_err_log_entries": 4, "warning_temp_time": 0,
            "critical_comp_time": 0},
          "temperature": {"current": 39}
        }""";

    /**
     * An IronWolf ST8000VN0022 as read on a home server: its SCT temperature history says "Min/Max recommended
     * Temperature: 10/25" (op_limit) and "Min/Max Temperature Limit: 0/70" (limit), lifetime max 70, 69 now.
     */
    private static final String IRONWOLF = """
        {
          "json_format_version": [1, 0],
          "smartctl": {"version": [7, 4], "exit_status": 0},
          "device": {"name": "/dev/sdb", "info_name": "/dev/sdb [SAT]", "type": "sat", "protocol": "ATA"},
          "model_name": "ST8000VN0022",
          "smart_status": {"passed": true},
          "ata_smart_attributes": {"revision": 10, "table": []},
          "temperature": {"current": 69, "lifetime_max": 70, "op_limit_min": 10, "op_limit_max": 25, "limit_min": 0,
            "limit_max": 70},
          "ata_sct_status": {"format_version": 3, "temperature": {"current": 69, "lifetime_max": 70}},
          "ata_sct_temperature_history": {"version": 2,
            "temperature": {"op_limit_min": 10, "op_limit_max": 25, "limit_min": 0, "limit_max": 70}}
        }""";

    /**
     * An Exos ST20000NM007D as read on a home server: "Min/Max recommended Temperature: 10/40", "Min/Max Temperature
     * Limit: 5/60", lifetime max 65, 59 now.
     */
    private static final String EXOS = IRONWOLF.replace("ST8000VN0022", "ST20000NM007D")
        .replace("\"current\": 69", "\"current\": 59").replace("\"lifetime_max\": 70", "\"lifetime_max\": 65")
        .replace("\"op_limit_max\": 25", "\"op_limit_max\": 40").replace("\"limit_min\": 0", "\"limit_min\": 5")
        .replace("\"limit_max\": 70", "\"limit_max\": 60");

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
                "disk sda\nsudo: a password is required\n", 1, List.of("sda not_known denied")),
            Arguments.of("smart: a drive is named by its serial from lsblk's pairs (util-linux lsblk -P), else its WWN,"
                    + " else its kernel name", StorageHealthSources.SMART, listing("sda=WD-AAA", "sdb=", "sdc=")
                    .replace("NAME=\"sdb\" TYPE=\"disk\" SERIAL=\"\" WWN=\"\"",
                        "NAME=\"sdb\" TYPE=\"disk\" SERIAL=\"\" WWN=\"0x50014ee2b1c2d3e4\"")
                    + word("sda", true) + word("sdb", true) + word("sdc", false), 0,
                List.of("WD-AAA healthy", "wwn:0x50014ee2b1c2d3e4 healthy", "sdc failing")),
            Arguments.of("smart: an ATA drive by its counters (smartctl 7.4 -i -A -l selftest -j): counters standing"
                    + " above zero are watch", StorageHealthSources.SMART,
                listing("sdb=WD-CCC") + ata("sdb", 3, 0, null, null), 0, List.of("WD-CCC watch")),
            Arguments.of("smart: an ATA drive whose newest long self-test failed is replace soon",
                StorageHealthSources.SMART, listing("sdb=WD-CCC") + ata("sdb", 0, 0, false, null), 0,
                List.of("WD-CCC replace_soon")),
            Arguments.of("smart: an ATA drive clean, a short self-test passed and a long one running, is healthy",
                StorageHealthSources.SMART, listing("sdb=WD-CCC") + ata("sdb", 0, 0, true, 90), 0,
                List.of("WD-CCC healthy")),
            Arguments.of("smart: an ATA drive whose own verdict failed is failing whatever its counters",
                StorageHealthSources.SMART, listing("sdb=WD-CCC") + ata("sdb", 0, 0, null, null)
                    .replace("\"passed\": true}", "\"passed\": false}").replace("@@exit 0", "@@exit 8"), 0,
                List.of("WD-CCC failing")),
            Arguments.of("smart: a Seagate packs three counts in attribute 188 (0x100010001) and two in 197 (0x70000):"
                    + " one timeout and no sector waiting now", StorageHealthSources.SMART, listing("sdb=ZVT-1")
                    + seagate("sdb", 4295032833L), 0, List.of("ZVT-1 watch 188=1 197=0")),
            Arguments.of("smart: the same number from a maker whose packing is not known is shown and judges nothing",
                StorageHealthSources.SMART, listing("sdb=WD-CCC") + seagate("sdb", 4295032833L)
                    .replace("ST16000NM001G-2KK103", "WDC WD80EFZZ-68BTXN0").replace("458752", "0"), 0,
                List.of("WD-CCC healthy 197=0 unclear 188=4295032833")),
            Arguments.of("smart: a drive's temperature and its own limit, recorded from a Samsung SSD 860 EVO: its SCT"
                    + " temperature history's limit states 70", StorageHealthSources.SMART,
                listing("sda=S3YZNB0K") + parts("sda", 0, SAMSUNG_860), 0, List.of("S3YZNB0K healthy temp=36/70")),
            Arguments.of("smart: a drive stating no limit, recorded from a WD181KRYZ (no SCT asked), is judged against"
                    + " the 60 degrees assumed; its attribute 194's raw word is never the temperature",
                StorageHealthSources.SMART, listing("sda=WD-181") + parts("sda", 0, WD_181), 0,
                List.of("WD-181 healthy temp=49/60 assumed")),
            Arguments.of("smart: a history stating no limit (0) and an SCT status's max_op_limit (an average"
                    + " temperature on some drives) are no limit; device statistics' Specified Maximum Operating"
                    + " Temperature is the limit", StorageHealthSources.SMART, listing("sda=ST-8")
                    + parts("sda", 4, """
                        {"smart_status": {"passed": true}, "ata_smart_attributes": {"table": []},
                          "temperature": {"current": 58, "op_limit_max": 0},
                          "ata_sct_status": {"temperature": {"current": 58, "op_limit_max": 45}},
                          "ata_sct_temperature_history": {"temperature": {"op_limit_max": 0, "limit_max": 0}},
                          "ata_device_statistics": {"pages": [{"number": 5, "name": "Temperature Statistics",
                            "table": [{"offset": 8, "name": "Current Temperature", "size": 1, "value": 58},
                              {"offset": 88, "name": "Specified Maximum Operating Temperature", "size": 1,
                                "value": 60}]}]}}"""),
                0, List.of("ST-8 healthy temp=58/60")),
            Arguments.of("smart: an IronWolf ST8000VN0022 read on a home server: its limit is the 70 it states, never"
                    + " the 25 it recommends", StorageHealthSources.SMART, listing("sdb=ZA-IRON")
                    + parts("sdb", 0, IRONWOLF), 0, List.of("ZA-IRON healthy temp=69/70")),
            Arguments.of("smart: an Exos ST20000NM007D read on a home server: its limit is the 60 it states, never"
                    + " the 40 it recommends", StorageHealthSources.SMART, listing("sdb=ZR-EXOS")
                    + parts("sdb", 0, EXOS), 0, List.of("ZR-EXOS healthy temp=59/60")),
            Arguments.of("smart: an NVMe's temperature, recorded from a FireCuda 530 (smartctl 7.3 states no limit):"
                    + " judged by its own warning, which is clear", StorageHealthSources.SMART,
                "disk nvme0n1\n" + parts("nvme0n1", 0, FIRECUDA), 0, List.of("nvme0n1 healthy errors=0 temp=39/-")),
            Arguments.of("smart: an NVMe whose warning says it is hot (smartctl's FAILED and exit bit 3 follow it),"
                    + " and a smartctl 7.5 stating its warning threshold: both at their limit, neither failing",
                StorageHealthSources.SMART, "disk nvme0n1\ndisk nvme1n1\n"
                    + parts("nvme0n1", 8, FIRECUDA.replace("\"critical_warning\": 0", "\"critical_warning\": 2")
                        .replace("\"passed\": true, \"nvme\": {\"value\": 0}",
                            "\"passed\": false, \"nvme\": {\"value\": 2}")
                        .replace("\"current\": 39", "\"current\": 81"))
                    + parts("nvme1n1", 0, FIRECUDA.replace("\"current\": 39", "\"current\": 72, \"op_limit_max\": 70,"
                        + " \"critical_limit_max\": 75")), 0,
                List.of("nvme0n1 healthy errors=0 temp=81/- warned", "nvme1n1 healthy errors=0 temp=72/70")),
            Arguments.of("md: an array is named by its /dev/md link, its kernel name only where it is",
                StorageHealthSources.MD, MD_TANK + "@@md hoh-tank-p1 ../md127\n", 0,
                List.of("hoh-tank-p1 healthy", "md0 healthy")));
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
        assertThat(HostReadings.measurable(host)).as(row).isEqualTo(measurable);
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
                MailEnvelope whole = FakeTransport.sent().getFirst().messageAs(MailEnvelope.class);
                assertThat(whole.getSubject()).as("step 2: as it leaves, the sending server first").isEqualTo(
                    LinkedServers.ownName() + ": ZFS-pool tank op " + HOST + ": Aangetast");
                assertThat(whole.getTextBody()).as("step 2: and named under the text, in the channel's language")
                    .isEqualTo("Aangetast, 3 fouten geteld" + OPEN + "\n\nVerstuurd door Hohenheim op "
                        + LinkedServers.ownName() + ".");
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
                    .startsWith("Drive sda: Not known, last read ")
                    .endsWith(": the privileged helper on this server is missing or too old to read it");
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
                    .startsWith("ZFS pool tank: Not known, last read ").endsWith(": no newer reading");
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
                    subjects.add(AlertMails.subject(sent.messageAs(MailEnvelope.class)));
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

    /**
     * A server's drives known by what they are: a drive named by its kernel name before keeps its state and its latch
     * under its serial, a renumbering moves nothing, a counter rising and a failed self-test alert once with their
     * words, a self-test is started one drive at a time and never on a drive of a degraded pool, a drive vanishing and
     * returning, the drive inventory on the page and in the tool's read, and their reads flat as drives grow.
     */
    @Test
    void aDriveKeepsItsStateAndItsAlertsByWhatItIs() {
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
                channel.set(NotificationChannelModel.NAME, "drive-mail");
                channel.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_MAIL);
                channel.set(NotificationChannelModel.ADDRESS, ADDRESS);
                channel.set(NotificationChannelModel.LOCALE, "nl");
                channels.save(channel);
                host.set(HostModel.NAME, DRIVES);
                host.set(HostModel.MODE, HostModel.MODE_SSH);
                hosts.save(host);
                int id = host.get(HostModel.ID);
                String open = ". Open de server " + DRIVES + " in Hohenheim om al zijn opslag te zien.";

                // 1. As the build before this one stored it: drive sda failing, named by its kernel name, latched.
                Row stored = hosts.findById(id);
                StorageDevice legacy = StorageDevice.judged(StorageHealthSources.SMART.id(), "sda",
                    StorageHealth.FAILING, null, null);
                HostStorage.record(stored, List.of(legacy), Now.instant());
                hosts.save(stored);
                HostAlerts.of(stored).judge(legacy.key(), StorageHealth.FAILING, StorageHealth::ofToken, "seed", null,
                    null);
                FakeTransport.reset();

                // 2. The first reading names the drives by their serials: sda is WD-AAA, still failing. Its state and
                //    its latch are carried to its serial: no mail, no "no longer reported" for sda.
                sweep(DRIVES, null, smart(listing("sda=WD-AAA", "sdb=WD-BBB") + word("sda", false)
                    + word("sdb", true)));
                assertThat(mails()).as("step 2: carried, nothing mailed").isEmpty();
                assertThat(latches(id)).as("step 2: the latches by serial, sda's moved")
                    .containsExactly("WD-AAA=failing", "WD-BBB=healthy");
                assertThat(rows(id)).as("step 2: the rows by serial")
                    .containsExactly("Drive WD-AAA: Failing", "Drive WD-BBB: Healthy");

                // 3. The controller renumbers them: each keeps its own state and latch, nothing is mailed.
                sweep(DRIVES, null, smart(listing("sda=WD-BBB", "sdb=WD-AAA") + word("sda", true)
                    + word("sdb", false)));
                assertThat(mails()).as("step 3: a renumbering moves nothing").isEmpty();
                assertThat(latches(id)).as("step 3: the same latches")
                    .containsExactly("WD-AAA=failing", "WD-BBB=healthy");
                assertThat(rows(id)).as("step 3: each drive where it is now, in its own state")
                    .containsExactly("Drive WD-BBB: Healthy", "Drive WD-AAA: Failing");

                // 4. Two drives judged by their counters, with the inventory: WD-DDD has 3 sectors waiting, which on
                //    a first reading is Watch and alerts nobody; every drive's row says where it is and what it holds.
                sweep(DRIVES, inventory(true), fourDrives(0, 3, null, null), MD_PART);
                assertThat(mails()).as("step 4: Watch never alerts").isEmpty();
                assertThat(rows(id).get(5)).as("step 4: Watch, in words")
                    .startsWith("Drive WD-DDD: Watch. Sectors waiting to be reallocated: 3, unchanged since ");
                assertThat(drives(id)).as("step 4: the drives as the sweep recorded them")
                    .containsExactly("WD-BBB sda bay=SAS 2 holds=A filesystem called films1",
                        "WD-AAA sdb bay=SATA 1 holds=" + DRIVES + " itself",
                        "WD-CCC sdc bay=Slot 03 holds=Empty",
                        "WD-DDD sdd bay=Not known holds=Part of pool tank");

                // 5. Its waiting sectors rise from 3 to 41: Replace soon, one mail saying so; the next reading the
                //    same sends nothing.
                sweep(DRIVES, inventory(true), fourDrives(0, 41, null, null), MD_PART);
                sweep(DRIVES, inventory(true), fourDrives(0, 41, null, null), MD_PART);
                List<String> rose = mails();
                assertThat(rose).as("step 5: one mail").hasSize(1);
                assertThat(rose.get(0)).as("step 5: what rose, from what, to what")
                    .startsWith(ADDRESS + " | Schijf WD-DDD op " + DRIVES + ": Binnenkort vervangen | Binnenkort"
                        + " vervangen. Sectoren die wachten op verplaatsing stegen van 3 naar 41 sinds ")
                    .endsWith(open);

                // 6. A self-test is due: the long one first, on the first drive judged by its counters, through the
                //    helper's pool-health with its serial; the drive's row says when.
                FakeTransport.reset();
                List<String> asked = new ArrayList<>();
                HostShell helper = (script, timeoutSeconds) -> {
                    asked.add(script);
                    return new HostShell.Result(0, "");
                };
                Instant now = Now.instant().truncatedTo(ChronoUnit.SECONDS);
                assertThat(DriveSelfTests.runDue(hosts.findById(id), helper, now)).as("step 6: the long test of CCC")
                    .isEqualTo(new DriveSelfTests.Started("WD-CCC", DriveSelfTests.Kind.LONG));
                assertThat(asked).as("step 6: the helper's pool-health lines, as a root shell runs them, by serial")
                    .containsExactly("serial='WD-CCC'; kind=long; " + PrivilegedHelper.POOL_HEALTH_LINES);
                assertThat(drive(id, "WD-CCC").get(HostDriveModel.LONG_TEST_AT)).as("step 6: when")
                    .isEqualTo(now);

                // 7. While it runs no other test starts on the server; then it fails at 62% of the drive: Replace
                //    soon, one mail with where it failed.
                sweep(DRIVES, inventory(true), fourDrives(0, 41, null, 90), MD_PART);
                assertThat(DriveSelfTests.runDue(hosts.findById(id), helper, now)).as("step 7: one at a time")
                    .isNull();
                assertThat(rows(id).get(4)).as("step 7: running, still healthy").isEqualTo("Drive WD-CCC: Healthy");
                sweep(DRIVES, inventory(true), fourDrives(0, 41, false, null), MD_PART);
                assertThat(mails()).as("step 7: one mail, where it failed")
                    .containsExactly(ADDRESS + " | Schijf WD-CCC op " + DRIVES + ": Binnenkort vervangen | Binnenkort"
                        + " vervangen. De lange zelftest faalde bij 62%" + open);
                assertThat(rows(id).get(4)).as("step 7: on its row")
                    .isEqualTo("Drive WD-CCC: Replace soon. The long self-test failed at 62%");

                // 8. The pool's part on WD-DDD degrades: its long test, due next, is not started; the short test of
                //    WD-CCC is.
                FakeTransport.reset();
                sweep(DRIVES, inventory(true), fourDrives(0, 41, false, null), MD_PART_DEGRADED);
                assertThat(DriveSelfTests.runDue(hosts.findById(id), helper, now)).as("step 8: DDD is left alone")
                    .isEqualTo(new DriveSelfTests.Started("WD-CCC", DriveSelfTests.Kind.SHORT));
                assertThat(mails()).as("step 8: the pool's part degraded, mailed as an array is")
                    .singleElement().asString().contains(" hoh-tank-p1 op " + DRIVES + ": Aangetast | Aangetast");

                // 9. WD-CCC vanishes: one mail and its row says since when; it returns, still with its failed test
                //    in its log: one mail, and its row is there again with its self-test dates.
                FakeTransport.reset();
                sweep(DRIVES, inventory(false), smart(listing("sda=WD-BBB", "sdb=WD-AAA", "sdd=WD-DDD")
                    + word("sda", true) + word("sdb", false) + ata("sdd", 41, 0, null, null)), MD_PART_DEGRADED);
                assertThat(mails()).as("step 9: vanished, once").singleElement().asString()
                    .startsWith(ADDRESS + " | Schijf WD-CCC op " + DRIVES + " wordt niet meer gemeld | ");
                assertThat(drive(id, "WD-CCC").get(HostDriveModel.MISSING_SINCE)).as("step 9: missing since")
                    .isNotNull();
                FakeTransport.reset();
                sweep(DRIVES, inventory(true), fourDrives(0, 41, false, null), MD_PART_DEGRADED);
                assertThat(mails()).as("step 9: back, failing its test: one mail")
                    .containsExactly(ADDRESS + " | Schijf WD-CCC op " + DRIVES + ": Binnenkort vervangen | Binnenkort"
                        + " vervangen. De lange zelftest faalde bij 62%" + open);
                assertThat(drive(id, "WD-CCC").get(HostDriveModel.MISSING_SINCE)).as("step 9: back")
                    .isNull();
                assertThat(drive(id, "WD-CCC").get(HostDriveModel.LONG_TEST_AT)).as("step 9: its dates kept")
                    .isEqualTo(now);

                // 10. The page: a mark, an open line and its reason only on a drive that is not fine, health said once
                //     beside the heading; the server's own disk recedes.
                DrivesView page = HostOverviewState.drivesView(hosts.findById(id),
                    Models.get(HostDriveModel.class).findByServerId(id), ENGLISH, Zenit.getMessageResolver(),
                    HohenheimSlugs.ADMIN);
                assertThat(page.summary()).as("step 10: health said once").isEqualTo("All healthy but 3");
                List<String> lines = new ArrayList<>();
                for (DriveView view : page.drives()) {
                    lines.add(view.bay() + " | " + view.model() + " | " + view.serial() + " | " + view.holds() + " | "
                        + view.mark() + " | stands=" + view.stands() + " | quiet=" + view.quiet());
                }
                assertThat(lines).as("step 10: one line per drive")
                    .containsExactly("SATA 1 | Samsung SSD 870 EVO 500GB | WD-AAA | " + DRIVES + " itself | Failing"
                            + " | stands=true | quiet=true",
                        "SAS 2 | WDC WD80EFZZ-68BTXN0 | WD-BBB | A filesystem called films1 | null | stands=false"
                            + " | quiet=false",
                        "Slot 03 | WDC WD80EFZZ-68BTXN0 | WD-CCC | Empty | Replace soon | stands=true | quiet=false",
                        "Not known | ST16000NM001G-2KK103 | WD-DDD | Part of pool tank | Replace soon | stands=true"
                            + " | quiet=false");
                assertThat(page.drives().get(2).reason()).as("step 10: the reason on the not-fine drive's line")
                    .isEqualTo("Replace soon. The long self-test failed at 62%");
                assertThat(page.drives().get(0).tests()).as("step 10: the self-test dates on a drive's own line")
                    .isEqualTo("Last self-tests started by Hohenheim: short not yet, long not yet");

                // 11. The tool's read of the server says every drive in a line of its own.
                Map<String, List<RecordReadLines.Line>> read = HostDrives.readLines(List.of(String.valueOf(id)),
                    TenantConduits.operator());
                List<String> told = new ArrayList<>();
                for (RecordReadLines.Line line : read.get(String.valueOf(id))) {
                    told.add(line.name() + ": " + line.value());
                }
                assertThat(told).as("step 11: four drives").hasSize(4);
                assertThat(told.get(3)).as("step 11: what, where, what it holds, its health")
                    .startsWith("drive WD-DDD: Not known, ")
                    .contains(", ST16000NM001G-2KK103, serial WD-DDD. Holds: Part of pool tank. Replace soon."
                        + " Sectors waiting to be reallocated rose from 3 to 41 since ");

                // 12. The page's and the tool's reads, and a steady sweep, cost the same with four drives as with
                //     twelve: a steady sweep writes no drive.
                Map<String, Integer> fewer = roundTrips(() -> HostDrives.readLines(List.of(String.valueOf(id)),
                    TenantConduits.operator()));
                Map<String, Integer> fewerPage = roundTrips(() -> HostOverviewState.drivesView(hosts.findById(id),
                    Models.get(HostDriveModel.class).findByServerId(id), ENGLISH, Zenit.getMessageResolver(),
                    HohenheimSlugs.ADMIN));
                long steady = writesOfDrives(() -> sweep(DRIVES, inventory(true), fourDrives(0, 41, false, null),
                    MD_PART));
                for (int extra = 0; extra < 8; extra++) {
                    Row more = Models.get(HostDriveModel.class).createEmptyRow();
                    more.set(HostDriveModel.SERVER_ID, id);
                    more.set(HostDriveModel.IDENTITY, "EXTRA-" + extra);
                    more.set(HostDriveModel.SERIAL, "EXTRA-" + extra);
                    more.set(HostDriveModel.HOLDS, "[]");
                    Models.get(HostDriveModel.class).save(more);
                }
                assertThat(roundTrips(() -> HostDrives.readLines(List.of(String.valueOf(id)),
                    TenantConduits.operator()))).as("step 12: the tool's read, flat").isEqualTo(fewer);
                assertThat(roundTrips(() -> HostOverviewState.drivesView(hosts.findById(id),
                    Models.get(HostDriveModel.class).findByServerId(id), ENGLISH, Zenit.getMessageResolver(),
                    HohenheimSlugs.ADMIN)))
                    .as("step 12: the page's read, flat").isEqualTo(fewerPage);
                assertThat(steady).as("step 12: a steady sweep writes no drive").isZero();

                // 13. The build before this one read a Seagate's three packed counts as one and alerted: the next
                //     reading takes that back by itself, accepts what it reads, and a count that rises alerts again.
                Row misread = hosts.findById(id);
                StorageDevice wrong = StorageDevice.ofSmart(StorageHealthSources.SMART.id(), "ZVT-1", new DriveSmart(
                    Map.of(DriveCounter.COMMAND_TIMEOUT, 4295032833L), Map.of(DriveCounter.COMMAND_TIMEOUT, 0L),
                    Now.instant(), null, null, null));
                HostStorage.record(misread, List.of(wrong), Now.instant());
                hosts.save(misread);
                HostAlerts.of(misread).judge(wrong.key(), StorageHealth.REPLACE_SOON, StorageHealth::ofToken, "seed",
                    null, null);
                assertThat(latches(id)).as("step 13: alerted").contains("ZVT-1=replace_soon");
                sweep(DRIVES, null, smart(listing("sda=ZVT-1") + seagate("sda", 4295032833L)));
                assertThat(latches(id)).as("step 13: taken back").contains("ZVT-1=watch");
                assertThat(rows(id)).as("step 13: one timeout, read as one").anyMatch(row -> row.startsWith(
                    "Drive ZVT-1: Watch. Commands that timed out: 1, unchanged since "));
                sweep(DRIVES, null, smart(listing("sda=ZVT-1") + seagate("sda", 4295098370L)));
                assertThat(rows(id)).as("step 13: a real rise").anyMatch(row -> row.startsWith(
                    "Drive ZVT-1: Replace soon. Commands that timed out rose from 1 to 2 since "));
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

    /**
     * @return what the helper's pool-drives lines print for the journey's four drives, with WD-CCC or without it:
     *         lsblk's JSON tree in the shape util-linux 2.42 prints (as read on a workstation, 2026-12-04: numbers and
     *         booleans typed, every requested column present, null where empty; columns that judge nothing left out
     *         here), the
     *         by-path links, one enclosure slot, the {@code /dev/md} link and pvs' answer
     */
    private static String inventory(boolean withCcc) {
        String ccc = !withCcc ? "" : """
              {"name": "sdc", "type": "disk", "size": 8001563222016, "serial": "WD-CCC",
               "wwn": "nvme.106b-433032303334353031303430304e583255-4150504c4520535344204150313032344e-00000001",
               "model": "WDC WD80EFZZ-68BTXN0", "rota": true, "phy-sec": 4096, "log-sec": 512, "fstype": null,
               "label": null, "mountpoint": null},
            """;
        return "@@lsblk\n" + """
            {
               "blockdevices": [
                  {"name": "sda", "type": "disk", "size": 8001563222016, "serial": "WD-BBB", "wwn": null,
                   "model": "WDC WD80EFZZ-68BTXN0", "rota": true, "phy-sec": 4096, "log-sec": 512, "fstype": null,
                   "label": null, "mountpoint": null,
                   "children": [
                      {"name": "sda1", "type": "part", "size": 8001562173440, "fstype": "ext4", "label": "films1",
                       "mountpoint": "/srv/films1"}
                   ]},
                  {"name": "sdb", "type": "disk", "size": 500107862016, "serial": "WD-AAA", "wwn": null,
                   "model": "Samsung SSD 870 EVO 500GB", "rota": false, "phy-sec": 512, "log-sec": 512, "fstype": null,
                   "label": null, "mountpoint": null,
                   "children": [
                      {"name": "sdb1", "type": "part", "size": 536870912, "fstype": "vfat", "label": null,
                       "mountpoint": "/boot/efi"},
                      {"name": "sdb2", "type": "part", "size": 499569942528, "fstype": "ext4", "label": null,
                       "mountpoint": "/"}
                   ]},
            """ + ccc + """
                  {"name": "sdd", "type": "disk", "size": 16000900661248, "serial": "WD-DDD", "wwn": null,
                   "model": "ST16000NM001G-2KK103", "rota": true, "phy-sec": 4096, "log-sec": 512, "fstype": null,
                   "label": null, "mountpoint": null,
                   "children": [
                      {"name": "sdd1", "type": "part", "size": 274877906944, "fstype": "linux_raid_member",
                       "label": "gobelijn:hoh-tank-p1", "mountpoint": null,
                       "children": [
                          {"name": "md127", "type": "raid6", "size": 549755813888, "fstype": "LVM2_member",
                           "label": null, "mountpoint": null}
                       ]}
                   ]},
                  {"name": "zram0", "type": "disk", "size": 8589934592, "serial": null, "wwn": null, "model": null,
                   "rota": false, "phy-sec": 4096, "log-sec": 4096, "fstype": null, "label": null,
                   "mountpoint": "[SWAP]"}
               ]
            }
            @@paths
            pci-0000:00:17.0-ata-1 /dev/sdb
            pci-0000:00:17.0-ata-1-part1 /dev/sdb1
            pci-0000:03:00.0-sas-phy2-lun-0 /dev/sda
            @@slots
            """ + (withCcc ? "sdc\tSlot 03\n" : "") + """
            @@md
            hoh-tank-p1 /dev/md127
            @@pvs
              /dev/md127 hoh_tank
            """;
    }

    /** @return what the SMART listing prints for drives given as "sda=SERIAL" ({@code lsblk -dnP}, util-linux) */
    private static String listing(String... drives) {
        StringBuilder listed = new StringBuilder();
        for (String drive : drives) {
            String[] parts = drive.split("=", 2);
            listed.append("disk NAME=\"").append(parts[0]).append("\" TYPE=\"disk\" SERIAL=\"").append(parts[1])
                .append("\" WWN=\"\"\n");
        }
        return listed.toString();
    }

    /** @return what a helper 8's SMART lines print for an ATA drive: its word and smartctl's exit status */
    private static String word(String node, boolean passed) {
        return "== " + node + "\nSMART overall-health self-assessment test result: " + (passed ? "PASSED" : "FAILED!")
            + "\n@@exit " + (passed ? 0 : 8) + "\n";
    }

    /** @return the SMART answers of the journey's four drives: AAA and BBB by their word, CCC and DDD as JSON */
    private static Part fourDrives(long pendingC, long pendingD, Boolean longPassedC, Integer runningC) {
        return smart(listing("sda=WD-BBB", "sdb=WD-AAA", "sdc=WD-CCC", "sdd=WD-DDD") + word("sda", true)
            + word("sdb", false) + ata("sdc", pendingC, 0, longPassedC, runningC)
            + ata("sdd", pendingD, 0, null, null));
    }

    /** @return what the SMART lines print for one drive asked as JSON: the marker, its answer and its exit status */
    private static String parts(String node, int exit, String json) {
        return "== " + node + "\n@@parts\n" + json + "\n@@exit " + exit + "\n";
    }

    /**
     * @return what the SMART lines of a helper 9 print for an ATA drive of 8 TB: the marker, smartctl 7.4's
     *         {@code -H -i -A -l selftest -j} answer composed from the fields smartmontools ataprint.cpp writes (read
     *         2026-12-04), and its exit status; a short self-test that passed, and a long one that passed, failed
     *         at 62% of the drive's blocks, or none; a self-test running with {@code running}% left
     */
    private static String ata(String node, long pending, long reallocated, Boolean longPassed, Integer running) {
        String longTest = longPassed == null ? "" : longPassed
            ? "{\"type\": {\"value\": 2, \"string\": \"Extended offline\"}, \"status\": {\"value\": 0, \"string\":"
                + " \"Completed without error\", \"passed\": true}, \"lifetime_hours\": 12001},"
            : "{\"type\": {\"value\": 2, \"string\": \"Extended offline\"}, \"status\": {\"value\": 116, \"string\":"
                + " \"Completed: read failure\", \"remaining_percent\": 40, \"passed\": false}, \"lifetime_hours\":"
                + " 12001, \"lba\": 9689392965},";
        String status = running == null ? "{\"value\": 0, \"string\": \"completed without error\", \"passed\": true}"
            : "{\"value\": " + (0xf0 + running / 10) + ", \"string\": \"in progress, " + running + "% remaining\","
                + " \"remaining_percent\": " + running + "}";
        return "== " + node + "\n@@parts\n" + """
            {
              "json_format_version": [1, 0],
              "smartctl": {"version": [7, 4], "exit_status": %d},
              "device": {"name": "/dev/%s", "info_name": "/dev/%s [SAT]", "type": "sat", "protocol": "ATA"},
              "model_name": "WDC WD80EFZZ-68BTXN0",
              "user_capacity": {"blocks": 15628053168, "bytes": 8001563222016},
              "smart_status": {"passed": true},
              "ata_smart_data": {"self_test": {"status": %s}},
              "ata_smart_attributes": {"revision": 16, "table": [
                {"id": 5, "name": "Reallocated_Sector_Ct", "value": 100, "worst": 100, "thresh": 5,
                  "raw": {"value": %d, "string": "%d"}},
                {"id": 9, "name": "Power_On_Hours", "value": 98, "worst": 98, "thresh": 0,
                  "raw": {"value": 12010, "string": "12010"}},
                {"id": 187, "name": "Reported_Uncorrect", "value": 100, "worst": 100, "thresh": 0,
                  "raw": {"value": 0, "string": "0"}},
                {"id": 188, "name": "Command_Timeout", "value": 100, "worst": 100, "thresh": 0,
                  "raw": {"value": 0, "string": "0"}},
                {"id": 197, "name": "Current_Pending_Sector", "value": 100, "worst": 100, "thresh": 0,
                  "raw": {"value": %d, "string": "%d"}},
                {"id": 198, "name": "Offline_Uncorrectable", "value": 100, "worst": 100, "thresh": 0,
                  "raw": {"value": 0, "string": "0"}}
              ]},
              "ata_smart_self_test_log": {"standard": {"revision": 1, "table": [
                %s
                {"type": {"value": 1, "string": "Short offline"}, "status": {"value": 0, "string":
                  "Completed without error", "passed": true}, "lifetime_hours": 11990}
              ], "count": 2}}
            }
            """.formatted(longPassed == Boolean.FALSE ? 64 : 0, node, node, status, reallocated, reallocated, pending,
                pending, longTest) + "@@exit " + (longPassed == Boolean.FALSE ? 64 : 0) + "\n";
    }

    /** @return what the SMART lines print for a clean Seagate whose attribute 188 reads {@code timeouts} raw */
    private static String seagate(String node, long timeouts) {
        return ata(node, 458752, 0, null, null).replace("WDC WD80EFZZ-68BTXN0", "ST16000NM001G-2KK103")
            .replace("\"Command_Timeout\", \"value\": 100, \"worst\": 100, \"thresh\": 0,\n      \"raw\": {\"value\": 0",
                "\"Command_Timeout\", \"value\": 100, \"worst\": 100, \"thresh\": 0,\n      \"raw\": {\"value\": "
                    + timeouts);
    }

    /** One sweep of a host: its storage read as {@code parts} print, and the drive inventory as given (null: none). */
    private static void sweep(String name, String inventory, Part... parts) {
        String printed = output(false, parts) + (inventory == null ? ""
            : HostStorage.MARK + HostDrives.PART + "\n" + inventory + "\n" + HostStorage.STATUS + "0\n")
            + HostStorage.MARK + HostStorage.END + "\n";
        HostProbe.recordSuccess(name, null, ROOMY, null, HostStorage.read(shell(printed)));
    }

    /** @return the host's SMART latches, "serial=state", in subject order */
    private static List<String> latches(int id) {
        List<String> latched = new ArrayList<>();
        String prefix = StorageHealthSources.SMART.id() + "/";
        for (Row latch : Models.get(HostAlertLatchModel.class).find().noCache()
                .where(HostAlertLatchModel.SERVER_ID.eq(id)).all()) {
            String subject = latch.get(HostAlertLatchModel.SUBJECT);
            if (subject.startsWith(prefix)) {
                latched.add(subject.substring(prefix.length()) + "=" + latch.get(HostAlertLatchModel.JUDGED));
            }
        }
        latched.sort(null);
        return latched;
    }

    /** @return the host's drive rows as "identity node bay=... holds=...", where they are now */
    private static List<String> drives(int id) {
        Row server = Models.get(HostModel.class).findById(id);
        List<String> drives = new ArrayList<>();
        for (Row drive : Models.get(HostDriveModel.class).findByServerId(id)) {
            drives.add(drive.get(HostDriveModel.IDENTITY) + " " + drive.get(HostDriveModel.NODE) + " bay="
                + HostDrives.bay(drive).resolve(ENGLISH, Zenit.getMessageResolver()) + " holds="
                + HostDrives.holds(server, drive, List.of()).resolve(ENGLISH, Zenit.getMessageResolver()));
        }
        drives.sort(Comparator.comparing((String line) -> line.split(" ")[1]));
        return drives;
    }

    private static Row drive(int id, String identity) {
        return Models.get(HostDriveModel.class).find().noCache().where(HostDriveModel.SERVER_ID.eq(id))
            .and(HostDriveModel.IDENTITY.eq(identity)).first();
    }

    /**
     * @return the statements {@code read} costs, counted by the table each reads first
     *
     * AIDEV-NOTE: only this thread is measured: a drive row saved just before is a write of a shared kind, whose
     * nudge to the master asks for it on its own thread (ClusterNudge reads linked_servers) and once landed in the
     * twelve-drive read.
     */
    private static Map<String, Integer> roundTrips(Runnable read) {
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        try (DatasourceProbe.Armed ignored = probe.recordStatements();
             DatasourceProbe.Armed only = probe.measuringOnlyThisThread()) {
            probe.reset();
            // As a request reads it: the conduit keeps what one request has read once (BuildDeployReadsJourneyTest).
            TenantConduits.as(null, read);
            Map<String, Integer> tables = new TreeMap<>();
            for (String sql : probe.preparedStatements()) {
                Matcher table = Pattern.compile("(?i)\\bfrom\\s+\"?([a-z_]+)")
                    .matcher(sql);
                tables.merge(table.find() ? table.group(1) : sql.split(" ")[0], 1, Integer::sum);
            }
            return tables;
        }
    }

    /** @return the statements {@code sweep} writes to the drives' table */
    private static long writesOfDrives(Runnable sweep) {
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Datasources.getDefault());
        try (DatasourceProbe.Armed ignored = probe.recordStatements()) {
            probe.reset();
            sweep.run();
            return probe.preparedStatements().stream().filter(sql -> sql.contains("server_drives")
                && !sql.trim().toLowerCase(Locale.ROOT).startsWith("select")).count();
        }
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
            mails.add(sent.route() + " | " + AlertMails.subject(mail) + " | " + AlertMails.text(mail));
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
            DriveSmart smart = device.smart();
            if (smart != null && (smart.counters().getOrDefault(DriveCounter.COMMAND_TIMEOUT, 0L) > 0
                    || !smart.unclear().isEmpty())) {
                for (DriveCounter counter : List.of(DriveCounter.COMMAND_TIMEOUT, DriveCounter.PENDING)) {
                    if (smart.counters().containsKey(counter)) {
                        words.append(' ').append(counter.attribute()).append('=').append(smart.counters().get(counter));
                    }
                }
                smart.unclear().forEach((counter, raw) -> words.append(" unclear ").append(counter.attribute())
                    .append('=').append(raw));
            }
            DriveTemperature heat = device.temperature();
            if (heat != null) {
                words.append(" temp=").append(heat.celsius()).append('/')
                    .append(heat.limit() == null ? "-" : heat.limit())
                    .append(heat.limit() != null && !heat.stated() ? " assumed" : "")
                    .append(heat.warned() ? " warned" : "");
            }
            devices.add(words.toString());
        }
        return devices;
    }
}
