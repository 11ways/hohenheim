package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.instance.VolumeOperations;
import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolMemberModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostAlertLatchModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.model.SharedFolderUseModel;
import be.elevenways.hohenheim.model.SharedGroupReleaseModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.cms.DiskPoolActions;
import be.elevenways.hohenheim.server.host.DriveTemperature;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ProgramUses;
import be.elevenways.hohenheim.server.host.ServerProgram;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.hohenheim.server.host.StorageDevice;
import be.elevenways.hohenheim.server.host.StorageHealth;
import be.elevenways.hohenheim.server.host.StorageHealthSources;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TestAccessContexts;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationSteps;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.DatasourceProbe;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * A disk pool judged, previewed, made, failed, mended, replaced and taken apart on a composed machine: every refusal
 * in its words before anything is touched, the journal written before each step, what a settle does at every step
 * boundary, and what the pool says after each failure pattern.
 *
 * AIDEV-NOTE: the helper's output here is composed in the shapes DiskPoolLiveTest reads from Debian 13's lsblk, mdadm
 * and LVM, and the machine below keeps md's few rules that matter (a drive pulled stays listed until it is failed, a
 * member added is rebuilt over a read or two, a copy leaves the old member faulty); the commands themselves are proven
 * only there, on a real kernel in a throwaway virtual machine. Each rule is asserted once here, without a machine.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DiskPoolJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    static final String SERVER = "pool-journey";

    /** Parts of 256 MiB and journals of 64 MiB: the rule at the scale of small disks. */
    static final DiskPools.Sizing SMALL = new DiskPools.Sizing(256, 64);

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    /** One helper call: the verb and its arguments, then the journal's step when it ran. */
    private static final Pattern CALL = Pattern.compile("hohenheim-helper' (pool-[a-z]+)((?: '[^']*')*); else");

    /** An array UUID as the helper takes it: each call names them as U, they are random. */
    private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(?::[0-9a-f]{8}){3}");

    /** The good request: four drives of 2 GiB and one of 3 GiB holding a filesystem, named to be erased. */
    private static final DiskPools.Request TANK = new DiskPools.Request("tank", List.of("D1", "D2", "D3", "D4", "D5"),
        List.of("D5"));

    /**
     * 1. The inventory says which drives a pool may erase, by serial or by the controller they hang off, and a drive's
     *    size reads as its label says it. 2. The preview is the plan in words. 3. A making its caller stops is taken
     *    back, its journal written before each step, each array named by the UUID its part row holds. 4. A making
     *    whose server stops answering keeps its journal. 5. The next contact with a drive gone takes it back. 6. A pool
     *    made anew whose files reach the end of its two built parts: each look builds the next part ahead and grows the
     *    filesystem over it, one a look, until every planned part is built; files that do not reach it build nothing.
     *    7. Its stored type turned to one this build does not know: held at every verb in words, touching nothing; no
     *    look reads it, no check starts, a journal on it is never settled; its read and its attention item say so.
     */
    @Test
    void aPoolIsJudgedMadeAndTakenBackByItsJournal() {
        Db.run(APP.database(), () -> {
            Row server = server();
            try {
                // 1. Allowed by serial (D1 to D5) or by controller (D6, behind 0000:00:1f.2); D7 and the system disk
                //    are not. Sizes read as a drive's label: the 8 TB drive is 8 TB, a 2 GiB disk 2.1 GB.
                Map<String, Boolean> allowed = new TreeMap<>();
                for (Row drive : Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID))) {
                    allowed.put(drive.get(HostDriveModel.IDENTITY), drive.get(HostDriveModel.POOL_ALLOWED));
                }
                assertThat(allowed).as("step 1: allowed by serial or controller, never otherwise")
                    .containsExactlyEntriesOf(new TreeMap<>(Map.ofEntries(Map.entry("D1", true),
                        Map.entry("D2", true), Map.entry("D3", true), Map.entry("D4", true), Map.entry("D5", true),
                        Map.entry("D6", true), Map.entry("D7", false), Map.entry("D8", false), Map.entry("D9", false),
                        Map.entry("D10", false), Map.entry("D11", false), Map.entry("SYS", false))));
                List<String> lines = readLines(server);
                assertThat(lines).as("step 1: the read says it, the size as the label does")
                    .anySatisfy(line -> assertThat(line).startsWith("drive D6: ").contains(", 8 TB, ")
                        .endsWith(". A disk pool may use it"))
                    .anySatisfy(line -> assertThat(line).startsWith("drive D1: ").contains(", 2.1 GB, "))
                    .anySatisfy(line -> assertThat(line).startsWith("drive D7: ")
                        .endsWith(". Not allowed for a disk pool"));

                // 2. The preview: usable, protection, what waits and why, the fast drives' share.
                Machine machine = new Machine();
                assertThat(said(new DiskPools(SMALL).preview(server, TANK, machine))).as("step 2: the plan")
                    .isEqualTo("tank: 3.2 GB usable, two drives may fail (2.1 GB set aside for that). 1.1 GB on 1"
                        + " drive waits for 3 more drives of at least 2.1 GB. 4 parts are planned and 2 are built now;"
                        + " their write journals take 128 MB of the fast drives now and 256 MB once every part is"
                        + " built. Ready within minutes.");
                assertThat(machine.calls).as("step 2: a preview only reads").containsExactly("pool-read tank @-");

                // 3. Stopped once its parts are built: the journal names each step before it acts, and everything
                //    is taken back, last made first, only the pool's own arrays by their UUIDs.
                machine.calls.clear();
                assertThatThrownBy(() -> new DiskPools(SMALL).make(server, TANK, machine, stopAfter("parts",
                    () -> { })))
                    .isInstanceOf(Violations.class).satisfies(refused -> assertThat(said((Violations) refused))
                        .isEqualTo("tank could not be made (its caller asked it to stop); everything it had done was"
                            + " taken back"));
                assertThat(machine.calls).as("step 3: the steps, each after its journal, then taken back")
                    .containsExactly("pool-read tank @-",
                        "pool-claim tank D1 1:0:256:U 2:256:256:U 3:512:256:U 4:768:256:U @claim",
                        "pool-claim tank D2 1:0:256:U 2:256:256:U 3:512:256:U 4:768:256:U @claim",
                        "pool-claim tank D3 1:0:256:U 2:256:256:U 3:512:256:U 4:768:256:U @claim",
                        "pool-claim tank D4 1:0:256:U 2:256:256:U 3:512:256:U 4:768:256:U @claim",
                        "pool-claim tank D5 1:0:256:U 2:256:256:U 3:512:256:U 4:768:256:U @claim",
                        "pool-journal tank make 1 64 @part:1", "pool-part tank make 1 U D1 D2 D3 D4 D5 @part:1",
                        "pool-journal tank make 2 64 @part:2", "pool-part tank make 2 U D1 D2 D3 D4 D5 @part:2",
                        "pool-volume tank remove 1:U 2:U 3:U 4:U @part:2", "pool-read tank 1:U 2:U 3:U 4:U @part:2",
                        "pool-part tank remove 4 U D1 D2 D3 D4 D5 @part:2", "pool-journal tank remove 4 @part:2",
                        "pool-part tank remove 3 U D1 D2 D3 D4 D5 @part:2", "pool-journal tank remove 3 @part:2",
                        "pool-part tank remove 2 U D1 D2 D3 D4 D5 @part:2", "pool-journal tank remove 2 @part:2",
                        "pool-part tank remove 1 U D1 D2 D3 D4 D5 @part:2", "pool-journal tank remove 1 @part:2",
                        "pool-claim tank D1 release @part:2", "pool-claim tank D2 release @part:2",
                        "pool-claim tank D3 release @part:2", "pool-claim tank D4 release @part:2",
                        "pool-claim tank D5 release @part:2");
                assertThat(Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)))
                    .as("step 3: the pool is forgotten").isEmpty();
                assertThat(Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID)))
                    .as("step 3: no drive has a role").allMatch(drive -> drive.get(HostDriveModel.POOL_ID) == null
                        && drive.get(HostDriveModel.POOL_ROLE) == null);

                // 4. The server stops answering once the parts are built (a power cut): the making says so and keeps
                //    its journal at the step it was about to take, going forward; every part has its UUID already.
                machine.calls.clear();
                assertThatThrownBy(() -> new DiskPools(SMALL).make(server, TANK, machine, stopAfter(null,
                    () -> machine.answering = false)))
                    .isInstanceOf(Violations.class).satisfies(refused -> assertThat(said((Violations) refused))
                        .isEqualTo("tank stopped being made because " + SERVER + " stopped answering; it is finished"
                            + " or taken back as soon as the server answers again"));
                Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
                assertThat(pool).as("step 4: the pool is kept").isNotNull();
                assertThat(pool.get(DiskPoolModel.STATE)).as("step 4: being made").isEqualTo("making");
                Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
                assertThat(journal.get(DiskPoolJournalModel.STEP) + " " + journal.get(DiskPoolJournalModel.PHASE))
                    .as("step 4: the journal names the step it was about to take").isEqualTo("volume forward");
                assertThat(String.valueOf((Object) journal.get(DiskPoolJournalModel.BEFORE)))
                    .as("step 4: what the drives held, bounded to the plan's drives").contains("\"serial\":\"D5\"")
                    .doesNotContain("SYS").hasSizeLessThan(2000);
                assertThat(Models.get(DiskPoolPartModel.class).findByPoolId(pool.get(DiskPoolModel.ID)))
                    .as("step 4: every planned part is recorded with its array's UUID").hasSize(4)
                    .allMatch(part -> UUID.matcher(String.valueOf((Object) part.get(DiskPoolPartModel.ARRAY_UUID)))
                        .matches());

                // 5. The next contact: D3 is gone, so the making cannot finish and is taken back without a person.
                machine.answering = true;
                machine.disks.remove("D3");
                machine.calls.clear();
                List<Microcopy> settled = new DiskPools(SMALL).settle(server, machine);
                assertThat(settled).as("step 5: one pool settled").hasSize(1);
                assertThat(said(settled.get(0))).as("step 5: taken back")
                    .isEqualTo("The interrupted making of tank on " + SERVER + " was taken back: its drives are empty");
                assertThat(machine.calls).as("step 5: D3 is passed over").contains("pool-claim tank D4 release @volume")
                    .doesNotContain("pool-claim tank D3 release @volume");
                assertThat(Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)))
                    .as("step 5: forgotten").isEmpty();

                // 6. Made anew (four parts planned, two built): while its files leave two parts' room nothing is
                //    built; once they reach the end of the volume each look builds the next part, journalled.
                Machine fresh = new Machine();
                new DiskPools(SMALL).make(server, TANK, fresh, DiskPools.Progress.NONE);
                fresh.calls.clear();
                new DiskPools(SMALL).observe(server, fresh);
                assertThat(fresh.calls).as("step 6: room enough, nothing built")
                    .noneMatch(call -> call.startsWith("pool-part tank make"));
                fresh.fsMin = fresh.volumeSize;
                new DiskPools(SMALL).observe(server, fresh);
                assertThat(fresh.calls).as("step 6: part 3 built and the filesystem grown over it")
                    .containsSubsequence("pool-journal tank make 3 64 @build:3",
                        "pool-part tank make 3 U D1 D2 D3 D4 D5 @build:3", "pool-volume tank join 3 U @build:3",
                        "pool-volume tank extend 3 U @grow:3");
                fresh.calls.clear();
                new DiskPools(SMALL).observe(server, fresh);
                assertThat(fresh.calls).as("step 6: the next look builds part 4: the room is still short of two")
                    .contains("pool-part tank make 4 U D1 D2 D3 D4 D5 @build:4", "pool-volume tank extend 4 U @grow:4");
                fresh.calls.clear();
                new DiskPools(SMALL).observe(server, fresh);
                assertThat(fresh.calls).as("step 6: every part built, nothing more")
                    .noneMatch(call -> call.startsWith("pool-part tank make"));
                Row grown = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
                assertThat(Models.get(DiskPoolPartModel.class).findByPoolId(grown.get(DiskPoolModel.ID)))
                    .as("step 6: every part built").allMatch(part -> Boolean.TRUE.equals(part.get(
                        DiskPoolPartModel.BUILT)));
                assertThat(Models.get(DiskPoolJournalModel.class).findByPoolId(grown.get(DiskPoolModel.ID)))
                    .as("step 6: no journal left").isNull();
                assertThat(grown.get(DiskPoolModel.BUILT_BYTES)).as("step 6: the plan's whole size, 4 parts of 768 MiB")
                    .isEqualTo(4 * 805306368L);

                // 7. Its stored type turned to one this build does not know (a newer build's): every verb refuses it
                //    in words before anything is touched, no look or check reads it, a journal on it is never settled,
                //    and the server's read and the pool's attention item say why.
                grown.set(DiskPoolModel.TYPE, "nosuchkind");
                Models.get(DiskPoolModel.class).save(grown);
                DiskPools pools = new DiskPools(SMALL);
                String held = "tank is a disk pool of a type this Hohenheim does not know (nosuchkind): it is not read,"
                    + " opened, changed or taken apart";
                DiskPools.Replacement replace = new DiskPools.Replacement("tank", "D1", "D6", List.of());
                DiskPools.Request add = new DiskPools.Request("tank", List.of("D6"), List.of());
                fresh.calls.clear();
                assertThat(said(pools.preview(server, replace, fresh))).as("step 7: no replacement previewed")
                    .isEqualTo("The drive cannot be replaced in tank: " + held + ".");
                assertThat(said(pools.previewAdd(server, add, fresh))).as("step 7: no addition previewed")
                    .isEqualTo("tank cannot grow: " + held + ".");
                assertThatThrownBy(() -> pools.replace(server, replace, fresh, DiskPools.Progress.NONE))
                    .as("step 7: no replacement").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).isEqualTo(held + "."));
                assertThatThrownBy(() -> pools.add(server, add, fresh, DiskPools.Progress.NONE))
                    .as("step 7: no addition").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).isEqualTo(held + "."));
                assertThatThrownBy(() -> pools.reserve(server, "tank", true, true, fresh))
                    .as("step 7: no reserve").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).isEqualTo(held));
                assertThatThrownBy(() -> pools.takeApart(server, "tank", "tank", fresh))
                    .as("step 7: not taken apart").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).isEqualTo(held));
                pools.observe(server, fresh);
                assertThat(DiskPools.runDue(server, fresh, Now.instant())).as("step 7: no check starts").isEmpty();
                Row left = Models.get(DiskPoolJournalModel.class).createEmptyRow();
                left.set(DiskPoolJournalModel.POOL_ID, grown.get(DiskPoolModel.ID));
                left.set(DiskPoolJournalModel.OPERATION, DiskPoolWorks.ADD.token());
                left.set(DiskPoolJournalModel.PHASE, DiskPoolSteps.Phase.FORWARD.token());
                left.set(DiskPoolJournalModel.STEP, "move:2");
                left.set(DiskPoolJournalModel.PLAN, "{}");
                Models.get(DiskPoolJournalModel.class).save(left);
                assertThat(pools.settle(server, fresh)).as("step 7: its journal held, in words").singleElement()
                    .satisfies(words -> assertThat(said(words)).isEqualTo(held));
                assertThat(Models.get(DiskPoolJournalModel.class).findByPoolId(grown.get(DiskPoolModel.ID)))
                    .as("step 7: the journal stays").isNotNull();
                assertThat(fresh.calls).as("step 7: nothing touched, nothing even read").isEmpty();
                assertThat(readLines(server)).as("step 7: the server's read says why")
                    .contains("pool tank: Mounted at /srv/pool/tank. " + held);
                assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server)))
                    .as("step 7: one attention item, a warning saying why").singleElement()
                    .satisfies(trouble -> assertThat(trouble.severity().name() + " " + said(trouble.words()))
                        .isEqualTo("WARNING " + held));
            } finally {
                HardDeletes.row(Models.get(HostModel.class), server);
            }
        });
    }

    /**
     * 1. Made and read back: healthy, two drives may fail. 2. D1 pulled: still listed by md in an idle part until it is
     *    failed there; the pool says which drive and what protection is left, ONE latch moves (degraded), ONE trouble.
     * 3. D2 pulled too: unprotected, said at error level. 4. D2 comes back: put in again and rebuilt, said as such, not as
     *    a replacement. 5. Replacements refused in words. 6. D1 replaced by the larger D6 with a power cut in the
     *    rebuild of part 2: the settle finds the kernel still at work and says how far; the next one finishes it.
     *    7. A planned swap of a working drive keeps every part's protection. 8. Taken apart only with its name typed.
     */
    @Test
    void aPoolLosesDrivesIsMendedAndTakenApart() {
        Db.run(APP.database(), () -> {
            Row server = server();
            try {
                Machine machine = new Machine();
                DiskPools pools = new DiskPools(SMALL);

                // 1. Made: healthy, and the read line says so.
                pools.make(server, TANK, machine, DiskPools.Progress.NONE);
                Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
                assertThat(health(pool)).as("step 1: healthy").isEqualTo("healthy Healthy: two drives may fail.");
                assertThat(readLines(server)).as("step 1: the read, naming the pool's type")
                    .anySatisfy(line -> assertThat(line).startsWith("pool tank: Mounted at /srv/pool/tank. Ready."
                        + " Healthy: two drives may fail. ").endsWith("; type Protected"));

                // 2. D1 pulled: md still lists it in both parts (nothing wrote there); observing fails it out of each
                //    and says which drive and that one more may fail; one latch moves, one trouble is raised.
                machine.pull("D1");
                machine.calls.clear();
                pools.observe(server, machine);
                assertThat(machine.calls).as("step 2: D1 taken out of each part that still listed it")
                    .contains("pool-part tank fail 1 U D1 @-", "pool-part tank fail 2 U D1 @-");
                assertThat(health(pool)).as("step 2: one more may fail, naming D1")
                    .isEqualTo("degraded Your data is safe; one more drive may fail. The drive D1 is missing; its bay"
                        + " is not known.");
                assertThat(latch(server)).as("step 2: one latch, moved to degraded").isEqualTo("degraded");
                Map<Integer, Row> servers = Map.of((Integer) server.get(HostModel.ID), server);
                assertThat(DiskPools.troubled(servers)).as("step 2: one trouble for the pool, not one per part")
                    .hasSize(1);

                // 3. D2 pulled too: no drive may fail now, an error.
                machine.pull("D2");
                pools.observe(server, machine);
                assertThat(health(pool)).as("step 3: unprotected")
                    .isEqualTo("unprotected No drive may fail now: do not pull any drive. The drive D1 is missing; its"
                        + " bay is not known. The drive D2 is missing; its bay is not known.");
                assertThat(latch(server)).as("step 3: the latch rose to error level").isEqualTo("unprotected");
                assertThat(DiskPools.troubled(servers).get(0).severity().name()).as("step 3: an error")
                    .isEqualTo("ERROR");

                // 4. D2 only stalled and comes back: put in again in each part and rebuilt, said as such.
                machine.plugBack("D2");
                machine.calls.clear();
                pools.observe(server, machine);
                assertThat(machine.calls).as("step 4: D2 added back to each part")
                    .contains("pool-part tank add 1 U D2 @-", "pool-part tank add 2 U D2 @-");
                assertThat(health(pool)).as("step 4: D2 came back and is rebuilt")
                    .startsWith("unprotected No drive may fail now: do not pull any drive. The drive D1 is missing;"
                        + " its bay is not known. The drive D2 came back and is being rebuilt; it was not replaced.");
                pools.observe(server, machine);
                assertThat(health(pool)).as("step 4: rebuilt, D1 still missing").isEqualTo("degraded Your data is"
                    + " safe; one more drive may fail. The drive D1 is missing; its bay is not known.");

                // 5. Replacements refused in words before anything is touched.
                machine.calls.clear();
                assertThat(said(pools.preview(server, new DiskPools.Replacement("tank", "D1", "D7", List.of()),
                    machine))).as("step 5: a drive not allowed").isEqualTo("The drive cannot be replaced in tank: The"
                        + " drive D7 was not allowed for a disk pool when the server was installed (install-host.sh"
                        + " --pool-drive).");
                assertThat(said(pools.preview(server, new DiskPools.Replacement("tank", "D1", "D3", List.of()),
                    machine))).as("step 5: a member").isEqualTo("The drive cannot be replaced in tank: The drive D3"
                        + " belongs to a disk pool already.");
                assertThat(said(pools.preview(server, new DiskPools.Replacement("tank", "D9", "D6", List.of()),
                    machine))).as("step 5: no member").isEqualTo("The drive cannot be replaced in tank: The drive D9"
                        + " is no member of tank.");
                assertThat(machine.calls).as("step 5: only read").allMatch(call -> call.startsWith("pool-read "));

                // 6. D1 replaced by D6 (8 TB): the plan, then a cut in the rebuild of part 2; the first settle finds
                //    the kernel at work, the next one finishes; D6 is a member of every part, D1 of none.
                DiskPools.Replacement replace = new DiskPools.Replacement("tank", "D1", "D6", List.of());
                assertThat(said(pools.preview(server, replace, machine))).as("step 6: the plan")
                    .startsWith("tank: D6 takes the place of D1, rebuilt part by part with the least protected first,"
                        + " 2 parts. Afterwards 3.2 GB usable.");
                machine.calls.clear();
                machine.cutAt = "pool-part tank fail 2 ";
                assertThatThrownBy(() -> pools.replace(server, replace, machine, DiskPools.Progress.NONE))
                    .as("step 6: the power is cut in part 2").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).isEqualTo("tank: " + SERVER
                        + " stopped answering; the work goes on as soon as it answers again"));
                assertThat(machine.calls).as("step 6: claimed, part 1 rebuilt, part 2 begun")
                    .containsSubsequence("pool-claim tank D6 1:0:256:U 2:256:256:U 3:512:256:U 4:768:256:U @claim_drive",
                        "pool-part tank fail 1 U D1 @rebuild:1", "pool-part tank add 1 U D6 @rebuild:1");
                Row journal = Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
                assertThat(journal.get(DiskPoolJournalModel.STEP)).as("step 6: the journal waits at part 2")
                    .isEqualTo("rebuild:2");
                machine.answering = true;
                machine.cutAt = null;
                List<Microcopy> first = pools.settle(server, machine);
                assertThat(said(first.get(0))).as("step 6: the kernel is at work").isEqualTo("Part 2: 50% done");
                assertThat(readLines(server)).as("step 6: the read says the work and how far")
                    .anySatisfy(line -> assertThat(line).contains("Replacing a drive: part 2 of 2"));
                List<Microcopy> second = pools.settle(server, machine);
                assertThat(said(second.get(0))).as("step 6: finished").isEqualTo("D6 took the place of D1 in tank");
                assertThat(members(pool)).as("step 6: D6 in every part, D1 in none")
                    .allMatch(members -> members.contains("D6") && !members.contains("D1"));
                assertThat(health(pool)).as("step 6: healthy again").isEqualTo("healthy Healthy: two drives may"
                    + " fail.");
                assertThat(latch(server)).as("step 6: the latch cleared").isEqualTo("healthy");

                // 7. A planned swap of D2 onto D7's allowed twin: every part keeps two drives of protection.
                machine.allow("D8");
                machine.calls.clear();
                int[] leastDegraded = {0};
                DiskPools.Progress watched = new DiskPools.Progress() {
                    @Override
                    public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
                    }

                    @Override
                    public boolean stopRequested() {
                        for (Machine.Array array : machine.arrays.values()) {
                            leastDegraded[0] = Math.max(leastDegraded[0], array.degraded());
                        }
                        return false;
                    }
                };
                Microcopy swapped = pools.replace(server, new DiskPools.Replacement("tank", "D2", "D8", List.of()),
                    machine, watched);
                assertThat(said(swapped)).as("step 7: swapped").isEqualTo("D8 took the place of D2 in tank");
                assertThat(machine.calls).as("step 7: copied in service, never failed")
                    .contains("pool-part tank swap 1 U D2 D8 @swap:1").noneMatch(call -> call.contains(" fail "));
                assertThat(leastDegraded[0]).as("step 7: no part ever missed a member").isZero();

                // 8. Taken apart: the name typed again, then the drives given back empty.
                assertThatThrownBy(() -> pools.takeApart(server, "tank", "tnak", machine)).as("step 8: mistyped")
                    .isInstanceOf(Violations.class).satisfies(refused -> assertThat(said((Violations) refused))
                        .isEqualTo("Type the pool's name, tank, under typed to take it apart"));
                assertThat(said(pools.takeApart(server, "tank", "tank", machine))).as("step 8: taken apart")
                    .isEqualTo("tank on " + SERVER + " is taken apart: its drives are empty and stay allowed for a"
                        + " pool");
                assertThat(Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)))
                    .as("step 8: forgotten").isEmpty();
                assertThat(latch(server)).as("step 8: its latch forgotten").isNull();
            } finally {
                HardDeletes.row(Models.get(HostModel.class), server);
            }
        });
    }

    /** Every refusal of a request, said in words before anything is touched. */
    static Stream<Arguments> refusals() {
        return Stream.of(
            Arguments.of("fewer than four drives", new DiskPools.Request("tank", List.of("D1", "D2", "D3"), List.of()),
                SMALL, null, "A pool needs at least 4 drives; 3 were chosen."),
            Arguments.of("a drive not allowed", new DiskPools.Request("tank", List.of("D1", "D2", "D3", "D7"),
                List.of()), SMALL, null, "The drive D7 was not allowed for a disk pool when the server was installed"
                + " (install-host.sh --pool-drive)."),
            Arguments.of("a drive that holds something, unnamed", new DiskPools.Request("tank", TANK.drives(),
                List.of()), SMALL, null, "The drive D5 holds A filesystem called films3; name it under confirm to"
                + " have it erased."),
            Arguments.of("the system disk", new DiskPools.Request("tank", List.of("D1", "D2", "D3", "SYS"),
                List.of("SYS")), SMALL, null, "The drive SYS was not allowed for a disk pool when the server was"
                + " installed (install-host.sh --pool-drive). The drive SYS holds " + SERVER + " itself and is never"
                + " erased."),
            Arguments.of("no room on the fast drives", TANK, new DiskPools.Sizing(256, 1024), null,
                "The write journals need 2 GB on the fast drives; 1,020 MB is free."),
            Arguments.of("a name in use", new DiskPools.Request("used", TANK.drives(), TANK.confirmed()), SMALL, null,
                "The name used is in use on this server."),
            Arguments.of("a name that is none", new DiskPools.Request("Tank", TANK.drives(), TANK.confirmed()), SMALL,
                null, "\"Tank\" is no pool name: a lowercase letter, then up to 15 lowercase letters or digits."),
            Arguments.of("a drive the server does not have", new DiskPools.Request("tank", List.of("D1", "D2", "D3",
                "D4", "D5", "D12"), List.of("D5")), SMALL, null, SERVER + " has no drive with serial D12 now."),
            Arguments.of("a foreign array of the same name", TANK, SMALL, "foreign", "An array or partition named for"
                + " pool tank that no record of this Hohenheim holds is on the server (p1"
                + " (0badc0de:0badc0de:0badc0de:0badc0de) on md127); choose another name or take that disk out."),
            Arguments.of("a pool program missing", TANK, SMALL, "mdadm", "mdadm is not installed on " + SERVER
                + ", so no disk pool can be made or changed there. Install it with Install what is missing on the page"
                + " of " + SERVER + "."),
            Arguments.of("a helper older than the pool", TANK, SMALL, PrivilegedHelper.TOO_OLD, "A disk pool needs the"
                + " privileged helper of version 15 on this server; its page says how to bring it level."),
            Arguments.of("a type this build does not know", new DiskPools.Request("tank", TANK.drives(),
                TANK.confirmed(), "mirror"), SMALL, null, "mirror is no type of disk pool; the types known are joined"
                + " (Drives as they are: at least 1 drive, of which 0 may fail; it keeps what the drives hold), raid6"
                + " (Protected: at least 4 drives, of which 2 may fail; it erases the drives it takes) and single (One"
                + " drive: exactly 1 drive, of which 0 may fail; it erases the drive it takes)."));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    void aRequestIsRefusedInItsWords(String row, DiskPools.Request request, DiskPools.Sizing sizing, String helper,
                                     String refusal) {
        Db.run(APP.database(), () -> {
            Row server = server();
            try {
                Row used = Models.get(DiskPoolModel.class).createEmptyRow();
                used.set(DiskPoolModel.SERVER_ID, server.get(HostModel.ID));
                used.set(DiskPoolModel.NAME, "used");
                used.set(DiskPoolModel.MOUNT_POINT, DiskPools.mountOf("used"));
                used.set(DiskPoolModel.STATE, DiskPools.State.READY.token());
                used.set(DiskPoolModel.PART_MIB, 256L);
                used.set(DiskPoolModel.JOURNAL_MIB, 64L);
                Models.get(DiskPoolModel.class).save(used);
                Machine machine = new Machine();
                if ("foreign".equals(helper)) {
                    machine.foreign = "1 0badc0de:0badc0de:0badc0de:0badc0de md127";
                } else if ("mdadm".equals(helper)) {
                    machine.missing = "mdadm";
                } else {
                    machine.refusing = helper;
                }
                assertThat(said(new DiskPools(sizing).preview(server, request, machine))).as(row)
                    .isEqualTo(request.name() + " cannot be made: " + refusal);
                assertThatThrownBy(() -> new DiskPools(sizing).make(server, request, machine, DiskPools.Progress.NONE))
                    .as(row + ": the making refuses the same, touching nothing")
                    .isInstanceOfAny(Violations.class, DomainRefusal.class);
                assertThat(machine.calls).as(row + ": only read").allMatch(call -> call.startsWith("pool-read "));
            } finally {
                HardDeletes.row(Models.get(HostModel.class), server);
            }
        });
    }

    /** Every step boundary of a making of two built parts. */
    static Stream<String> makingBoundaries() {
        return DiskPoolWorks.making(2).stream().map(DiskPoolSteps.Step::token);
    }

    @ParameterizedTest(name = "cut before {0}")
    @MethodSource("makingBoundaries")
    void aMakingCutAtABoundaryIsFinishedWhileItsDrivesAreThere(String reached) {
        Map<String, Object> plan = Map.of("drives", List.of(Map.of("serial", "D1"), Map.of("serial", "D2"),
            Map.of("serial", "D3"), Map.of("serial", "D4"), Map.of("serial", "D5")));
        // 1. Every drive there: finished (by every step again, each asking the machine first).
        assertThat(DiskPoolSteps.decide("forward", "make", reached, plan, List.of("D5", "D4", "D3", "D2", "D1", "D6")))
            .as("1: finished").isEqualTo(DiskPoolSteps.Decision.FINISH);
        // 2. A drive gone, a journal already taking back, or a step this build does not know: taken back.
        assertThat(DiskPoolSteps.decide("forward", "make", reached, plan, List.of("D1", "D2", "D4", "D5")))
            .as("2: a drive gone").isEqualTo(DiskPoolSteps.Decision.TAKE_APART);
        assertThat(DiskPoolSteps.decide("undo", "make", reached, plan, List.of("D1"))).as("2: taking back goes on")
            .isEqualTo(DiskPoolSteps.Decision.TAKE_APART);
        assertThat(DiskPoolSteps.decide("forward", "make", reached + "x", plan, List.of("D1")))
            .as("2: an unknown step").isEqualTo(DiskPoolSteps.Decision.TAKE_APART);
    }

    /** Every step boundary of a replacement of a drive in two built parts, rebuilt and swapped. */
    static Stream<String> replacingBoundaries() {
        return Stream.concat(DiskPoolWorks.replacing(false, List.of(2, 1)).stream(),
            DiskPoolWorks.replacing(true, List.of(1, 2)).stream()).map(DiskPoolSteps.Step::token).distinct();
    }

    @ParameterizedTest(name = "cut before {0}")
    @MethodSource("replacingBoundaries")
    void aReplacementCutAtABoundaryGoesOnWhileItsNewDriveIsThere(String reached) {
        Map<String, Object> plan = Map.of("old", "D1", "with", "D6");
        // 1. The new drive there: it goes on; never taken apart, whatever else is gone (the parts hold data).
        assertThat(DiskPoolSteps.decide("forward", "replace", reached, plan, List.of("D6", "D2")))
            .as("1: goes on").isEqualTo(DiskPoolSteps.Decision.FINISH);
        // 2. The new drive gone: dropped where it stands; a step or work this build does not know: held for a person.
        assertThat(DiskPoolSteps.decide("forward", "replace", reached, plan, List.of("D1", "D2")))
            .as("2: its new drive gone").isEqualTo(DiskPoolSteps.Decision.DROP);
        assertThat(DiskPoolSteps.decide("forward", "replace", reached + "x", plan, List.of("D6")))
            .as("2: an unknown step").isEqualTo(DiskPoolSteps.Decision.HOLD);
        assertThat(DiskPoolSteps.decide("forward", "grow" + reached.length(), reached, plan, List.of("D6")))
            .as("2: an unknown work").isEqualTo(DiskPoolSteps.Decision.HOLD);
    }

    /**
     * 1. A pool of five drives, two of its four parts built. 2. Adding a drive is refused in words when it is a
     *    member already, when none is named. 3. The preview of adding D8: what the pool has now and once grown, the
     *    parts built first and those moved. 4. The growth cut by power before part 2 moves: its journal names it.
     *    5. The next contacts go on, a move LVM still makes said as how far it is, then finish: the new parts built
     *    six wide first, then each built part moved aside before it is made anew over six (never stopped while LVM
     *    uses it), the filesystem grown last. 6. With every part built, the next addition needs room for its first
     *    move: the filesystem cannot give it, and the preview says how much is missing. 7. A pool with a part short
     *    of a member does not grow.
     */
    @Test
    void aPoolGrowsOntoAnAddedDrivePartByPart() {
        Db.run(APP.database(), () -> {
            Row server = server();
            try {
                Machine machine = new Machine();
                DiskPools pools = new DiskPools(SMALL);
                DiskPoolGrowth growth = new DiskPoolGrowth(pools);

                // 1. Made: four parts planned, two built.
                pools.make(server, TANK, machine, DiskPools.Progress.NONE);
                Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
                machine.allow("D8");
                machine.allow("D7");

                // 2. Refused in words, nothing touched.
                assertThat(said(growth.preview(server, new DiskPools.Request("tank", List.of("D1"), List.of()),
                    machine))).as("step 2: a member").isEqualTo("tank cannot grow: The drive D1 belongs to a disk"
                        + " pool already.");
                assertThat(said(growth.preview(server, new DiskPools.Request("tank", List.of(), List.of()),
                    machine))).as("step 2: no drive").isEqualTo("tank cannot grow: Name at least one drive to add to"
                        + " tank.");

                // 3. The preview: now and once grown, the parts built first and those moved.
                DiskPools.Request d8 = new DiskPools.Request("tank", List.of("D8"), List.of());
                assertThat(said(growth.preview(server, d8, machine))).as("step 3: the plan")
                    .startsWith("tank: D8 joins. Now 3.2 GB usable, 4.3 GB once grown; 2 parts are built at the new"
                        + " width first, then 2 built parts are moved aside one at a time and made anew over more"
                        + " drives, and the filesystem grows last.");

                // 4. The power is cut before part 2 moves: the journal waits there.
                machine.calls.clear();
                machine.cutAt = "pool-volume tank move 2";
                assertThatThrownBy(() -> growth.add(server, d8, machine, DiskPools.Progress.NONE))
                    .as("step 4: cut").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).contains(" stopped answering"));
                assertThat(Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID))
                    .get(DiskPoolJournalModel.STEP)).as("step 4: the journal names the move").isEqualTo("move:2");

                // 5. The next contacts: LVM still moving part 2 is said as how far; then it ends, grown.
                machine.cutAt = null;
                machine.answering = true;
                assertThat(said(pools.settle(server, machine).get(0))).as("step 5: still moving")
                    .isEqualTo("Part 2: 0% done");
                assertThat(said(pools.settle(server, machine).get(0))).as("step 5: grown")
                    .startsWith("tank grew onto D8: ");
                List<String> order = new ArrayList<>();
                for (String call : machine.calls) {
                    if (call.matches("pool-(part|volume) tank (make|remove|move|join|shrink|extend) .*")) {
                        order.add(call);
                    }
                }
                assertThat(order).as("step 5: built first, each part moved before it is made anew, grown last")
                    .startsWith("pool-part tank make 3 U D1 D2 D3 D4 D5 D8 @build:3",
                        "pool-volume tank join 3 U @build:3", "pool-part tank make 4 U D1 D2 D3 D4 D5 D8 @build:4",
                        "pool-volume tank join 4 U @build:4", "pool-volume tank move 1 U @move:1",
                        "pool-volume tank move 1 U @move:1", "pool-part tank remove 1 U D1 D2 D3 D4 D5 @remake:1",
                        "pool-part tank make 1 U D1 D2 D3 D4 D5 D8 @remake:1", "pool-volume tank join 1 U @remake:1")
                    .endsWith("pool-part tank remove 2 U D1 D2 D3 D4 D5 @remake:2",
                        "pool-part tank make 2 U D1 D2 D3 D4 D5 D8 @remake:2", "pool-volume tank join 2 U @remake:2",
                        "pool-volume tank extend 4 U @grow:4");
                assertThat(members(pool)).as("step 5: every part over six drives").allSatisfy(part ->
                    assertThat(part).containsExactlyInAnyOrder("D1", "D2", "D3", "D4", "D5", "D8"));
                assertThat(Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)))
                    .as("step 5: no journal left").isNull();

                // 6. Every part built: the next first move needs room the filesystem gives back first, said as one
                //    more sentence after the plan's last (never ".."); where it cannot give it, the growth is refused.
                assertThat(said(growth.preview(server, new DiskPools.Request("tank", List.of("D7"), List.of()),
                    machine))).as("step 6: the room given back, its own sentence").doesNotContain("..")
                    .contains(". The filesystem first gives back ")
                    .endsWith(" to make room for the first move, and takes it back at the end.");
                machine.fsMin = 4294967296L;
                assertThat(said(growth.preview(server, new DiskPools.Request("tank", List.of("D7"), List.of()),
                    machine))).as("step 6: short of room").startsWith("tank cannot grow: The first move needs ")
                    .endsWith(" more free space in the filesystem of tank: free that much first.");

                // 7. A part short of a member: no growth.
                machine.fsMin = 0L;
                machine.pull("D2");
                pools.observe(server, machine);
                assertThat(said(growth.preview(server, new DiskPools.Request("tank", List.of("D7"), List.of()),
                    machine))).as("step 7: degraded").contains("Part 1 of tank must be whole and idle before the"
                        + " pool grows.");
            } finally {
                HardDeletes.row(Models.get(HostModel.class), server);
            }
        });
    }

    /**
     * A spare reserve over the user's shape: a lower slice of six drives and an upper one of four. 1. Made of five
     *    drives and grown onto a sixth, every part built; the read costs the same statements with two parts as with
     *    eight. 2. Refused in words while the pool is busy. 3. The reserve switched on: the filesystem gives back
     *    what one failure would leave no room for. 4. A drive pulled: the rebuild onto the reserve starts by itself
     *    at that look, and ONE alert says so. 5. The next contacts finish it: the parts of six made anew over five,
     *    those of four (three left) emptied and given back, never one stopped before LVM let go of it; two drives may
     *    fail again and the reserve is used up, said once more by one alert. 6. Off again: its space comes back.
     *    7. On again over the five drives left, and D10 pulled: its rebuild onto the reserve starts. 8. D11 pulled
     *    during it: the next contact drops the rebuild where it stands, nothing more is started, no drive may fail
     *    now (one alert at error level), and the reserve says it takes one failed drive only, with how many are gone.
     *    9. D2 pulled too: the reserve says three drives are missing.
     */
    @Test
    void aSpareReserveRebuildsAFailedDriveByItself() {
        Db.run(APP.database(), () -> {
            Row server = server();
            try {
                Machine machine = new Machine();
                for (String serial : List.of("D2", "D9", "D10", "D11")) {
                    machine.allow(serial);
                }
                DiskPools pools = new DiskPools(SMALL);
                String key = String.valueOf((Object) server.get(HostModel.ID));

                // 1. Made over five drives (two parts built), grown onto D2: every part of both slices built.
                pools.make(server, new DiskPools.Request("tank", List.of("D1", "D5", "D9", "D10", "D11"),
                    List.of("D5")), machine, DiskPools.Progress.NONE);
                Row pool = Models.get(DiskPoolModel.class).findNamed(server.get(HostModel.ID), "tank");
                DatasourceProbe.Statements twoParts = readStatements(key);
                new DiskPoolGrowth(pools).add(server, new DiskPools.Request("tank", List.of("D2"), List.of()),
                    machine, DiskPools.Progress.NONE);
                assertThat(members(pool).stream().map(List::size).toList()).as("step 1: six and four wide")
                    .containsExactly(6, 6, 6, 6, 4, 4, 4, 4);
                twoParts.requireFlat(readStatements(key), "step 1: the read costs the same with eight parts as with two");

                // 3. On: what one failure leaves is kept, the rest given back by the filesystem first.
                assertThat(said(pools.reserve(server, "tank", true, true, machine))).as("step 3: the preview")
                    .startsWith("tank keeps a spare reserve of 4 GB: 2.4 GB of its 6.4 GB are usable")
                    .endsWith("Its filesystem gives back 4 GB first.");
                machine.calls.clear();
                pools.reserve(server, "tank", true, false, machine);
                assertThat(machine.calls).as("step 3: shrunk to what one failure leaves")
                    .contains("pool-volume tank shrink 2403336192 @-");
                assertThat(health(pool)).as("step 3: kept").isEqualTo("healthy Healthy: two drives may fail. A spare"
                    + " reserve is kept: a failed drive is rebuilt onto it by itself.");

                // 4. D9 pulled: the rebuild onto the reserve starts at once, the emptiest parts (the upper ones) first.
                machine.pull("D9");
                machine.calls.clear();
                pools.observe(server, machine);
                assertThat(machine.calls).as("step 4: started at this look")
                    .contains("pool-volume tank move 5 U @narrow_move:5");
                assertThat(health(pool)).as("step 4: rebuilding, one more may fail").isEqualTo("degraded Your data is"
                    + " safe; one more drive may fail. The drive D9 is missing; its bay is not known. It is being"
                    + " rebuilt onto its reserve by itself.");
                assertThat(latch(server)).as("step 4: one alert").isEqualTo("degraded");

                // 2. Busy meanwhile.
                assertThatThrownBy(() -> pools.reserve(server, "tank", false, true, machine))
                    .as("step 2: busy").isInstanceOf(Violations.class);

                // 5. The next contacts finish it; nothing stopped while LVM still used it.
                String last = "";
                for (int contact = 0; contact < 20 && !last.startsWith("tank is rebuilt"); contact++) {
                    List<Microcopy> settled = pools.settle(server, machine);
                    last = settled.isEmpty() ? "nothing settled" : said(settled.get(0));
                }
                assertThat(last).as("step 5: finished").isEqualTo("tank is rebuilt onto its reserve without D9: two"
                    + " drives may fail again");
                assertThat(machine.calls).as("step 5: an upper part given back, a lower one made anew over five")
                    .anySatisfy(call -> assertThat(call).startsWith("pool-part tank remove 5 U ").endsWith("@retire:5"))
                    .anySatisfy(call -> assertThat(call).startsWith("pool-part tank make 1 U ").doesNotContain("D9")
                        .endsWith("@narrow:1"));
                List<String> order = new ArrayList<>();
                for (String call : machine.calls) {
                    if (call.matches("pool-(part|volume) tank (remove|move) 6 .*")) {
                        order.add(call.replaceAll(" [A-Z0-9 ]*@", " @"));
                    }
                }
                assertThat(order).as("step 5: part 6 leaves LVM before it is stopped")
                    .containsSubsequence("pool-volume tank move @narrow_move:6", "pool-part tank remove @retire:6");
                assertThat(members(pool)).as("step 5: no part lists D9")
                    .allSatisfy(part -> assertThat(part).doesNotContain("D9"));
                assertThat(health(pool)).as("step 5: protected again, the reserve used up")
                    .startsWith("healthy Healthy: two drives may fail. The reserve is used up: add a drive to have one"
                        + " again (");
                assertThat(latch(server)).as("step 5: one alert again").isEqualTo("healthy");

                // 6. Off: the space comes back.
                machine.calls.clear();
                assertThat(said(pools.reserve(server, "tank", false, false, machine))).as("step 6: off")
                    .startsWith("tank keeps no spare reserve: ");
                assertThat(machine.calls).as("step 6: the volume grows again")
                    .anySatisfy(call -> assertThat(call).startsWith("pool-volume tank extend 4 U"));

                // 7. On again over the five left; D10 pulled: its rebuild onto the reserve starts.
                pools.reserve(server, "tank", true, false, machine);
                machine.pull("D10");
                pools.observe(server, machine);
                assertThat(health(pool)).as("step 7: rebuilding").contains("It is being rebuilt onto its reserve by"
                    + " itself.");

                // 8. D11 pulled during it: dropped where it stands, nothing more started, no drive may fail now.
                machine.pull("D11");
                machine.calls.clear();
                assertThat(said(pools.settle(server, machine).get(0))).as("step 8: dropped")
                    .isEqualTo("The rebuild of tank onto its reserve stopped: 2 drives are gone. What it made anew"
                        + " stays; the rest waits for a person to replace a drive");
                pools.observe(server, machine);
                assertThat(machine.calls).as("step 8: no part made anew after the second loss")
                    .noneSatisfy(call -> assertThat(call).matches("pool-part tank make .*"));
                assertThat(Models.get(DiskPoolJournalModel.class).findByPoolId(pool.get(DiskPoolModel.ID)))
                    .as("step 8: no rebuild open").isNull();
                assertThat(health(pool)).as("step 8: what the pool says")
                    .startsWith("unprotected No drive may fail now: do not pull any drive. ")
                    .contains("The drive D10 is missing").contains("The drive D11 is missing")
                    .endsWith("The reserve takes one failed drive only and 2 drives are missing: replace all of them"
                        + " but one and the last is rebuilt onto the reserve by itself.");
                assertThat(latch(server)).as("step 8: one alert at error level").isEqualTo("unprotected");

                // 9. D2 pulled too: the reserve counts the three drives missing, never "the other".
                machine.pull("D2");
                pools.observe(server, machine);
                assertThat(health(pool)).as("step 9: three missing")
                    .contains("The reserve takes one failed drive only and 3 drives are missing: replace all of them"
                        + " but one and the last is rebuilt onto the reserve by itself.");
            } finally {
                HardDeletes.row(Models.get(HostModel.class), server);
            }
        });
    }

    /**
     * A pool of drives as they are (FO184): 1. Judged in words before anything is touched: a drive not allowed, one
     *    that is not Btrfs, one holding a snapshot named; only read. 2. The preview on a machine without mergerfs: the
     *    drives, how long they take to mount, what making installs first, the top folders and who writes them, the one
     *    folder and its groups, the paths on two drives, the files beside the folders. 3. Made: its programs installed
     *    first through the helper, then adopted and joined, its members in the asked order, its area of the join's
     *    kind, ONE shared folder with its own group and its inner group, healthy; its run walks its type's stages
     *    alone. 4. A verb its type does not offer is refused both ways. 5. A drive away: closed, ONE alert naming it,
     *    its apps' starts refused in the pool's words. 6. Opened without it only with its label typed: degraded, the
     *    drive left out. 7. Back: joined again last, the paths on two drives counted, healthy again and said so.
     *    8. A drive holding folders at its root, outside the pool's folder: never healthy, said with the drive.
     */
    @Test
    void aPoolOfDrivesAsTheyAreIsJudgedJoinedClosedAndOpenedWithout() throws Exception {
        // The folder is made, grouped and shared by the folders' own operations on a fake host, its ledger holding
        // the number the drives' top folder carries, as the helper's claim reads it off the folder.
        FakeHostVolumes.install();
        FakeHostVolumes.SHARED_GROUPS.put(SERVER, new LinkedHashMap<>(Map.of("/srv/pool/tardis/shared/tardis",
            8002)));
        Db.run(APP.database(), () -> {
            Row server = server();
            try {
                DiskPools pools = new DiskPools(SMALL);
                JoinMachine machine = new JoinMachine();

                // 1. Refused in words, nothing touched: only the drives allowed at install are read.
                DiskPools.Request wrong = new DiskPools.Request("tardis", List.of("D1", "D4", "D5", "D7"), List.of(),
                    "joined");
                assertThat(said(pools.preview(server, wrong, machine))).as("step 1: every refusal, in words")
                    .isEqualTo("tardis cannot be made: The drive D7 was not allowed for a disk pool when the server was"
                        + " installed (install-host.sh --pool-drive). The drive D4 holds 1 snapshot, snap-2024: in a"
                        + " pool it would show as a folder and count its files twice. Remove it, then take the drive."
                        + " The drive D5 holds ext4, not Btrfs.");
                assertThat(machine.calls).as("step 1: only read").containsExactly("pool-join tardis read D1 D4 D5");

                // 2. The preview of three drives on a machine without mergerfs yet: whole disk, partition 1, a label,
                //    and what making it installs first; nothing touched, nothing installed.
                machine.calls.clear();
                machine.lacking.addAll(List.of("mergerfs", "fusermount3"));
                DiskPools.Request tardis = new DiskPools.Request("tardis", List.of("D1", "D2", "D3"), List.of(),
                    "joined");
                String preview = said(pools.preview(server, tardis, machine));
                assertThat(preview).as("step 2: the preview")
                    .startsWith("tardis: 3 drives as one pool of 6.4 GB: 3.3 GB used, 3.1 GB free. Nothing is"
                        + " touched"
                        + " yet.")
                    .contains("Each drive is mounted in turn; a large, nearly full one can take minutes.")
                    .contains("Protects against nothing: a lost drive loses the files on it.")
                    .contains("D1 (botany, ").contains("D2 (no label, ").contains("D3 (argon, ")
                    // The read's one walk sums what each top folder holds on every drive.
                    .contains("videos (2.1 GB, written by group 8002)")
                    .contains("downloads (400 MB, written by anyone)")
                    .contains("audio (300 MB, written by group 8003)").contains("roel (450 MB, written by anyone)")
                    .doesNotContain("not known without reading every file")
                    .contains("Making it first installs mergerfs, fusermount3 on pool-journey. They become one shared"
                        + " folder, tardis: its group of writers is 8002; apps that write also run in 8003. The files"
                        + " keep their owners and rights.")
                    .contains("3 paths are on two drives with different content: the drive higher in the list shows.")
                    // (I1a) Every number of the shared window owning a top folder, as its user or its group, is said
                    // taken: 8001 is a user only (Jellyfin's on Gobelijn), and no new folder on it is ever given it.
                    .contains("Numbers already owning its top folders, which no new folder on it is given as its"
                        + " group: 8001, 8002, 8003, 8007.")
                    .endsWith("1 file lies beside the folders (key.pub): it stays on its drive; no app sees it.");
                assertThat(machine.calls).as("step 2: only read").containsExactly("pool-join tardis read D1 D2 D3");

                // 2b. Read as the make page and server_pool_set's read do: every drive a pool may take walked once and
                //     the reading kept; the server's read names it, and a preview naming it is the same plan with
                //     nothing read or looked at again. A reading by another name is gone, said so.
                machine.calls.clear();
                Microcopy read = JoinedPoolType.readCandidates(server, machine, new DiskPools.Progress() {
                    @Override
                    public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
                    }

                    @Override
                    public boolean stopRequested() {
                        return false;
                    }
                });
                assertThat(said(read)).as("step 2b: read, nothing touched")
                    .isEqualTo("6 drives of pool-journey read; nothing was touched");
                assertThat(machine.calls).as("step 2b: one walk over every drive a pool may take")
                    .containsExactly("pool-join probe read D1 D2 D3 D4 D5 D6");
                String reading = Objects.requireNonNull(JoinedPoolReadings.of(server), "step 2b: kept").token();
                assertThat(readLines(server)).as("step 2b: the server's read names the reading")
                    .filteredOn(line -> line.startsWith("pool drives read: ")).singleElement().asString()
                    .contains(": D1 D2 D3 D4 D5 D6; ").endsWith(" names this reading as " + reading);
                machine.calls.clear();
                assertThat(said(pools.preview(server, new DiskPools.Request("tardis", List.of("D1", "D2", "D3"),
                        List.of(), "joined", reading), machine)))
                    .as("step 2b: THE ASSERTION, the plan of the kept reading, as the walk said it").isEqualTo(preview);
                assertThat(machine.calls).as("step 2b: nothing read or looked at again").isEmpty();
                assertThat(said(pools.preview(server, new DiskPools.Request("tardis", List.of("D1", "D2", "D3"),
                        List.of(), "joined", "another"), machine)))
                    .as("step 2b: a reading by another name").isEqualTo("tardis cannot be made: The drives were read"
                        + " again since, or their reading is gone: read the drives, then make the pool.");

                // 3. Made: its programs installed first through the helper, as Install what is missing would; then
                //    joined in the asked order, the area of the join's kind, one shared folder, healthy; its run walks
                //    its type's own stages, and the run the panel or a tool starts names no other type's.
                machine.calls.clear();
                List<String> stages = new ArrayList<>();
                DiskPools.Made made = pools.make(server, tardis, machine, new DiskPools.Progress() {
                    @Override
                    public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
                        stages.add("done " + stage);
                    }

                    @Override
                    public void stepSkipped(@NonNull String stage) {
                        stages.add("skipped " + stage);
                    }

                    @Override
                    public boolean stopRequested() {
                        return false;
                    }
                });
                assertThat(machine.calls).as("step 3: the missing programs installed before anything else")
                    .startsWith("programs-install mergerfs fusermount3");
                assertThat(machine.lacking).as("step 3: none lacking").isEmpty();
                assertThat(stages).as("step 3: its own stages, each once, in their order, every one done")
                    .containsExactlyElementsOf(DiskPoolWorks.ADOPT.stages().stream().map(stage -> "done " + stage)
                        .toList());
                assertThat(runSteps("joined")).as("step 3: the run of a making of drives as they are walks its stages"
                    + " alone").containsExactlyElementsOf(DiskPoolWorks.ADOPT.stages())
                    .doesNotContain("claim", "parts", "volume");
                assertThat(runSteps("raid6")).as("step 3: a RAID 6 making walks its own")
                    .containsExactlyElementsOf(DiskPoolWorks.MAKE.stages());
                assertThat(said(made.words())).as("step 3: made")
                    .isEqualTo("tardis is made on pool-journey: its drives are joined at /srv/pool/tardis, every file"
                        + " where it was");
                assertThat(machine.calls).as("step 3: read, adopted, then read back")
                    .contains("pool-join tardis read D1 D2 D3", "pool-join tardis adopt tardis 8002 "
                        + JoinMachine.U1 + " " + JoinMachine.U2 + " " + JoinMachine.U3);
                assertThat(FakeHostVolumes.SEEN).as("step 3: the folder claims its group and is shared with it")
                    .contains("group /srv/pool/tardis/shared/tardis 8002", "share /srv/pool/tardis/shared/tardis 8002");
                Row pool = made.pool();
                assertThat(pool.get(DiskPoolModel.TYPE) + " " + pool.get(DiskPoolModel.STATE) + " "
                    + pool.get(DiskPoolModel.HEALTH) + " " + pool.get(DiskPoolModel.CONFLICTS))
                    .as("step 3: ready and healthy").isEqualTo("joined ready healthy 3");
                assertThat(joinMembers(pool)).as("step 3: the members in the join's order")
                    .containsExactly("1 D1 0 botany in", "2 D2 1 - in", "3 D3 0 argon in");
                Row folder = Models.get(SharedFolderModel.class).findNamed(server.get(HostModel.ID), "tardis");
                assertThat(folder.get(SharedFolderModel.GROUP_ID) + " " + folder.get(SharedFolderModel.INNER_GROUPS))
                    .as("step 3: one folder, its own group and its inner group").isEqualTo("8002 [8003]");
                assertThat(StorageAreas.of(server).stream().filter(area -> area.root().equals("/srv/pool/tardis"))
                    .map(area -> area.kind().token()).toList()).as("step 3: the area of the join's kind")
                    .containsExactly("hohenheim:joined_drives");
                assertThatThrownBy(() -> Models.get(SharedFolderModel.class).delete(folder))
                    .as("step 3: its folder goes only with the pool").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).isEqualTo("tardis holds the files of"
                        + " the drives of the pool tardis: take the pool apart to let it go; the drives keep their"
                        + " files"));
                assertThat(Models.get(SharedGroupReleaseModel.class).find().noCache()
                    .where(SharedGroupReleaseModel.SERVER_ID.eq(server.get(HostModel.ID))).all())
                    .as("step 3: and nothing is left pending").isEmpty();

                // 4. A verb its type does not offer, both ways.
                assertThatThrownBy(() -> pools.reserve(server, "tardis", true, true, machine))
                    .as("step 4: no reserve on a pool of drives as they are").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).isEqualTo(
                        "tardis is a pool of the kind Drives as they are, which offers no spare reserve"));
                Row tank = DiskPools.newPool(server, "tank", Objects.requireNonNull(DiskPoolTypes.ofToken("raid6")));
                tank.set(DiskPoolModel.PART_MIB, 0L);
                tank.set(DiskPoolModel.JOURNAL_MIB, 0L);
                tank.set(DiskPoolModel.STATE, DiskPools.State.READY.token());
                Models.get(DiskPoolModel.class).save(tank);
                assertThatThrownBy(() -> pools.openWithout(server, "tank", "D1", "D1", true, machine))
                    .as("step 4: no opening without a drive on a RAID 6 pool").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).isEqualTo(
                        "tank is a pool of the kind Protected, which offers no opening without a drive"));
                HardDeletes.row(Models.get(DiskPoolModel.class), tank);

                // 5. D3 (argon) away: closed, one alert naming it, an app's start refused in the pool's words.
                machine.away.add(JoinMachine.U3);
                machine.calls.clear();
                pools.observe(server, machine);
                pool = Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID));
                assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH))
                    .as("step 5: closed").isEqualTo("not_mounted faulted");
                assertThat(machine.calls).as("step 5: the join closed").contains("pool-join tardis close");
                assertThat(latchOf(server, "tardis")).as("step 5: one latch").isEqualTo("faulted");
                assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server)))
                    .as("step 5: one attention item naming the drive").singleElement()
                    .satisfies(trouble -> assertThat(said(trouble.words())).startsWith("Closed: argon is not there"
                        + " since ").contains("Put the drive back: serial D3. The apps that use tardis wait"));
                assertThat(said(Objects.requireNonNull(DiskPools.placeAway(server, "/srv/pool/tardis"))))
                    .as("step 5: what an app's start is refused with")
                    .isEqualTo("tardis is closed: one of its drives is not there");

                // 6. Opened without it only with its label typed: degraded, the drive left out.
                assertThatThrownBy(() -> pools.openWithout(server, "tardis", "D3", "D3", false, machine))
                    .as("step 6: its label, not its serial").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused)).isEqualTo(
                        "Type argon to open tardis without it"));
                assertThat(said(pools.openWithout(server, "tardis", "D3", null, true, machine)))
                    .as("step 6: the preview").startsWith("Open tardis without argon: the apps start and find its"
                        + " files gone").endsWith("Type argon to open without it.");
                machine.calls.clear();
                assertThat(said(pools.openWithout(server, "tardis", "D3", "argon", false, machine)))
                    .as("step 6: opened").isEqualTo("tardis is open without argon: its files are missing until it is"
                        + " back, and then it joins again by itself");
                assertThat(machine.calls).as("step 6: joined without it")
                    .contains("pool-join tardis open " + JoinMachine.U1 + " " + JoinMachine.U2);
                pool = Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID));
                assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH))
                    .as("step 6: open, degraded").isEqualTo("ready degraded");
                assertThat(DiskPools.placeAway(server, "/srv/pool/tardis")).as("step 6: apps may start").isNull();

                // 7. Back: joined again last, the paths on two drives counted, healthy and said so.
                machine.away.clear();
                machine.conflicts = 4;
                machine.calls.clear();
                pools.observe(server, machine);
                pool = Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID));
                assertThat(machine.calls).as("step 7: joined last, counted").contains("pool-join tardis open "
                    + JoinMachine.U1 + " " + JoinMachine.U2 + " " + JoinMachine.U3, "pool-join tardis conflicts "
                    + JoinMachine.U1 + " " + JoinMachine.U2 + " " + JoinMachine.U3);
                assertThat(joinMembers(pool)).as("step 7: argon numbered last")
                    .containsExactly("1 D1 0 botany in", "2 D2 1 - in", "4 D3 0 argon in");
                assertThat(pool.get(DiskPoolModel.HEALTH) + " " + pool.get(DiskPoolModel.CONFLICTS))
                    .as("step 7: healthy, the paths counted").isEqualTo("healthy 4");
                assertThat(readLines(server)).as("step 7: the read says the pool, its drives and its folder")
                    .anySatisfy(line -> assertThat(line).startsWith("pool tardis: Mounted at /srv/pool/tardis. Ready."
                        + " Healthy: all 3 drives are there. argon is back in tardis since ")
                        .contains("Shared folders: tardis.").contains("D3 (argon, there, ")
                        .contains("4 paths are on two drives with different content"));

                // 8. D2 back with two of its top folders at its root (its moves lost with it before they were
                //    written): the look says so and the pool never reads healthy; moved in again, healthy.
                machine.outside.put(JoinMachine.U2, 2);
                pools.observe(server, machine);
                pool = Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID));
                assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH))
                    .as("step 8: open, never healthy").isEqualTo("ready degraded");
                assertThat(readLines(server)).as("step 8: the read names the drive and what does not show")
                    .anySatisfy(line -> assertThat(line).startsWith("pool tardis: Mounted at /srv/pool/tardis. Ready."
                        + " 2 folders lie at the root of the drive D2, outside the folder of tardis: their files do not"
                        + " show in tardis, and nothing on the drive is lost.").doesNotContain("joins again"));
                assertThat(DiskPools.troubled(Map.of((Integer) server.get(HostModel.ID), server)))
                    .as("step 8: one attention item saying so").singleElement()
                    .satisfies(trouble -> assertThat(said(trouble.words())).startsWith("2 folders lie at the root"));
                machine.outside.clear();
                pools.observe(server, machine);
                assertThat((String) Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID))
                    .get(DiskPoolModel.HEALTH)).as("step 8: healthy again").isEqualTo("healthy");

                // 9. (Gobelijn 2026-12-16) Open, its units written by an older helper without their mount time limit:
                //    the first look of a process whose helper is level writes them again in the join's order, never
                //    a mount verb; the next look of that process asks nothing, and a later process finding them
                //    carrying the text writes nothing.
                machine.unitsCurrent = false;
                JoinedPoolType.forgetUnitsLevelForTest();
                machine.calls.clear();
                pools.observe(server, machine);
                assertThat(machine.calls).as("step 9: the units written again, no mount touched")
                    .contains("pool-join tardis units " + JoinMachine.U1 + " " + JoinMachine.U2 + " " + JoinMachine.U3)
                    .noneMatch(call -> call.startsWith("pool-join tardis open") || call.equals("pool-join tardis close")
                        || call.startsWith("pool-join tardis adopt") || call.startsWith("pool-join tardis release"));
                assertThat(machine.unitsWritten).as("step 9: written once").isEqualTo(1);
                machine.calls.clear();
                pools.observe(server, machine);
                assertThat(machine.calls).as("step 9: asked once a process")
                    .noneMatch(call -> call.startsWith("pool-join tardis units"));
                JoinedPoolType.forgetUnitsLevelForTest();
                pools.observe(server, machine);
                assertThat(machine.unitsWritten).as("step 9: units carrying the text are not written again")
                    .isEqualTo(1);
                assertThat((String) Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID))
                    .get(DiskPoolModel.STATE)).as("step 9: open throughout").isEqualTo("ready");
            } finally {
                HardDeletes.row(Models.get(HostModel.class), server);
                FakeHostVolumes.uninstall();
            }
        });
    }

    /**
     * The checks of a pool of drives as they are (design D1 section 4 HEALTH, board FO184 10), on the journey's
     * machine; the scrub itself, its unit and the kernel's lines are proven in JoinedPoolLiveTest. 1. Made, nothing
     * checked: the hourly run starts the first drive's check and only it; the read says it. 2. Followed while it runs:
     * its share read kept, no second drive beside it, an operator's check of another refused in words. 3. It ends
     * having found one file damaged under two names: recorded with the counters it ended at, the pool degraded with one
     * alert and one error item naming the file, the next drive started in the same run. 4. Its operator stops that
     * one: its words, then the next drive due starts, never the stopped one. 5. The pool closed while a check runs:
     * that check unfinished, nothing starts or is started on request while closed; open again, nothing is due. 6. A
     * month later every drive is due: the one over its temperature limit and the one close to it do not start and
     * their lines say why, the cooler one starts in their place (its operator stops it); cooled, the first drive is due
     * again: a check a restart of the machine cut is resumed, never started anew; its clean end makes the pool healthy
     * and its alert recovered. 7. A drive's counters grown since: degraded and
     * said, its filesystem raising nothing of its own. 8. The attention list and the read cost the same with another
     * pool of four drives.
     */
    @Test
    void aPoolOfDrivesAsTheyAreChecksOneDriveAtATimeAndNamesTheFilesItFound() throws Exception {
        FakeHostVolumes.install();
        FakeHostVolumes.SHARED_GROUPS.put(SERVER, new LinkedHashMap<>(Map.of("/srv/pool/tardis/shared/tardis",
            8002)));
        Db.run(APP.database(), () -> {
            Row server = server();
            int serverId = server.get(HostModel.ID);
            String key = String.valueOf(serverId);
            try {
                DiskPools pools = new DiskPools(SMALL);
                JoinMachine machine = new JoinMachine();
                Row pool = pools.make(server, new DiskPools.Request("tardis", List.of("D1", "D2", "D3"), List.of(),
                    "joined"), machine, DiskPools.Progress.NONE).pool();

                // 1. The first drive's check, alone.
                machine.calls.clear();
                assertThat(DiskPools.runDue(server, machine, Now.instant())).as("step 1: the first drive")
                    .containsExactly("tardis check D1");
                assertThat(machine.calls).as("step 1: started on the machine")
                    .containsExactly("pool-check tardis scrub " + JoinMachine.U1 + " start");
                assertThat(readLines(server)).as("step 1: the read says it").anySatisfy(line -> assertThat(line)
                    .startsWith("pool tardis: ").contains("D1 (botany, there, ").contains(", being checked since ")
                    .contains(", 0% read)").contains("D2 (no label, there, ").contains(", never checked)")
                    .doesNotContain("Last checks"));

                // 2. Followed: its share read kept, nothing else started; another drive's check refused.
                machine.scrubs.get(JoinMachine.U1).percent = 41;
                machine.calls.clear();
                assertThat(DiskPools.runDue(server, machine, Now.instant())).as("step 2: still checking")
                    .containsExactly("tardis checking D1");
                assertThat(machine.calls).as("step 2: only read")
                    .containsExactly("pool-check tardis scrub " + JoinMachine.U1 + " status");
                assertThat(member(pool, "D1").get(DiskPoolMemberModel.CHECK_PERCENT)).as("step 2: its share read")
                    .isEqualTo(41);
                assertThatThrownBy(() -> pools.check(server, "tardis", "D2", machine))
                    .as("step 2: one drive at a time").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused))
                        .startsWith("One drive is checked at a time: botany is being checked since ")
                        .endsWith(". Stop that check first, or wait until it ends."));

                // 3. It ends: one file damaged under two names; the pool degraded, one alert, one error item naming
                //    the file; the next drive started in the same run.
                machine.kernel.put(JoinMachine.U1, "BTRFS error (device sda): unable to fixup (regular) error at"
                    + " logical 14680064 on dev /dev/sda physical 14680064\n"
                    + "BTRFS warning (device sda): checksum error at logical 14680064 on dev /dev/sda, physical"
                    + " 14680064, root 5, inode 261, offset 1048576, length 4096, links 2 (path:"
                    + " shared/tardis/videos/film.mkv)\n"
                    + "BTRFS warning (device sda): checksum error at logical 14680064 on dev /dev/sda, physical"
                    + " 14680064, root 5, inode 261, offset 1048576, length 4096, links 2 (path:"
                    + " shared/tardis/downloads/film.mkv)\n");
                machine.counters.put(JoinMachine.U1, 3L);
                machine.finish(1);
                machine.calls.clear();
                assertThat(DiskPools.runDue(server, machine, Now.instant())).as("step 3: ended, the next started")
                    .containsExactly("tardis checked D1", "tardis check D2");
                assertThat(machine.calls).as("step 3: its findings read since it started")
                    .anySatisfy(call -> assertThat(call).startsWith("pool-check tardis scrub " + JoinMachine.U1
                        + " findings "))
                    .contains("pool-check tardis scrub " + JoinMachine.U2 + " start");
                Row d1 = member(pool, "D1");
                assertThat(d1.get(DiskPoolMemberModel.CHECK_STATE) + " " + d1.get(DiskPoolMemberModel.ERRORS_COUNTED)
                    + " " + JoinedPoolChecks.Found.of(d1.get(DiskPoolMemberModel.CHECK_FOUND)))
                    .as("step 3: recorded with its counters").isEqualTo("done 3 Found[blocks=1, files=[["
                        + "shared/tardis/videos/film.mkv, shared/tardis/downloads/film.mkv]], unnamed=0]");
                assertThat((Instant) d1.get(DiskPoolMemberModel.CHECKED_AT)).as("step 3: its last check").isNotNull();
                assertThat((String) Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID))
                    .get(DiskPoolModel.HEALTH)).as("step 3: degraded").isEqualTo("degraded");
                assertThat(latchOf(server, "tardis")).as("step 3: one alert").isEqualTo("degraded");
                assertThat(DiskPools.troubled(Map.of(serverId, server))).as("step 3: one error item naming the file")
                    .singleElement().satisfies(trouble -> {
                        assertThat(trouble.severity()).isEqualTo(AttentionSeverity.ERROR);
                        assertThat(said(trouble.words())).startsWith("The check of ")
                            .endsWith(" found a damaged file on botany: videos/film.mkv. There is no copy to repair"
                                + " from: this pool protects against nothing.");
                    });
                assertThat(readLines(server)).as("step 3: the read's last checks").anySatisfy(line -> assertThat(line)
                    .startsWith("pool tardis: ").contains("D1 (botany, there, ").contains(", last checked ")
                    .contains("Last checks: 1 file damaged"));

                // 4. Its operator stops D2's check; the next due is D3, never the stopped one.
                machine.calls.clear();
                assertThat(said(pools.stopCheck(server, "tardis", "D2", machine))).as("step 4: stopped")
                    .startsWith("The check of the drive D2 is stopped. Its next turn comes on ");
                assertThat(machine.calls).as("step 4: followed, then cancelled on the machine")
                    .containsExactly("pool-check tardis scrub " + JoinMachine.U2 + " status",
                        "pool-check tardis scrub " + JoinMachine.U2 + " stop");
                assertThatThrownBy(() -> pools.stopCheck(server, "tardis", "D2", machine))
                    .as("step 4: nothing more to stop").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused))
                        .isEqualTo("No check of the drive D2 runs"));
                assertThat(DiskPools.runDue(server, machine, Now.instant())).as("step 4: the next drive due")
                    .containsExactly("tardis check D3");

                // 5. Closed while D3's check runs: unfinished, nothing starts while closed; open, nothing due.
                machine.away.add(JoinMachine.U3);
                pools.observe(server, machine);
                machine.calls.clear();
                assertThat(DiskPools.runDue(server, machine, Now.instant())).as("step 5: its drive went")
                    .containsExactly("tardis unfinished D3");
                assertThat(machine.calls).as("step 5: nothing asked of the machine").isEmpty();
                assertThatThrownBy(() -> pools.check(server, "tardis", "D1", machine))
                    .as("step 5: no check while closed").isInstanceOf(Violations.class)
                    .satisfies(refused -> assertThat(said((Violations) refused))
                        .isEqualTo("tardis is closed: its drives are checked once it is open again."));
                machine.away.clear();
                pools.observe(server, machine);
                assertThat(DiskPools.runDue(server, machine, Now.instant())).as("step 5: open, nothing due").isEmpty();

                // 6. A month later every drive is due. D1 at 61 over its own limit of 60 and D2 at 56, within 5 degrees
                //    of the 60 assumed for a drive stating none: neither starts and each line says why; D3 at 45 starts
                //    in their place, and its operator stops it. Cooled (D1 more than 5 under its warning line), D1 is
                //    due first; a restart of the machine cuts its check: resumed, never anew; its clean end makes the
                //    pool healthy again.
                Instant later = Now.instant().plus(31, ChronoUnit.DAYS);
                machine.clock = later;
                Now.setOffset(Duration.ofDays(31));
                heat(serverId, 61, 56, 45);
                assertThat(DiskPools.runDue(stored(serverId), machine, later)).as("step 6: the cooler drive starts")
                    .containsExactly("tardis check D3");
                String waits = "; its check is due and waits until the drive has cooled down (";
                assertThat(readLines(server)).as("step 6: why the hot ones wait").anySatisfy(line -> assertThat(line)
                    .startsWith("pool tardis: ").contains(waits + "61 degrees now)").contains(waits + "56 degrees now)")
                    .contains("D3 (argon, there, ").contains(", being checked since "));
                pools.stopCheck(server, "tardis", "D3", machine);
                heat(serverId, 49, 45, 45);
                Now.setOffset(Duration.ZERO);
                assertThat(DiskPools.runDue(stored(serverId), machine, later)).as("step 6: cooled, the longest"
                    + " unchecked").containsExactly("tardis check D1");
                machine.scrubs.get(JoinMachine.U1).active = false;
                machine.scrubs.get(JoinMachine.U1).state = "interrupted";
                machine.calls.clear();
                assertThat(DiskPools.runDue(server, machine, later)).as("step 6: resumed")
                    .containsExactly("tardis resumed D1");
                assertThat(machine.calls).as("step 6: where it was, never from the start")
                    .containsExactly("pool-check tardis scrub " + JoinMachine.U1 + " status",
                        "pool-check tardis scrub " + JoinMachine.U1 + " resume");
                machine.kernel.clear();
                machine.finish(0);
                assertThat(DiskPools.runDue(server, machine, later)).as("step 6: clean, the next started")
                    .containsExactly("tardis checked D1", "tardis check D2");
                assertThat((String) Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID))
                    .get(DiskPoolModel.HEALTH)).as("step 6: healthy").isEqualTo("healthy");
                assertThat(latchOf(server, "tardis")).as("step 6: the alert recovered").isEqualTo("healthy");
                assertThat(DiskPools.troubled(Map.of(serverId, server))).as("step 6: nothing to attend to").isEmpty();

                // 7. argon's filesystem counted 2 errors since (never checked to the end): the pool says it, the
                //    filesystem's own reading raises nothing.
                StorageDevice argon = StorageDevice.judged(StorageHealthSources.BTRFS.id(), "argon",
                    StorageHealth.DEGRADED, 2L, null).at(JoinMachine.U3);
                HostStorage.record(server, List.of(argon), Now.instant());
                pools.observe(server, machine);
                assertThat(DiskPools.troubled(Map.of(serverId, server))).as("step 7: one warning, said")
                    .singleElement().satisfies(trouble -> {
                        assertThat(trouble.severity()).isEqualTo(AttentionSeverity.WARNING);
                        assertThat(said(trouble.words())).isEqualTo("argon has counted 2 errors: a check of it names"
                            + " the files.");
                    });
                assertThat(DiskPools.spokenFor(serverId).covers(argon)).as("step 7: its filesystem is the pool's")
                    .isTrue();

                // 8. Flat: another pool of four drives costs the attention list and the read nothing more.
                DatasourceProbe.Statements onePool = troubledStatements(server);
                DatasourceProbe.Statements oneRead = readStatements(key);
                Row attic = DiskPools.newPool(server, "attic", Objects.requireNonNull(DiskPoolTypes.ofToken("joined")));
                attic.set(DiskPoolModel.PART_MIB, 0L);
                attic.set(DiskPoolModel.JOURNAL_MIB, 0L);
                attic.set(DiskPoolModel.STATE, DiskPools.State.READY.token());
                attic.set(DiskPoolModel.HEALTH, StorageHealth.HEALTHY.token());
                Models.get(DiskPoolModel.class).save(attic);
                for (int number = 1; number <= 4; number++) {
                    Row drive = Models.get(DiskPoolMemberModel.class).createEmptyRow();
                    drive.set(DiskPoolMemberModel.POOL_ID, attic.get(DiskPoolModel.ID));
                    drive.set(DiskPoolMemberModel.NUMBER, number);
                    drive.set(DiskPoolMemberModel.SERIAL, "A" + number);
                    drive.set(DiskPoolMemberModel.PARTITION, 0);
                    drive.set(DiskPoolMemberModel.FS_UUID, "aaaaaaaa-aaaa-4aaa-8aaa-00000000000" + number);
                    drive.set(DiskPoolMemberModel.STATE, DiskPoolMemberModel.STATE_IN);
                    Models.get(DiskPoolMemberModel.class).save(drive);
                }
                onePool.requireFlat(troubledStatements(server), "step 8: the attention list with two pools");
                oneRead.requireFlat(readStatements(key), "step 8: the read with two pools");
            } finally {
                Now.setOffset(Duration.ZERO);
                HardDeletes.row(Models.get(HostModel.class), server);
                FakeHostVolumes.uninstall();
            }
        });
    }

    /**
     * Records the server's drives D1, D2 and D3 at these temperatures as its storage reading of now, D2 stating no
     * limit and the others 60, and settles a minute's reading of it, which judges their heat.
     */
    private static void heat(int serverId, int d1, int d2, int d3) {
        Row server = stored(serverId);
        List<StorageDevice> drives = new ArrayList<>();
        int[] celsius = {d1, d2, d3};
        for (int number = 1; number <= 3; number++) {
            drives.add(StorageDevice.judged(StorageHealthSources.SMART.id(), "D" + number, StorageHealth.HEALTHY,
                null, null).withTemperature(new DriveTemperature(celsius[number - 1], DriveTemperature.ASSUMED_LIMIT,
                number != 2, false)));
        }
        HostStorage.record(server, drives, Now.instant());
        Models.get(HostModel.class).save(server);
        UsageTrouble.settle(serverId, Objects.requireNonNull(HostReadings.parse(HostFixtures.minuteOutput(1_000, 0,
            8_000, 0, 8_192_000, 0, 0, "86400.55"))), Now.instant());
    }

    /** @return the server's row as stored now */
    private static @NonNull Row stored(int serverId) {
        return Objects.requireNonNull(Models.get(HostModel.class).find().noCache().where(HostModel.ID.eq(serverId))
            .first());
    }

    /** @return a pool's member on the drive {@code serial}, as stored now */
    private static @NonNull Row member(@NonNull Row pool, @NonNull String serial) {
        return Models.get(DiskPoolMemberModel.class).findByPoolId(pool.get(DiskPoolModel.ID)).stream()
            .filter(member -> serial.equals(member.get(DiskPoolMemberModel.SERIAL))).findFirst().orElseThrow();
    }

    /** @return what the attention list's pools and what the pools speak for cost, every statement named */
    private static DatasourceProbe.@NonNull Statements troubledStatements(@NonNull Row server) {
        int id = server.get(HostModel.ID);
        DiskPools.troubled(Map.of(id, server));
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(DiskPoolModel.class)
            .getResolvedDatasource());
        try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
            return probe.statementsOf(() -> TenantConduits.as(null, () -> {
                DiskPools.troubled(Map.of(id, server));
                DiskPools.spokenFor(id);
            }));
        }
    }

    /**
     * 1. Three apps use the folder of a pool of drives as they are on the server Hohenheim runs on: two run, the one
     *    whose start order comes first made second, and its operator stopped the third. 2. A drive lost in use the way
     *    hardware loses it, the join unmounted by systemd before any look and only the udev mark saying when: the
     *    watch's wait answers at once and its look stops the two that run as their place closes, closes the pool, and
     *    its one alert says what the last seconds may have lost, the drive away since the mark; the one stopped is
     *    left as it was. 3. A start asked while it is closed is refused in the pool's words. 4. Back: the watch's next
     *    wait answers and the pool opens, Hohenheim starting the two it stopped, one after the other in their start
     *    order; the one its operator stopped stays stopped. 5. The join found unmounted with every drive there and the
     *    apps running (they hold the place below it): opened, and each running app restarted on it. 6. The server
     *    restarted with the drive away: closed as found, its running apps stopped, nothing said of the last seconds;
     *    back, they start again. 7. Taken apart: refused while apps use its folder; then released, the folder gone
     *    with its pool and nothing left pending.
     */
    @Test
    void aDriveLostInUseStopsTheAppsOnItsPoolAndItsReturnStartsThemInOrder() throws Exception {
        FakeHostVolumes.install();
        try (FakeApps apps = FakeApps.install(APP.database())) {
            Db.run(APP.database(), () -> {
                HostFixtures.LocalHostState local = HostFixtures.captureLocal();
                Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
                int serverId = server.get(HostModel.ID);
                String path = "/srv/pool/tardis/shared/tardis";
                Set<Object> drivesBefore = new LinkedHashSet<>();
                Models.get(HostDriveModel.class).findByServerId(serverId)
                    .forEach(drive -> drivesBefore.add(drive.get(HostDriveModel.ID)));
                List<Integer> made = new ArrayList<>();
                FakeHostVolumes.SHARED_GROUPS.put(server.get(HostModel.NAME), new LinkedHashMap<>(Map.of(path, 8002)));
                DiskPools pools = new DiskPools(SMALL);
                JoinMachine machine = new JoinMachine();
                try {
                    HostDrives.record(server, new HostStorage.Read(Map.of(), HostDrives.parse(INVENTORY.formatted(""),
                        0)), Now.instant());
                    pools.make(server, new DiskPools.Request("tardis", List.of("D1", "D2", "D3"), List.of(), "joined"),
                        machine, DiskPools.Progress.NONE);
                    Row folder = Objects.requireNonNull(Models.get(SharedFolderModel.class).findNamed(serverId,
                        "tardis"));

                    // 1. Running, running, stopped by its operator.
                    int late = poolApp(made, folder, "pool-late", 2);
                    int first = poolApp(made, folder, "pool-first", 1);
                    int kept = poolApp(made, folder, "pool-kept", null);
                    for (int app : made) {
                        ApplicationReleases.converge(app, Map.of());
                    }
                    new InstanceService().stop(kept);
                    String lateHandle = FakeDockerDaemon.handleOf(servingOf(late));
                    String firstHandle = FakeDockerDaemon.handleOf(servingOf(first));
                    assertThat(powered(made)).as("step 1: two run, one stopped by its operator")
                        .containsExactly("running -", "running -", "stopped -");

                    // 2. argon lost in use as hardware loses it: systemd unmounted the join with the drive, the udev
                    //    mark says when; the watch answers at once, and its look stops both running apps, closes the
                    //    pool and raises one alert, the drive away since the mark.
                    List<String> uuids = List.of(JoinMachine.U1, JoinMachine.U2, JoinMachine.U3);
                    String known = machine.watched(uuids);
                    Instant mark = Now.instant().minusSeconds(150).truncatedTo(ChronoUnit.SECONDS);
                    machine.joined.clear();
                    machine.away.add(JoinMachine.U3);
                    machine.lost.put(JoinMachine.U3, mark.getEpochSecond());
                    machine.calls.clear();
                    int calls = apps.daemon().calls().size();
                    Row pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(serverId, "tardis"));
                    known = JoinedPoolWatch.once(server, pool, machine, known);
                    assertThat(known).as("step 2: the wait answers what changed").isEqualTo("closed,"
                        + JoinMachine.U1 + ":present," + JoinMachine.U2 + ":present," + JoinMachine.U3 + ":away:lost");
                    pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(serverId, "tardis"));
                    assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH))
                        .as("step 2: closed").isEqualTo("not_mounted faulted");
                    assertThat(powered(made)).as("step 2: stopped as their place closed; the stopped one as it was")
                        .containsExactly("error workload_place_closed", "error workload_place_closed", "stopped -");
                    assertThat(apps.daemon().calls().subList(calls, apps.daemon().calls().size()))
                        .as("step 2: their workloads stopped").contains("stop:" + lateHandle, "stop:" + firstHandle);
                    assertThat(machine.calls).as("step 2: the closed place left closed")
                        .contains("pool-join tardis close");
                    assertThat(DiskPools.poolMembers(pool).stream().filter(member -> JoinMachine.U3.equals(
                        member.get(DiskPoolMemberModel.FS_UUID))).map(member -> member.get(DiskPoolMemberModel
                        .AWAY_SINCE) + " " + member.get(DiskPoolMemberModel.LOST_AT)).toList())
                        .as("step 2: away and lost since the mark, not since the look")
                        .containsExactly(mark + " " + mark);
                    assertThat(DiskPools.troubled(Map.of(serverId, server))).as("step 2: one alert, its last seconds")
                        .singleElement().satisfies(trouble -> assertThat(said(trouble.words()))
                            .startsWith("Closed: argon is not there since ").contains("It went away while tardis was in"
                                + " use: what was written to it in its last 30 seconds may be lost."));

                    // 3. A start while it is closed: refused in the pool's words, nothing started.
                    calls = apps.daemon().calls().size();
                    assertThatThrownBy(() -> new InstanceService().restart(late)).as("step 3: refused")
                        .isInstanceOfSatisfying(Violations.class, refused -> assertThat(said(refused))
                            .contains("tardis is closed: one of its drives is not there"));
                    assertThat(apps.daemon().calls().subList(calls, apps.daemon().calls().size()))
                        .as("step 3: nothing started").noneMatch(call -> call.startsWith("start:"));

                    // 4. Back: the watch's next wait answers, its look opens the pool, the two it stopped started in
                    //    their start order, the kept one stays stopped.
                    machine.away.clear();
                    calls = apps.daemon().calls().size();
                    known = JoinedPoolWatch.once(server, pool, machine, known);
                    assertThat(known).as("step 4: the wait answers the drive back, its mark not spent yet")
                        .isEqualTo("closed," + JoinMachine.U1 + ":present," + JoinMachine.U2 + ":present,"
                            + JoinMachine.U3 + ":present:lost");
                    assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(20)))
                        .as("step 4: the starts settled").isTrue();
                    pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(serverId, "tardis"));
                    assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH))
                        .as("step 4: open, healthy").isEqualTo("ready healthy");
                    assertThat(latchOf(server, "tardis")).as("step 4: its latch moved back once").isEqualTo("healthy");
                    assertThat(powered(made)).as("step 4: started again; the one its operator stopped stays")
                        .containsExactly("running -", "running -", "stopped -");
                    assertThat(apps.daemon().calls().subList(calls, apps.daemon().calls().size()).stream()
                        .filter(call -> call.startsWith("start:")).toList()).as("step 4: in their start order")
                        .containsExactly("start:" + firstHandle, "start:" + lateHandle);

                    // 5. The join found unmounted with every drive there while both apps run (on the place below it,
                    //    as after a start whose mount came late): opened, and each running app restarted on it.
                    machine.joined.clear();
                    calls = apps.daemon().calls().size();
                    pools.observe(server, machine);
                    assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(20)))
                        .as("step 5: the starts settled").isTrue();
                    assertThat(apps.daemon().calls().subList(calls, apps.daemon().calls().size()).stream()
                        .filter(call -> call.startsWith("start:") || call.startsWith("stop:")).toList())
                        .as("step 5: each stopped, then started in their start order")
                        .containsExactly("stop:" + lateHandle, "stop:" + firstHandle, "start:" + firstHandle,
                            "start:" + lateHandle);
                    assertThat(powered(made)).as("step 5: running on the place opened now; the kept one stays")
                        .containsExactly("running -", "running -", "stopped -");

                    // 6. The server restarted with argon away: closed as found, its running apps stopped (they would
                    //    hold nothing), no last seconds; back, they start again.
                    machine.joined.clear();
                    machine.away.add(JoinMachine.U3);
                    calls = apps.daemon().calls().size();
                    pools.observe(server, machine);
                    assertThat(apps.daemon().calls().subList(calls, apps.daemon().calls().size()))
                        .as("step 6: its running apps stopped").contains("stop:" + lateHandle, "stop:" + firstHandle);
                    assertThat(DiskPools.troubled(Map.of(serverId, server))).as("step 6: closed, said without it")
                        .singleElement().satisfies(trouble -> assertThat(said(trouble.words()))
                            .startsWith("Closed: argon is not there since ").doesNotContain("in use"));
                    machine.away.clear();
                    pools.observe(server, machine);
                    assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(20)))
                        .as("step 6: the starts settled").isTrue();
                    assertThat(powered(made)).as("step 6: started again; the kept one stays")
                        .containsExactly("running -", "running -", "stopped -");

                    // 7. Taken apart: refused while used; then released, its folder gone, nothing pending.
                    assertThatThrownBy(() -> pools.takeApart(server, "tardis", "tardis", machine))
                        .as("step 6: refused while apps use its folder")
                        .isInstanceOfSatisfying(Violations.class, refused -> assertThat(said(refused))
                            .startsWith("Shared folder tardis is still used by 3 apps"));
                    HardDeletes.where(Models.get(SharedFolderUseModel.class),
                        SharedFolderUseModel.FOLDER_ID.eq(folder.get(SharedFolderModel.ID)));
                    machine.calls.clear();
                    assertThat(said(pools.takeApart(server, "tardis", "tardis", machine))).as("step 6: taken apart")
                        .startsWith("tardis on " + server.get(HostModel.NAME) + " is taken apart: its drives keep");
                    assertThat(machine.calls).as("step 6: released").contains("pool-join tardis release "
                        + JoinMachine.U1 + " " + JoinMachine.U2 + " " + JoinMachine.U3);
                    assertThat(Models.get(SharedFolderModel.class).findNamed(serverId, "tardis"))
                        .as("step 6: the folder went with it").isNull();
                    assertThat(Models.get(SharedGroupReleaseModel.class).find().noCache()
                        .where(SharedGroupReleaseModel.HOST_PATH.eq(path)).all()).as("step 6: nothing pending")
                        .isEmpty();
                } finally {
                    for (int app : made) {
                        ApplicationReleases.destroyFor(app);
                        HardDeletes.where(Models.get(SharedFolderUseModel.class),
                            SharedFolderUseModel.INSTANCE_ID.eq(app));
                        HardDeletes.byId(Models.get(InstanceModel.class), app);
                    }
                    Row pool = Models.get(DiskPoolModel.class).findNamed(serverId, "tardis");
                    if (pool != null) {
                        HardDeletes.where(Models.get(SharedFolderModel.class), Criteria.and(
                            SharedFolderModel.SERVER_ID.eq(serverId), SharedFolderModel.NAME.eq("tardis")));
                        DiskPools.giveUpArea(server, "/srv/pool/tardis");
                        HardDeletes.row(Models.get(DiskPoolModel.class), pool);
                    }
                    HardDeletes.where(Models.get(HostAlertLatchModel.class), Criteria.and(HostAlertLatchModel.SERVER_ID
                        .eq(serverId), HostAlertLatchModel.SUBJECT.eq(DiskPools.LATCH + "tardis")));
                    for (Row drive : Models.get(HostDriveModel.class).findByServerId(serverId)) {
                        if (!drivesBefore.contains(drive.get(HostDriveModel.ID))) {
                            HardDeletes.row(Models.get(HostDriveModel.class), drive);
                        }
                    }
                    local.restore();
                }
            });
        } finally {
            FakeHostVolumes.uninstall();
        }
    }

    /**
     * A pool of one drive on the local server, its drive one nobody allowed a pool at install: 1. The preview names
     * what the drive holds (an old ZFS pool's member and its partitions), refused until its serial is named, then the
     * plan with the reading to confirm; only read. 2. Refused in words, nothing erased: no reading, a reading the drive
     * no longer matches, the system's drive, a drive holding a part of a pool, one holding a mounted filesystem, one
     * no read can name, two drives, a tenant. 3. Made: allowed (pool-admit, in the server's history with what the drive
     * held), erased and given its filesystem, a storage area of the fast kind under the pool's name; its read says no
     * check reads its files. 4. An app's folder with a size limit lies on it and the app runs. 5. The drive away: the
     * watch's look closes the place, stops the app, refuses its
     * start in the pool's words and raises one alert; back, it opens and the app runs again. 6. Taken apart: refused
     * while the folder lies there; then its drive is given back empty and the area is gone.
     */
    @Test
    void aPoolOfOneDriveErasesOnlyWhatItsPreviewReadAndClosesWhileItsDriveIsAway() throws Exception {
        FakeHostVolumes.install();
        try (FakeApps apps = FakeApps.install(APP.database())) {
            Db.run(APP.database(), () -> {
                HostFixtures.LocalHostState local = HostFixtures.captureLocal();
                Row server = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
                int serverId = server.get(HostModel.ID);
                Set<Object> drivesBefore = new LinkedHashSet<>();
                Models.get(HostDriveModel.class).findByServerId(serverId)
                    .forEach(drive -> drivesBefore.add(drive.get(HostDriveModel.ID)));
                List<Integer> made = new ArrayList<>();
                DiskPools pools = new DiskPools(SMALL);
                OneMachine machine = new OneMachine();
                try {
                    HostDrives.record(server, new HostStorage.Read(Map.of(), HostDrives.parse(INVENTORY.formatted(""),
                        0)), Now.instant());

                    // 1. What D9 holds, named, each thing once however often wipefs finds it; refused until its
                    //    serial is named, then the plan and its reading.
                    assertThat(said(pools.preview(server, one("D9", List.of(), null), machine)))
                        .as("step 1: named, refused without its serial")
                        .startsWith("fast1 cannot be made: The drive D9 holds a partition table with 3 partitions")
                        .containsOnlyOnce("part of a ZFS pool called rusty on partition 1")
                        .containsOnlyOnce("a filesystem of type vfat without a name on partition 2")
                        .contains("partition 9 (Solaris reserved 1, 8.4 MB) with no filesystem found")
                        .contains("name D9 under confirm to have it erased");
                    String plan = said(pools.preview(server, one("D9", List.of("D9"), null), machine));
                    assertThat(plan).as("step 1: the plan")
                        .startsWith("fast1: the drive (-, serial D9, 3.2 GB) becomes one storage area of that size,"
                            + " mounted at /srv/pool/fast1")
                        .contains("Protects against nothing: a lost drive loses what is on it.")
                        .contains("Making it allows D9 a pool: it was not allowed when the server was installed.")
                        .contains("Making it ERASES everything on the drive: name D9 under confirm and give reading ");
                    Matcher token = Pattern.compile("give reading ([0-9a-f]{12})").matcher(plan);
                    assertThat(token.find()).as("step 1: the reading is named").isTrue();
                    String reading = token.group(1);
                    assertThat(machine.calls).as("step 1: only read")
                        .containsExactly("pool-one fast1 read D9", "pool-one fast1 read D9");

                    // 2. Refused in words, nothing erased or allowed.
                    machine.calls.clear();
                    assertThat(refusedMaking(pools, server, one("D9", List.of("D9"), null), machine))
                        .as("step 2: no reading").contains("preview it first and give the reading");
                    machine.reads.put("D9", machine.reads.get("D9").replace(" rusty\n", " rusty2\n"));
                    assertThat(refusedMaking(pools, server, one("D9", List.of("D9"), reading), machine))
                        .as("step 2: the drive changed since").contains("What the drive D9 holds changed since its"
                            + " preview: preview it again");
                    machine.reads.put("D9", machine.reads.get("D9").replace(" rusty2\n", " rusty\n"));
                    assertThat(refusedMaking(pools, server, one("SYS", List.of("SYS"), null), machine))
                        .as("step 2: the system's drive").contains("The drive SYS holds").contains("is never erased");
                    assertThat(refusedMaking(pools, server, one("D7", List.of("D7"), null), machine))
                        .as("step 2: a part of a pool").contains("The drive D7 holds a part of one of Hohenheim's"
                            + " pools and is never erased");
                    assertThat(refusedMaking(pools, server, one("D10", List.of("D10"), null), machine))
                        .as("step 2: mounted").contains("The drive D10 holds a filesystem mounted at /mnt/films and is"
                            + " never erased while it is");
                    assertThat(refusedMaking(pools, server, one("D11", List.of("D11"), null), machine))
                        .as("step 2: no read names it").contains("The drive D11 holds data no read can name")
                        .contains("It is not erased");
                    assertThat(refusedMaking(pools, server, new DiskPools.Request("fast1", List.of("D9", "D11"),
                        List.of("D9", "D11"), "single"), machine)).as("step 2: two drives")
                        .contains("A pool of one drive takes exactly one drive; 2 were chosen");
                    Throwable tenant = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                            DiskPoolActions.MAKE, CmsPlacementSurface.ADMIN_ACTION)
                        .caller(TestAccessContexts.contextFor(new UserPrincipal(ApiSupport.user("one-tenant@hohenheim"
                            + ".local"), "One Tenant")))
                        .subjects(List.of(server)).form(Map.of("name", "fast1", "drives", "D9", "confirm", "D9",
                            "type", "single", "reading", reading))).value());
                    assertThat(tenant).as("step 2: only who manages the server makes it, never a tenant")
                        .isInstanceOfSatisfying(DomainRefusal.class,
                            refusal -> assertThat(refusal.is(ZenitRefusalReason.FORBIDDEN)).isTrue());
                    assertThat(machine.calls).as("step 2: nothing but reads")
                        .allMatch(call -> call.startsWith("pool-one fast1 read "));

                    // 3. Made: allowed, erased, its filesystem made and mounted, a fast area under its name.
                    machine.calls.clear();
                    assertThat(said(pools.make(server, one("D9", List.of("D9"), reading), machine,
                        DiskPools.Progress.NONE).words())).as("step 3: made")
                        .isEqualTo("fast1 is made on " + server.get(HostModel.NAME) + ": one drive, mounted at"
                            + " /srv/pool/fast1, a storage area under its name");
                    assertThat(machine.calls).as("step 3: allowed, then erased under its reading")
                        .containsSubsequence("pool-admit D9", "pool-one fast1 make D9");
                    StorageAreas.Area area = StorageAreas.named(server, "fast1");
                    assertThat(area.root() + " " + area.kind().supportsQuota()).as("step 3: a fast area")
                        .isEqualTo("/srv/pool/fast1 true");
                    assertThat(Models.get(HostDriveModel.class).findByServerId(serverId).stream().filter(drive ->
                        "D9".equals(drive.get(HostDriveModel.SERIAL))).map(drive -> drive.get(HostDriveModel
                        .POOL_ALLOWED)).toList()).as("step 3: D9 allowed a pool now").containsExactly(true);
                    assertThat(RecordedChanges.withFact(Models.get(HostModel.class), serverId,
                        HohenheimActivityAction.DRIVE_ADMITTED).getLast().fact(HohenheimActivityAction.DRIVE_ADMITTED))
                        .as("step 3: the admission is in the server's history with its serial and what it held")
                        .containsEntry(HohenheimActivityAction.NAME_KEY, "D9")
                        .containsEntry(HohenheimActivityAction.HELD_KEY, "gpt[3], zfs_member rusty[1], vfat[2]");
                    Row pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(serverId, "fast1"));
                    assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH))
                        .as("step 3: open").isEqualTo("ready healthy");
                    assertThat(readLines(server)).as("step 3: its read says no check reads its files")
                        .anySatisfy(line -> assertThat(line).startsWith("pool fast1: Mounted at /srv/pool/fast1.")
                            .contains("Healthy: its drive is there")
                            .containsPattern("Type One drive: [0-9.]+ [kMGT]?B used, [0-9.]+ [kMGT]?B free of ")
                            .contains("keeps no checksums of file content: no check reads its files"));

                    // 4. An app of releases gets its folder transcodes made on fast1 in one act (the area named at its
                    //    making, with a size limit, not kept: fast1 takes no snapshots, so it holds only what the app
                    //    can lose) and its folder cache on the first area; its release mounts both. Moving cache is
                    //    refused in words before anything stops: its release keeps the folders it was made with.
                    int app = FakeApps.application("one-app", "v1");
                    made.add(app);
                    Row appRow = Objects.requireNonNull(Models.get(InstanceModel.class).findById(app));
                    appRow.set(InstanceModel.HOST_ID, serverId);
                    Models.get(InstanceModel.class).save(appRow);
                    Row volume = InstanceVolumes.declareOnHost(app, "transcodes", "/transcodes", 1073741824L, false,
                        null, null, null, "fast1", false);
                    assertThat(volume.get(InstanceVolumeModel.AREA_ID) + " " + volume.get(InstanceVolumeModel.HOST_PATH))
                        .as("step 4: made on fast1, never on the first area").isEqualTo(area.id() + " "
                            + InstanceVolumes.pathOn(area, app, "transcodes"));
                    assertThat(FakeHostVolumes.SEEN).as("step 4: with its size limit")
                        .contains("quota " + InstanceVolumes.pathOn(area, app, "transcodes") + " 1073741824");
                    StorageAreas.Area first = StorageAreas.named(server, VolumeBackends.volumeRoot());
                    Row cache = InstanceVolumes.declareOnHost(app, "cache", "/cache", null, false, null, null, null,
                        first.root());
                    assertThat((String) cache.get(InstanceVolumeModel.HOST_PATH)).as("step 4: cache on the first area")
                        .isEqualTo(InstanceVolumes.pathOn(first, app, "cache"));
                    ApplicationReleases.converge(app, Map.of());
                    assertThat(powered(List.of(app))).as("step 4: it runs").containsExactly("running -");
                    assertThat(apps.daemon().bindsOf(FakeDockerDaemon.handleOf(servingOf(app))))
                        .as("step 4: its release mounts both where they were made")
                        .containsEntry(InstanceVolumes.pathOn(area, app, "transcodes"), "/transcodes")
                        .containsEntry(InstanceVolumes.pathOn(first, app, "cache"), "/cache");
                    Throwable unmoved = catchThrowable(() -> OperationPipeline.invoke(OperationRequest.of(
                            VolumeOperations.MOVE_AREA, CmsPlacementSurface.ADMIN_ACTION)
                        .caller(TenantConduits.operator()).subjects(List.of(cache))
                        .form(Map.of("area", "fast1"))).value());
                    assertThat(unmoved).as("step 4: refused in words").isInstanceOfSatisfying(Violations.class,
                        refused -> assertThat(said(refused)).contains("Folder cache of one-app cannot move to another"
                            + " storage area: one-app is built from releases"));
                    assertThat((String) Objects.requireNonNull(Models.get(InstanceVolumeModel.class).findById(
                        cache.get(InstanceVolumeModel.ID))).get(InstanceVolumeModel.HOST_PATH))
                        .as("step 4: nothing changed").isEqualTo(InstanceVolumes.pathOn(first, app, "cache"));
                    assertThat(powered(List.of(app))).as("step 4: still running").containsExactly("running -");

                    // 5. The drive away: closed, the app stopped and its start refused, one alert; back: open again.
                    String known = machine.watched();
                    machine.away = true;
                    machine.mounted = false;
                    known = JoinedPoolWatch.once(server, pool, machine, known);
                    assertThat(known).as("step 5: the wait answers").isEqualTo("closed," + OneMachine.UUID + ":away");
                    pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(serverId, "fast1"));
                    assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH))
                        .as("step 5: closed").isEqualTo("not_mounted faulted");
                    assertThat(machine.calls).as("step 5: the place left closed").contains("pool-one fast1 close");
                    assertThat(powered(List.of(app))).as("step 5: stopped as its place closed")
                        .containsExactly("error workload_place_closed");
                    assertThatThrownBy(() -> new InstanceService().restart(app)).as("step 5: a start refused")
                        .isInstanceOfSatisfying(Violations.class, refused -> assertThat(said(refused))
                            .containsPattern("App one-app waits for its folder (transcodes|cache)")
                            .contains("fast1 is closed"));
                    assertThat(DiskPools.troubled(Map.of(serverId, server))).as("step 5: one alert")
                        .singleElement().satisfies(trouble -> assertThat(said(trouble.words()))
                            .startsWith("Closed: the drive D9 is not there since ").contains("Put it back: serial D9"));
                    machine.away = false;
                    JoinedPoolWatch.once(server, pool, machine, known);
                    assertThat(HandlerSupport.awaitBackgroundIdle(Duration.ofSeconds(20)))
                        .as("step 5: the start settled").isTrue();
                    pool = Objects.requireNonNull(Models.get(DiskPoolModel.class).findNamed(serverId, "fast1"));
                    assertThat(pool.get(DiskPoolModel.STATE) + " " + pool.get(DiskPoolModel.HEALTH))
                        .as("step 5: open again").isEqualTo("ready healthy");
                    assertThat(machine.calls).as("step 5: opened").contains("pool-one fast1 open " + OneMachine.UUID);
                    assertThat(powered(List.of(app))).as("step 5: it runs again").containsExactly("running -");

                    // 6. Taken apart: refused while the folders lie there, then the drive given back empty.
                    machine.calls.clear();
                    assertThatThrownBy(() -> pools.takeApart(server, "fast1", "fast1", machine))
                        .as("step 6: refused while the folder lies there").isInstanceOf(Violations.class);
                    assertThat(machine.calls).as("step 6: nothing released").noneMatch(call -> call.contains("release"));
                    HardDeletes.row(Models.get(InstanceVolumeModel.class), volume);
                    HardDeletes.row(Models.get(InstanceVolumeModel.class), cache);
                    assertThat(said(pools.takeApart(server, "fast1", "fast1", machine))).as("step 6: taken apart")
                        .startsWith("fast1 on " + server.get(HostModel.NAME) + " is taken apart: its drives are empty");
                    assertThat(machine.calls).as("step 6: released empty")
                        .contains("pool-one fast1 release D9 " + OneMachine.UUID);
                    assertThat(StorageAreas.of(server)).as("step 6: the area is gone")
                        .noneMatch(known2 -> known2.root().equals("/srv/pool/fast1"));
                } finally {
                    for (int app : made) {
                        ApplicationReleases.destroyFor(app);
                        HardDeletes.where(Models.get(InstanceVolumeModel.class), InstanceVolumeModel.INSTANCE_ID.eq(app));
                        HardDeletes.byId(Models.get(InstanceModel.class), app);
                    }
                    Row pool = Models.get(DiskPoolModel.class).findNamed(serverId, "fast1");
                    if (pool != null) {
                        DiskPools.giveUpArea(server, "/srv/pool/fast1");
                        HardDeletes.where(Models.get(DiskPoolMemberModel.class), DiskPoolMemberModel.POOL_ID.eq(
                            pool.get(DiskPoolModel.ID)));
                        HardDeletes.where(Models.get(DiskPoolJournalModel.class), DiskPoolJournalModel.POOL_ID.eq(
                            pool.get(DiskPoolModel.ID)));
                        HardDeletes.row(Models.get(DiskPoolModel.class), pool);
                    }
                    HardDeletes.where(Models.get(HostAlertLatchModel.class), Criteria.and(HostAlertLatchModel.SERVER_ID
                        .eq(serverId), HostAlertLatchModel.SUBJECT.eq(DiskPools.LATCH + "fast1")));
                    for (Row drive : Models.get(HostDriveModel.class).findByServerId(serverId)) {
                        if (!drivesBefore.contains(drive.get(HostDriveModel.ID))) {
                            HardDeletes.row(Models.get(HostDriveModel.class), drive);
                        }
                    }
                    local.restore();
                }
            });
        } finally {
            FakeHostVolumes.uninstall();
        }
    }

    /** @return the making of the pool fast1 of one drive, its drives named under confirm and a preview's reading */
    private static DiskPools.@NonNull Request one(@NonNull String serial, @NonNull List<String> confirmed,
                                                  @Nullable String reading) {
        return new DiskPools.Request("fast1", List.of(serial), confirmed, SingleDrivePoolType.ID.getPath(), reading);
    }

    /** @return what a making refuses, in words, nothing made */
    private static @NonNull String refusedMaking(@NonNull DiskPools pools, @NonNull Row server,
                                                 DiskPools.@NonNull Request request, @NonNull HostShell machine) {
        try {
            pools.make(server, request, machine, DiskPools.Progress.NONE);
        } catch (Violations refused) {
            return said(refused);
        }
        throw new AssertionError("the making of " + request.drives() + " was not refused");
    }

    /** @return a new app of the local server writing in {@code folder} at /data, with that start order or none */
    static int poolApp(@NonNull List<Integer> made, @NonNull Row folder, @NonNull String name,
                               @Nullable Integer order) {
        int id = FakeApps.application(name, "v1");
        made.add(id);
        Row app = Models.get(InstanceModel.class).findById(id);
        Map<String, Object> settings = new LinkedHashMap<>(FakeApps.settingsFor("v1"));
        if (order != null) {
            settings.put(StartOrder.ORDER, order);
        }
        app.set(InstanceModel.SETTINGS, settings);
        // On the folder's own server, as a folder is given only to the apps there.
        app.set(InstanceModel.HOST_ID, folder.get(SharedFolderModel.SERVER_ID));
        Models.get(InstanceModel.class).save(app);
        Row use = Models.get(SharedFolderUseModel.class).createEmptyRow();
        use.set(SharedFolderUseModel.FOLDER_ID, folder.get(SharedFolderModel.ID));
        use.set(SharedFolderUseModel.INSTANCE_ID, id);
        use.set(SharedFolderUseModel.CONTAINER_PATH, "/data");
        use.set(SharedFolderUseModel.WRITES, true);
        Models.get(SharedFolderUseModel.class).save(use);
        return id;
    }

    /** @return the id of the release an app serves */
    private static int servingOf(int app) {
        return Objects.requireNonNull(ApplicationReleases.ownedServing(app), "a serving release").get(InstanceModel.ID);
    }

    /** @return each app's power status with its stoppage's cause, {@code -} for none */
    private static @NonNull List<String> powered(@NonNull List<Integer> apps) {
        List<String> powered = new ArrayList<>();
        for (int app : apps) {
            Row row = Objects.requireNonNull(InstanceService.poweredRow(app));
            String cause = row.get(InstanceModel.STOPPAGE_CAUSE);
            powered.add(row.get(InstanceModel.STATUS) + " " + (InstanceModel.STATUS_ERROR.equals(
                row.get(InstanceModel.STATUS)) ? cause : "-"));
        }
        return powered;
    }

    /** @return the steps the run of a making of {@code type} walks, as the panel or a tool starts it */
    private static @NonNull List<String> runSteps(@NonNull String type) {
        return Objects.requireNonNull(DiskPoolActions.MAKE.background()).forRun(new DiskPoolActions.MakeAsked("tardis",
            "D1 D2 D3", null, type, null, null)).stream().map(OperationSteps.Step::id).toList();
    }

    /** @return each member of a pool as {@code <number> <serial> <partition> <label|-> <state>} */
    private static @NonNull List<String> joinMembers(@NonNull Row pool) {
        List<String> members = new ArrayList<>();
        for (Row member : Models.get(DiskPoolMemberModel.class).findByPoolId(pool.get(DiskPoolModel.ID))) {
            members.add(member.get(DiskPoolMemberModel.NUMBER) + " " + member.get(DiskPoolMemberModel.SERIAL) + " "
                + member.get(DiskPoolMemberModel.PARTITION) + " "
                + Objects.requireNonNullElse(member.get(DiskPoolMemberModel.LABEL), "-") + " "
                + member.get(DiskPoolMemberModel.STATE));
        }
        return members;
    }

    /** @return the latch state of the server's pool called {@code name}, null when it has none */
    private static String latchOf(@NonNull Row server, @NonNull String name) {
        Row latch = Models.get(HostAlertLatchModel.class).find().noCache()
            .where(HostAlertLatchModel.SERVER_ID.eq(server.get(HostModel.ID)))
            .where(HostAlertLatchModel.SUBJECT.eq(DiskPools.LATCH + name)).first();
        return latch == null ? null : latch.get(HostAlertLatchModel.JUDGED);
    }

    /**
     * @return what the server read's pool lines cost, every statement named, read inside a request scope as every
     *         read of a page or a tool is
     *
     * AIDEV-NOTE: outside a request the stored microcopy catalog validates once per resolved message
     * (TranslationScope.ofRequest), which reads as one statement per part line that no request makes.
     */
    private static DatasourceProbe.@NonNull Statements readStatements(@NonNull String key) {
        // Once first: what the read loads once per process (catalogs, the operator's grants) is not counted.
        DiskPools.readLines(List.of(key), TenantConduits.operator());
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(DiskPoolModel.class)
            .getResolvedDatasource());
        try (DatasourceProbe.Armed ignored = probe.measuringOnlyThisThread()) {
            return probe.statementsOf(() -> TenantConduits.as(null,
                () -> DiskPools.readLines(List.of(key), TenantConduits.operator())));
        }
    }

    /** @return the pool's health token and words, as recorded now */
    private static @NonNull String health(@NonNull Row pool) {
        Row now = Models.get(DiskPoolModel.class).findById(pool.get(DiskPoolModel.ID));
        List<Row> parts = Models.get(DiskPoolPartModel.class).findByPoolId(pool.get(DiskPoolModel.ID));
        Map<String, Row> drives = new LinkedHashMap<>();
        for (Row drive : Models.get(HostDriveModel.class).findByServerId(now.get(DiskPoolModel.SERVER_ID))) {
            drives.put(drive.get(HostDriveModel.IDENTITY), drive);
        }
        String token = now.get(DiskPoolModel.HEALTH);
        return token + " " + said(DiskPools.healthWords(
            be.elevenways.hohenheim.server.host.StorageHealth.ofToken(token), parts, drives, DiskPools.moreWords(now,
                Models.get(DiskPoolJournalModel.class).findByPoolId(now.get(DiskPoolModel.ID)), parts)));
    }

    /** @return each part's members as recorded now */
    private static @NonNull List<List<String>> members(@NonNull Row pool) {
        List<List<String>> members = new ArrayList<>();
        for (Row part : Models.get(DiskPoolPartModel.class).findByPoolId(pool.get(DiskPoolModel.ID))) {
            members.add(DiskPools.membersOf(part));
        }
        return members;
    }

    /** @return the pool's alert latch state, null when it has none */
    private static String latch(@NonNull Row server) {
        Row latch = Models.get(HostAlertLatchModel.class).find().noCache()
            .where(HostAlertLatchModel.SERVER_ID.eq(server.get(HostModel.ID)))
            .where(HostAlertLatchModel.SUBJECT.eq(DiskPools.LATCH + "tank")).first();
        return latch == null ? null : latch.get(HostAlertLatchModel.JUDGED);
    }

    /** @return the journey's server, made anew with its drives as a sweep read them */
    static @NonNull Row server() {
        HostModel hosts = Models.get(HostModel.class);
        Row old = hosts.findByName(SERVER);
        if (old != null) {
            HardDeletes.row(hosts, old);
        }
        Row server = hosts.createEmptyRow();
        server.set(HostModel.NAME, SERVER);
        server.set(HostModel.MODE, HostModel.MODE_SSH);
        hosts.save(server);
        List<HostDrives.Listed> listed = HostDrives.parse(INVENTORY.formatted(""), 0);
        HostDrives.record(server, new HostStorage.Read(Map.of(), listed), Now.instant());
        return hosts.findByName(SERVER);
    }

    /**
     * The helper's pool-drives of the journey's server (util-linux lsblk -J -b, the by-path links, the helper's own
     * POOL_* lines): four disks of 2 GiB, one of 3 GiB holding the ext4 filesystem films3, an 8 TB drive behind the
     * allowed controller, one of 2 GiB nobody allowed, one of 2 GiB allowed later (D8) and the system disk.
     */
    private static final String INVENTORY = """
        @@lsblk
        {"blockdevices": [
          {"name": "sda", "type": "disk", "size": 2147483648, "serial": "D1", "rota": false},
          {"name": "sdb", "type": "disk", "size": 2147483648, "serial": "D2", "rota": false},
          {"name": "sdc", "type": "disk", "size": 2147483648, "serial": "D3", "rota": false},
          {"name": "sdd", "type": "disk", "size": 2147483648, "serial": "D4", "rota": false},
          {"name": "sde", "type": "disk", "size": 3221225472, "serial": "D5", "fstype": "ext4", "label": "films3"},
          {"name": "sdf", "type": "disk", "size": 8001563222016, "serial": "D6", "rota": true},
          {"name": "sdg", "type": "disk", "size": 2147483648, "serial": "D7"},
          {"name": "sdh", "type": "disk", "size": 2147483648, "serial": "D8"},
          {"name": "sdi", "type": "disk", "size": 3221225472, "serial": "D9"},
          {"name": "sdj", "type": "disk", "size": 3221225472, "serial": "D10"},
          {"name": "sdk", "type": "disk", "size": 3221225472, "serial": "D11"},
          {"name": "vda", "type": "disk", "size": 10737418240, "serial": "SYS", "children": [
            {"name": "vda1", "type": "part", "fstype": "ext4", "mountpoint": "/"}]}
        ]}
        @@paths
        pci-0000:00:1f.2-ata-1 /dev/sdf
        @@allowed
        POOL_DRIVES=('D1' 'D2' 'D3' 'D4' 'D5'%s)
        POOL_CONTROLLERS=('0000:00:1f.2')
        POOL_FAST='hoh_fast'
        """;

    /** @return the server's read lines, in English */
    private static List<String> readLines(@NonNull Row server) {
        List<String> said = new ArrayList<>();
        String key = String.valueOf((Object) server.get(HostModel.ID));
        for (RecordReadLines.Line line : HostDrives.readLines(List.of(key), TenantConduits.operator()).get(key)) {
            said.add(line.name() + ": " + line.value());
        }
        for (RecordReadLines.Line line : DiskPools.readLines(List.of(key), TenantConduits.operator())
                .getOrDefault(key, List.of())) {
            said.add(line.name() + ": " + line.value());
        }
        return said;
    }

    /** @return a progress whose stage {@code at} done runs {@code then} and asks to stop; null stage: only runs it */
    private static DiskPools.@NonNull Progress stopAfter(String at, @NonNull Runnable then) {
        return new DiskPools.Progress() {
            private boolean stop;

            @Override
            public void stepDone(@NonNull String stage, @NonNull Microcopy words) {
                if (stage.equals("parts")) {
                    then.run();
                    this.stop = at != null;
                }
            }

            @Override
            public boolean stopRequested() {
                return this.stop;
            }
        };
    }

    private static String said(@NonNull Microcopy words) {
        return words.resolve(ENGLISH, Zenit.getMessageResolver());
    }

    private static String said(@NonNull Violations refused) {
        List<String> said = new ArrayList<>();
        for (Violation violation : refused.all()) {
            said.add(said(violation.message()));
        }
        return String.join(" ", said);
    }

    /**
     * The journey's server as its helper answers: what pool-read prints of the disks, arrays, journals and volume the
     * arms made, with md's rules that matter here.
     */
    private static final class Machine implements HostShell {

        /** One array as md holds it. */
        /** One array as md holds it, and as LVM uses it once it joined the pool's volume group. */
        private static final class Array {
            final String uuid;
            final int width;
            final List<String> members = new ArrayList<>();
            final List<String> faulty = new ArrayList<>();
            final Set<String> rebuilding = new LinkedHashSet<>();
            String copying;
            String copyingFrom;
            int readsLeft;
            boolean inGroup;
            boolean moving;

            Array(String uuid, List<String> members) {
                this.uuid = uuid;
                this.width = members.size();
                this.members.addAll(members);
            }

            int degraded() {
                return this.width - this.members.size() + this.rebuilding.size();
            }
        }

        final List<String> calls = new ArrayList<>();
        private final Map<String, String> disks = new LinkedHashMap<>();
        private final Map<String, Set<String>> partitions = new LinkedHashMap<>();
        private final Map<Integer, Array> arrays = new TreeMap<>();
        private final Set<String> journals = new LinkedHashSet<>();
        private final List<String> allowedLater = new ArrayList<>();
        private boolean volume;
        private boolean answering = true;
        private String refusing;
        private String foreign;
        private String missing;
        private String cutAt;
        private Long fsMin = 0L;
        private long volumeSize;

        Machine() {
            String[][] all = {{"D1", "sda"}, {"D2", "sdb"}, {"D3", "sdc"}, {"D4", "sdd"}, {"D5", "sde"},
                {"D6", "sdf"}, {"D7", "sdg"}, {"D8", "sdh"}, {"D9", "sdi"},
                {"D10", "sdj"}, {"D11", "sdk"}, {"SYS", "vda"}};
            for (String[] disk : all) {
                this.disks.put(disk[0], disk[1]);
                this.partitions.put(disk[0], new LinkedHashSet<>());
            }
        }

        /** The drive is pulled: gone from the disks, still listed where md holds it, by its kernel name. */
        void pull(String serial) {
            String node = this.disks.remove(serial);
            for (Array array : this.arrays.values()) {
                array.members.replaceAll(member -> member.equals(serial) ? node + "1" : member);
            }
        }

        /** The pulled drive is back, its partitions as they were. */
        void plugBack(String serial) {
            this.disks.put(serial, "sd" + (char) ('a' + Integer.parseInt(serial.substring(1)) - 1));
        }

        /** Root allows one more drive by serial (the installer run again). */
        void allow(String serial) {
            this.allowedLater.add(serial);
        }

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            if (!this.answering) {
                return new Result(255, "ssh: connect to host: No route to host");
            }
            if (PrivilegedHelper.POOL_DRIVES_LINES.equals(script)) {
                StringBuilder later = new StringBuilder();
                for (String serial : this.allowedLater) {
                    later.append(" '").append(serial).append('\'');
                }
                return new Result(0, INVENTORY.formatted(later));
            }
            if ("true".equals(script)) {
                return new Result(0, "");
            }
            if (script.startsWith("p=") && script.contains("df -B1")) {
                // The space of the pool's filesystem, as a storage area's registration measures it.
                return new Result(0, "1069547520 1069547520");
            }
            if (script.startsWith("p=")) {
                // The pool's mount as a storage area's registration probes it: a Btrfs mount point.
                return new Result(0, "/srv/pool/tank\nbtrfs\nrw,noatime\ntarget=/srv/pool/tank");
            }
            if (script.startsWith("PATH=")) {
                StringBuilder answer = new StringBuilder();
                for (ServerProgram program : ProgramUses.DISK_POOLS.programs()) {
                    answer.append(program.command().equals(this.missing) ? "missing " : "present ")
                        .append(program.command()).append('\n');
                }
                return new Result(0, answer.toString());
            }
            if (this.refusing != null) {
                this.calls.add("pool-read refused @-");
                return new Result(1, this.refusing);
            }
            Matcher call = CALL.matcher(script);
            assertThat(call.find()).as("a pool arm through the helper: " + script).isTrue();
            List<String> args = new ArrayList<>(List.of(call.group(2).replace("'", "").trim().split(" ")));
            Row journal = Models.get(DiskPoolJournalModel.class).find().noCache().first();
            String verb = call.group(1);
            String said = verb + " " + UUID.matcher(String.join(" ", args)).replaceAll("U");
            this.calls.add(said + " @" + (journal == null ? "-" : journal.get(DiskPoolJournalModel.STEP)));
            if (this.cutAt != null && said.startsWith(this.cutAt)) {
                this.answering = false;
                return new Result(255, "ssh: connect to host: No route to host");
            }
            return switch (verb) {
                case "pool-read" -> new Result(0, this.read(args.subList(1, args.size())));
                case "pool-claim" -> this.claim(args);
                case "pool-journal" -> this.journal(args);
                case "pool-part" -> this.part(args);
                case "pool-volume" -> this.volume(args);
                // The kernel's log holds no checksum complaint here, and a check starts: the drill proves them.
                case "pool-mend", "pool-check" -> new Result(0, "");
                default -> new Result(64, "usage");
            };
        }

        private Result claim(List<String> args) {
            Set<String> labels = this.partitions.get(args.get(1));
            labels.clear();
            if (!"release".equals(args.get(2))) {
                for (String spec : args.subList(2, args.size())) {
                    labels.add("hoh-" + args.get(0) + "-p" + spec.split(":")[0]);
                }
            }
            return new Result(0, "done");
        }

        private Result journal(List<String> args) {
            if ("make".equals(args.get(1))) {
                this.journals.add("hoh-" + args.get(0) + "-j" + args.get(2));
            } else {
                this.journals.remove("hoh-" + args.get(0) + "-j" + args.get(2));
            }
            return new Result(0, "done");
        }

        private Result part(List<String> args) {
            int number = Integer.parseInt(args.get(2));
            String uuid = args.get(3);
            List<String> named = args.subList(4, args.size());
            Array array = this.arrays.get(number);
            switch (args.get(1)) {
                case "make" -> this.arrays.putIfAbsent(number, new Array(uuid, named));
                case "remove" -> {
                    if (array != null && array.uuid.equals(uuid)) {
                        this.arrays.remove(number);
                    }
                }
                case "fail" -> {
                    // The named drive leaves where it is listed; one that is gone leaves by its kernel name.
                    array.members.removeIf(member -> member.equals(named.get(0)) || !this.disks.containsKey(member));
                    array.faulty.clear();
                }
                case "add" -> {
                    if (!array.members.contains(named.get(0))) {
                        array.members.add(named.get(0));
                        array.rebuilding.add(named.get(0));
                        array.readsLeft = 1;
                    }
                }
                case "swap" -> {
                    String old = named.get(0);
                    String with = named.get(1);
                    if (array.faulty.contains(old)) {
                        array.faulty.remove(old);
                        return new Result(0, "swapped " + with);
                    }
                    if (array.members.contains(old) && array.copying == null) {
                        array.copying = with;
                        array.copyingFrom = old;
                        array.readsLeft = 1;
                    }
                }
                default -> {
                    return new Result(64, "usage");
                }
            }
            return new Result(0, "done");
        }

        private Result volume(List<String> args) {
            String action = args.get(1);
            if ("shrink".equals(action)) {
                this.volumeSize = Long.parseLong(args.get(2));
                return new Result(0, "shrunk " + args.get(2));
            }
            Array array = args.size() > 2 && args.get(2).matches("\\d+") ? this.arrays.get(
                Integer.parseInt(args.get(2))) : null;
            switch (action) {
                case "remove" -> {
                    this.volume = false;
                    this.volumeSize = 0;
                    this.arrays.values().forEach(each -> each.inGroup = false);
                }
                case "make", "extend", "join" -> {
                    this.volume |= !"join".equals(action);
                    Objects.requireNonNull(array, "part " + args.get(2) + " is not assembled").inGroup = true;
                    if (!"join".equals(action)) {
                        this.volumeSize = this.groupSize();
                    }
                }
                case "move" -> {
                    // LVM moves in the background: the first ask starts it, the next finds it done.
                    if (array == null) {
                        return new Result(77, "hohenheim-helper: refused: part " + args.get(2) + " is not assembled");
                    }
                    if (array.inGroup && !array.moving) {
                        array.moving = true;
                        return new Result(0, "moving 0.00");
                    }
                    array.inGroup = false;
                    return new Result(0, "moved /dev/md" + args.get(2));
                }
                default -> {
                }
            }
            return new Result(0, "done");
        }

        /** @return the volume group's size: each part in it as a physical volume of its data drives' 256 MiB */
        private long groupSize() {
            long size = 0;
            for (Array array : this.arrays.values()) {
                size += array.inGroup ? (array.width - 2) * 268435456L : 0;
            }
            return size;
        }

        /** @return pool-read's text for the pool's arrays named {@code specs}; others of its name are foreign */
        private String read(List<String> specs) {
            StringBuilder disks = new StringBuilder();
            this.disks.forEach((serial, node) -> {
                StringBuilder children = new StringBuilder();
                for (String label : this.partitions.get(serial)) {
                    children.append(children.isEmpty() ? "" : ", ").append("{\"name\": \"").append(node)
                        .append(label.substring(label.lastIndexOf('p') + 1)).append("\", \"type\": \"part\",")
                        .append(" \"partlabel\": \"").append(label).append("\"}");
                }
                disks.append(disks.isEmpty() ? "" : ",\n").append("{\"name\": \"").append(node)
                    .append("\", \"type\": \"disk\", \"serial\": \"").append(serial).append("\", \"size\": ")
                    .append(List.of("D5", "D9", "D10", "D11").contains(serial) ? "3221225472"
                        : serial.equals("D6") ? "8001563222016"
                        : serial.equals("SYS") ? "10737418240" : "2147483648")
                    .append(children.isEmpty() ? "" : ", \"children\": [" + children + "]").append('}');
            });
            StringBuilder md = new StringBuilder();
            this.arrays.forEach((number, array) -> {
                if (!specs.contains(number + ":" + array.uuid)) {
                    return;
                }
                String sync = "idle";
                String done = "none";
                if (array.readsLeft > 0) {
                    array.readsLeft--;
                    sync = "recover";
                    done = "50 / 100";
                } else {
                    array.rebuilding.clear();
                    if (array.copying != null) {
                        // The copy is done: the new drive takes the old one's role, the old one is marked faulty.
                        String from = array.copyingFrom;
                        String to = array.copying;
                        array.members.replaceAll(member -> member.equals(from) ? to : member);
                        array.faulty.add(from);
                        array.copying = null;
                    }
                }
                md.append("@@array hoh-tank-p").append(number).append("\nMD_LEVEL=raid6\n");
                int role = 0;
                for (String member : array.members) {
                    String node = this.disks.containsKey(member) ? this.disks.get(member) + number : member;
                    md.append("MEMBER_").append(node).append('=').append(role++).append(" in_sync\n");
                }
                for (String member : array.faulty) {
                    String node = this.disks.containsKey(member) ? this.disks.get(member) + number : member;
                    md.append("MEMBER_").append(node).append("=none faulty\n");
                }
                if (array.inGroup) {
                    long size = (array.width - 2) * 268435456L;
                    md.append("PV_SIZE=").append(size).append("\nPV_USED=").append(size).append('\n');
                }
                md.append("ARRAY_STATE=clean\nDEGRADED=").append(array.degraded()).append("\nSYNC_ACTION=")
                    .append(sync).append("\nSYNC_COMPLETED=").append(done).append("\nCONSISTENCY=journal\n");
            });
            StringBuilder journals = new StringBuilder();
            for (String journal : this.journals) {
                journals.append("  ").append(journal).append(" 67108864\n");
            }
            return "@@disks\n{\"blockdevices\": [\n" + disks + "\n]}\n@@md\n" + md + "@@foreign\n"
                + (this.foreign == null ? "" : this.foreign + "\n") + "@@fast\n  hoh_fast 1069547520 1069547520\n"
                + "@@journals\n" + journals + "@@vg\n" + (this.volume ? "  hoh_tank " + this.groupSize() + " "
                    + (this.groupSize() - this.volumeSize) + "\n" : "")
                + "@@segments\n@@fs\n" + (this.volume ? "TYPE=btrfs\nLABEL=tank\n" : "") + "@@mount\n"
                + (this.volume ? "/srv/pool/tank /dev/mapper/hoh_tank-data btrfs\n" : "") + "@@fsmin\n"
                + (this.volume ? this.fsMin + "\n" : "");
        }
    }

    /**
     * The journey's server as its helper answers a pool of drives as they are: pool-join's read of four Btrfs drives
     * (D1 a whole disk labelled botany, D2 on partition 1, D3 labelled argon, D4 holding a snapshot) and of D5's ext4,
     * its state while drives come and go, and the shared folder's group from the machine's ledger.
     */
    static final class JoinMachine implements HostShell {

        static final String U1 = "11111111-1111-4111-8111-111111111111";
        static final String U2 = "22222222-2222-4222-8222-222222222222";
        static final String U3 = "33333333-3333-4333-8333-333333333333";

        /** One helper call: its verb and its arguments. */
        private static final Pattern HELPER = Pattern.compile("hohenheim-helper' ([a-z-]+)((?: '[^']*')*); else");

        /** btrfs-progs' stamp of a scrub's start, in UTC as the helper asks it. */
        private static final DateTimeFormatter CTIME = DateTimeFormatter.ofPattern("EEE MMM ppd HH:mm:ss yyyy",
            Locale.ENGLISH).withZone(ZoneOffset.UTC);

        private static final Map<String, String> READ = Map.of(
            "D1", "@@drive D1 0 btrfs 2147483648\n@@fs D1 " + U1 + " botany\n@@space D1 2147483648 1100000000\n"
                + "@@top D1 8001 8002 2775 videos\n@@top D1 8003 8003 777 downloads\n@@loosefile D1 key.pub\n"
                + "@@loose D1 1\n",
            "D2", "@@drive D2 1 btrfs 2147483648\n@@fs D2 " + U2 + " \n@@space D2 2147483648 1100000000\n"
                + "@@top D2 8001 8002 2775 videos\n@@top D2 8001 8003 775 audio\n@@loose D2 0\n",
            "D3", "@@drive D3 0 btrfs 2147483648\n@@fs D3 " + U3 + " argon\n@@space D3 2147483648 1100000000\n"
                + "@@top D3 8001 8002 2775 videos\n@@top D3 8007 100 777 roel\n@@loose D3 0\n",
            "D4", "@@drive D4 0 btrfs 2147483648\n@@fs D4 44444444-4444-4444-8444-444444444444 belzagor\n"
                + "@@space D4 2147483648 1000\n@@subvolume D4 snapshot snap-2024\n@@subvolume D4 subvolume snap-2024\n"
                + "@@top D4 0 0 755 snap-2024\n@@loose D4 0\n",
            "D5", "@@drive D5 0 ext4 3221225472\n");

        /** What read's walk sums under each top folder of a drive; a look walks nothing. */
        private static final Map<String, String> SIZES = Map.of(
            "D1", "@@topsize D1 600000000 videos\n@@topsize D1 400000000 downloads\n",
            "D2", "@@topsize D2 700000000 videos\n@@topsize D2 300000000 audio\n",
            "D3", "@@topsize D3 800000000 videos\n@@topsize D3 450000000 roel\n");

        final List<String> calls = new ArrayList<>();
        final Set<String> away = new LinkedHashSet<>();
        final List<String> joined = new ArrayList<>();
        int conflicts = 3;
        /** Whether the pool's units on the machine carry this helper's text; units writes them when they do not. */
        boolean unitsCurrent = true;
        /** How often units wrote them. */
        int unitsWritten;
        /** Per member, how many folders lie at its root beside the pool's own. */
        final Map<String, Integer> outside = new LinkedHashMap<>();
        /** Per member, the epoch second of its udev mark of a loss. */
        final Map<String, Long> lost = new LinkedHashMap<>();
        /** The programs of a pool of drives as they are the machine lacks until programs-install brings them. */
        final Set<String> lacking = new LinkedHashSet<>();
        /** Per member, its scrub as btrfs keeps it and whether its unit runs; none before its first. */
        final Map<String, Scrub> scrubs = new LinkedHashMap<>();
        /** Per member, the kernel's lines naming its damaged blocks. */
        final Map<String, String> kernel = new LinkedHashMap<>();
        /** Per member's filesystem, the errors its counters hold. */
        final Map<String, Long> counters = new LinkedHashMap<>();
        /** The machine's clock, at which a scrub starts; null for the controller's. */
        @Nullable Instant clock;

        /** One member's scrub. */
        static final class Scrub {
            boolean active = true;
            String state = "running";
            Instant started;
            int percent;
            long uncorrectable;

            Scrub(@NonNull Instant started) {
                this.started = started;
            }

            /** @return what the helper's status prints of it, as btrfs-progs 6.14 does (EXPERIMENTS: Daystrom) */
            @NonNull String status() {
                return "@@unit " + (this.active ? "active" : "inactive") + "\nUUID:             x\nScrub started:    "
                    + CTIME.format(this.started) + "\nStatus:           " + this.state + "\nBytes scrubbed:   1.00GiB  ("
                    + this.percent + ".00%)\n@@raw\n\tuncorrectable_errors: " + this.uncorrectable + "\n";
            }
        }

        /** Ends every running scrub, having found {@code uncorrectable} blocks it could not repair. */
        void finish(long uncorrectable) {
            for (Scrub scrub : this.scrubs.values()) {
                if (scrub.active) {
                    scrub.active = false;
                    scrub.state = "finished";
                    scrub.uncorrectable = uncorrectable;
                }
            }
        }
        /** Whether D3's filesystem was relabelled since a reading: a look then reads its new label. */
        boolean relabelled;

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            if (PrivilegedHelper.POOL_DRIVES_LINES.equals(script)) {
                return new Result(0, INVENTORY.formatted(""));
            }
            if ("true".equals(script) || script.contains("hohenheim-volume-kept")) {
                return new Result(0, "");
            }
            if (script.startsWith("p=") && script.contains("df -B1")) {
                return new Result(0, "6442450944 3142450944");
            }
            if (script.startsWith("p=")) {
                return new Result(0, "/srv/pool/tardis\nfuse.mergerfs\nrw,relatime,allow_other\n"
                    + "target=/srv/pool/tardis");
            }
            if (script.startsWith("PATH=")) {
                StringBuilder answer = new StringBuilder();
                for (ServerProgram program : ProgramUses.JOINED_POOLS.programs()) {
                    answer.append(this.lacking.contains(program.command()) ? "missing " : "present ")
                        .append(program.command()).append('\n');
                }
                return new Result(0, answer.toString());
            }
            if (script.equals(StorageHealthSources.BTRFS.lines(this))) {
                StringBuilder counted = new StringBuilder();
                this.counters.forEach((uuid, errors) -> counted.append("fs ").append(uuid).append("\ndev 1 missing=0\n")
                    .append("write_errs 0\nread_errs 0\nflush_errs 0\ncorruption_errs ").append(errors)
                    .append("\ngeneration_errs 0\n"));
                return new Result(0, counted.toString());
            }
            Matcher call = HELPER.matcher(script);
            assertThat(call.find()).as("a helper arm: " + script).isTrue();
            List<String> args = new ArrayList<>(List.of(call.group(2).replace("'", "").trim().split(" ")));
            this.calls.add(call.group(1) + " " + String.join(" ", args));
            if (call.group(1).equals("volume-group")) {
                return new Result(0, "8002");
            }
            if (call.group(1).equals("programs-install")) {
                StringBuilder said = new StringBuilder();
                for (String program : args) {
                    said.append(this.lacking.remove(program) ? "installed " : "present ").append(program).append('\n');
                }
                return new Result(0, said.toString());
            }
            if (call.group(1).equals("pool-check")) {
                return this.check(args);
            }
            if (!call.group(1).equals("pool-join")) {
                return new Result(0, "");
            }
            List<String> named = args.subList(2, args.size());
            return switch (args.get(1)) {
                case "read", "look" -> {
                    StringBuilder read = new StringBuilder();
                    // A drive holding nothing the journey names (D6 behind the allowed controller) reads empty.
                    named.forEach(serial -> read.append(READ.getOrDefault(serial, "@@drive " + serial + " 0 - 0\n")));
                    if (args.get(1).equals("look")) {
                        yield new Result(0, this.relabelled ? read.toString().replace(" argon\n", " argon2\n")
                            : read.toString());
                    }
                    // The walk: each top folder's bytes, and the paths with another copy on D1 and D3, D1's showing.
                    named.forEach(serial -> read.append(SIZES.getOrDefault(serial, "")));
                    boolean both = named.contains("D1") && named.contains("D3");
                    if (both && this.conflicts > 0) {
                        read.append("@@overlap ").append(this.conflicts).append(" D1=0,D3=1\n");
                    }
                    yield new Result(0, read + "@@conflicts " + (both ? this.conflicts : 0) + "\n");
                }
                case "state" -> {
                    StringBuilder state = new StringBuilder();
                    for (String uuid : named) {
                        boolean there = !this.away.contains(uuid);
                        state.append("@@member ").append(uuid).append(there ? " present mounted\n"
                            : " away unmounted\n");
                        if (there) {
                            state.append("@@space ").append(uuid).append(" 2147483648 1100000000\n");
                            state.append("@@outside ").append(uuid).append(' ')
                                .append(this.outside.getOrDefault(uuid, 0)).append('\n');
                        }
                        if (this.lost.containsKey(uuid)) {
                            state.append("@@lost ").append(uuid).append(' ').append(this.lost.get(uuid)).append('\n');
                        }
                    }
                    yield new Result(0, state + (this.joined.isEmpty() ? "@@join closed\n@@immutable yes\n"
                        : "@@join mounted\n@@passthrough rw\n"));
                }
                case "watch" -> new Result(0, "@@watch " + this.watched(named.subList(2, named.size())) + "\n");
                case "adopt" -> {
                    this.joined.clear();
                    this.joined.addAll(named.subList(2, named.size()));
                    yield new Result(0, "adopted");
                }
                case "open" -> {
                    this.joined.clear();
                    this.joined.addAll(named);
                    named.forEach(this.lost::remove);
                    yield new Result(0, "opened");
                }
                case "close" -> {
                    this.joined.clear();
                    yield new Result(0, "closed");
                }
                case "conflicts" -> new Result(0, "@@conflicts " + this.conflicts + "\n");
                case "units" -> {
                    if (this.unitsCurrent) {
                        yield new Result(0, "units current");
                    }
                    this.unitsCurrent = true;
                    this.unitsWritten++;
                    yield new Result(0, "units written");
                }
                case "release" -> {
                    this.joined.clear();
                    yield new Result(0, "released");
                }
                default -> new Result(64, "usage");
            };
        }

        /** @return what the helper's watch says of the join and the members {@code uuids} now */
        String watched(@NonNull List<String> uuids) {
            StringBuilder watched = new StringBuilder(this.joined.isEmpty() ? "closed" : "mounted");
            for (String uuid : uuids) {
                watched.append(',').append(uuid).append(this.away.contains(uuid) ? ":away" : ":present")
                    .append(this.lost.containsKey(uuid) ? ":lost" : "");
            }
            return watched.toString();
        }

        /** @return what pool-check's form for one member answers: {@code <pool> scrub <uuid> <verb> [<epoch>]} */
        private @NonNull Result check(@NonNull List<String> args) {
            String uuid = args.get(2);
            Scrub scrub = this.scrubs.get(uuid);
            return switch (args.get(3)) {
                case "start", "resume" -> {
                    if (scrub != null && scrub.active) {
                        yield new Result(0, "running");
                    }
                    this.scrubs.put(uuid, new Scrub(this.clock != null ? this.clock : Now.instant()));
                    yield new Result(0, "started");
                }
                case "stop" -> {
                    if (scrub != null) {
                        scrub.active = false;
                        scrub.state = "aborted";
                    }
                    yield new Result(0, "stopped");
                }
                case "status" -> new Result(0, scrub == null ? "@@unit inactive\n\tno stats available\n@@raw\n"
                    : scrub.status());
                case "findings" -> new Result(0, this.kernel.getOrDefault(uuid, ""));
                default -> new Result(64, "usage");
            };
        }
    }

    /**
     * The journey's server as its helper answers a pool of one drive: pool-one's read of D9 (an old ZFS pool's member,
     * whole-disk style), D10 (ext4, mounted), D11 (no read names it), D7 (a part of a pool) and the system's drive;
     * the drive's filesystem once made, there or away; pool-admit.
     */
    static final class OneMachine implements HostShell {

        static final String UUID = "55555555-5555-4555-8555-555555555555";

        private static final Pattern HELPER = Pattern.compile("hohenheim-helper' ([a-z-]+)((?: '[^']*')*); else");

        final List<String> calls = new ArrayList<>();
        final Map<String, String> reads = new LinkedHashMap<>(Map.of(
            "D9", "@@disk D9 3221225472 1\n@@table gpt\n@@part 1 3212836864 - Solaris /usr & Apple ZFS\n"
                + "@@part 2 1048576 - EFI System\n@@part 9 8388608 - Solaris reserved 1\n@@sig 0 PMBR \n@@sig 0 gpt \n"
                + "@@sig 1 zfs_member rusty\n@@sig 1 zfs_member rusty\n@@sig 1 zfs_member rusty\n"
                + "@@sig 1 zfs_member rusty\n@@sig 2 vfat \n@@sig 2 vfat \n@@sig 2 vfat \n",
            "D10", "@@disk D10 3221225472 0\n@@table \n@@sig 0 ext4 films\n@@mount /mnt/films\n",
            "D11", "@@disk D11 3221225472 0\n@@table \n@@blank no\n",
            "D7", "@@disk D7 2147483648 0\n@@table gpt\n@@part 1 2146435072 hoh-tank-p1 Linux RAID\n"
                + "@@sig 0 PMBR \n@@sig 0 gpt \n@@sig 1 linux_raid_member pool-journey:hoh-tank-p1\n",
            "SYS", "@@disk SYS 10737418240 0\n@@table dos\n@@part 1 10736369664 - Linux\n@@sig 0 dos \n"
                + "@@sig 1 ext4 \n@@mount /\n"));
        boolean admitted;
        boolean mounted;
        boolean away;

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            if (PrivilegedHelper.POOL_DRIVES_LINES.equals(script)) {
                return new Result(0, INVENTORY.formatted(this.admitted ? " 'D9'" : ""));
            }
            if ("true".equals(script) || script.contains("hohenheim-volume-kept")) {
                return new Result(0, "");
            }
            if (script.startsWith("p=") && script.contains("df -B1")) {
                return new Result(0, "3221225472 1000000");
            }
            if (script.startsWith("p=")) {
                return new Result(0, "/srv/pool/fast1\nxfs\nrw,noatime,attr2,inode64,logbufs=8,prjquota\n"
                    + "target=/srv/pool/fast1");
            }
            if (script.startsWith("PATH=")) {
                StringBuilder answer = new StringBuilder();
                for (ServerProgram program : ProgramUses.SINGLE_DRIVE_POOLS.programs()) {
                    answer.append("present ").append(program.command()).append('\n');
                }
                return new Result(0, answer.toString());
            }
            Matcher call = HELPER.matcher(script);
            if (!call.find()) {
                return new Result(0, "");
            }
            List<String> args = new ArrayList<>(List.of(call.group(2).replace("'", "").trim().split(" ")));
            this.calls.add(call.group(1) + " " + String.join(" ", args));
            if (call.group(1).equals("pool-admit")) {
                this.admitted = true;
                return new Result(0, "admitted " + args.getFirst());
            }
            if (!call.group(1).equals("pool-one")) {
                return new Result(0, "");
            }
            return switch (args.get(1)) {
                case "read" -> new Result(0, this.reads.getOrDefault(args.get(2), ""));
                case "make" -> {
                    this.mounted = true;
                    yield new Result(0, "made " + UUID + "\n");
                }
                case "state" -> new Result(0, "@@member " + UUID + (this.away ? " away" : " present")
                    + (this.mounted ? " mounted\n@@space " + UUID + " 3221225472 1000000\n@@join mounted\n"
                    : " unmounted\n@@join closed\n"));
                case "watch" -> new Result(0, "@@watch " + this.watched() + "\n");
                case "open" -> {
                    this.mounted = true;
                    yield new Result(0, "opened");
                }
                case "close" -> {
                    this.mounted = false;
                    yield new Result(0, "closed");
                }
                case "release" -> new Result(0, "released empty");
                default -> new Result(64, "usage");
            };
        }

        /** @return what the helper's watch says of the place and its filesystem now */
        String watched() {
            return (this.mounted ? "mounted" : "closed") + "," + UUID + (this.away ? ":away" : ":present");
        }
    }
}
