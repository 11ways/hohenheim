package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.hohenheim.model.DiskPoolModel;
import be.elevenways.hohenheim.model.DiskPoolPartModel;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostDrives;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.HostStorage;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordReadLines;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A disk pool judged, previewed, made and taken back on composed helper output: every refusal in its words before
 * anything is touched, the journal written before each step, and the decision a settle takes at every step boundary.
 *
 * AIDEV-NOTE: the helper's output here is composed in the shapes DiskPoolLiveTest reads from Debian 13's lsblk, mdadm
 * and LVM; the commands themselves are proven only there, on a real kernel in a throwaway virtual machine. Each rule
 * is asserted once here, without a machine.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class DiskPoolJourneyTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String SERVER = "pool-journey";

    /** Parts of 256 MiB and journals of 64 MiB: the rule at the scale of small disks. */
    private static final DiskPools.Sizing SMALL = new DiskPools.Sizing(256, 64);

    private static final LocaleChain ENGLISH = LocaleChain.ofTags("en");

    /** One helper call: the verb and its arguments, then the journal's step when it ran. */
    private static final Pattern CALL = Pattern.compile("hohenheim-helper' (pool-[a-z]+)((?: '[^']*')*); else");

    /** The good request: four drives of 2 GiB and one of 3 GiB holding a filesystem, named to be erased. */
    private static final DiskPools.Request TANK = new DiskPools.Request("tank", List.of("D1", "D2", "D3", "D4", "D5"),
        List.of("D5"));

    /**
     * 1. The inventory says which drives a pool may erase, by serial or by the controller they hang off, and a drive's
     *    size reads as its label says it. 2. The preview is the plan in words. 3. A making its caller stops is taken
     *    back, its journal written before each step. 4. A making whose server stops answering keeps its journal.
     *    5. The next contact with a drive gone takes it back.
     */
    @Test
    void aPoolIsJudgedMadeAndTakenBackByItsJournal() {
        Db.run(APP.database(), () -> {
            Row server = server();
            try {
                // 1. Allowed by serial (D1 to D5) or by controller (D6, behind 0000:00:1f.2); D7 and the system disk
                //    are not. Sizes read as a drive's label: the 8 TB drive is 8 TB, a 2 GiB disk 2.1 GB.
                Map<String, Boolean> allowed = new java.util.TreeMap<>();
                for (Row drive : Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID))) {
                    allowed.put(drive.get(HostDriveModel.IDENTITY), drive.get(HostDriveModel.POOL_ALLOWED));
                }
                assertThat(allowed).as("step 1: allowed by serial or controller, never otherwise")
                    .containsExactlyEntriesOf(new java.util.TreeMap<>(Map.of("D1", true, "D2", true, "D3", true,
                        "D4", true, "D5", true, "D6", true, "D7", false, "SYS", false)));
                List<String> lines = readLines(server);
                assertThat(lines).as("step 1: the read says it, the size as the label does")
                    .anySatisfy(line -> assertThat(line).startsWith("drive D6: ").contains(", 8 TB, ")
                        .endsWith(". A disk pool may use it"))
                    .anySatisfy(line -> assertThat(line).startsWith("drive D1: ").contains(", 2.1 GB, "))
                    .anySatisfy(line -> assertThat(line).startsWith("drive D7: ")
                        .endsWith(". Not allowed for a disk pool"));

                // 2. The preview: usable, protection, what waits and why, the fast drives' share.
                Machine machine = new Machine(true);
                assertThat(said(new DiskPools(SMALL).preview(server, TANK, machine))).as("step 2: the plan")
                    .isEqualTo("tank: 3.2 GB usable, two drives may fail (2.1 GB set aside for that). 1.1 GB on 1"
                        + " drive waits for 3 more drives of at least 2.1 GB. 4 parts are planned and 2 are built now;"
                        + " their write journals take 128 MB of the fast drives now and 256 MB once every part is"
                        + " built. Ready within minutes.");
                assertThat(machine.calls).as("step 2: a preview only reads").containsExactly("pool-read tank @-");

                // 3. Stopped once its parts are built: the journal names each step before it acts, and everything
                //    is taken back, last made first; the pool's rows and its drives' role are gone.
                machine.calls.clear();
                assertThatThrownBy(() -> new DiskPools(SMALL).make(server, TANK, machine, stopAfter(
                    DiskPoolSteps.Stage.PARTS, () -> { })))
                    .isInstanceOf(Violations.class).satisfies(refused -> assertThat(said((Violations) refused))
                        .isEqualTo("tank could not be made (its caller asked it to stop); everything it had done was"
                            + " taken back"));
                assertThat(machine.calls).as("step 3: the steps, each after its journal, then taken back")
                    .containsExactly("pool-read tank @-",
                        "pool-claim tank D1 1:0:256 2:256:256 3:512:256 4:768:256 @claim",
                        "pool-claim tank D2 1:0:256 2:256:256 3:512:256 4:768:256 @claim",
                        "pool-claim tank D3 1:0:256 2:256:256 3:512:256 4:768:256 @claim",
                        "pool-claim tank D4 1:0:256 2:256:256 3:512:256 4:768:256 @claim",
                        "pool-claim tank D5 1:0:256 2:256:256 3:512:256 4:768:256 @claim",
                        "pool-journal tank make 1 64 @part:1", "pool-part tank make 1 D1 D2 D3 D4 D5 @part:1",
                        "pool-journal tank make 2 64 @part:2", "pool-part tank make 2 D1 D2 D3 D4 D5 @part:2",
                        "pool-volume tank remove @part:2", "pool-read tank @part:2",
                        "pool-part tank remove 4 @part:2", "pool-journal tank remove 4 @part:2",
                        "pool-part tank remove 3 @part:2", "pool-journal tank remove 3 @part:2",
                        "pool-part tank remove 2 @part:2", "pool-journal tank remove 2 @part:2",
                        "pool-part tank remove 1 @part:2", "pool-journal tank remove 1 @part:2",
                        "pool-claim tank D1 release @part:2", "pool-claim tank D2 release @part:2",
                        "pool-claim tank D3 release @part:2", "pool-claim tank D4 release @part:2",
                        "pool-claim tank D5 release @part:2");
                assertThat(Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)))
                    .as("step 3: the pool is forgotten").isEmpty();
                assertThat(Models.get(HostDriveModel.class).findByServerId(server.get(HostModel.ID)))
                    .as("step 3: no drive has a role").allMatch(drive -> drive.get(HostDriveModel.POOL_ID) == null
                        && drive.get(HostDriveModel.POOL_ROLE) == null);

                // 4. The server stops answering once the parts are built (a power cut): the making says so and keeps
                //    its journal at the step it was about to take, going forward.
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
                assertThat(Models.get(DiskPoolPartModel.class).findByPoolId(pool.get(DiskPoolModel.ID)))
                    .as("step 4: every planned part is recorded").hasSize(4);

                // 5. The next contact: D3 is gone, so the making cannot finish and is taken back without a person.
                machine.answering = true;
                machine.calls.clear();
                Machine without = new Machine(false);
                List<Microcopy> settled = new DiskPools(SMALL).settle(server, without);
                assertThat(settled).as("step 5: one pool settled").hasSize(1);
                assertThat(said(settled.get(0))).as("step 5: taken back")
                    .isEqualTo("The interrupted making of tank on " + SERVER + " was taken back: its drives are empty");
                assertThat(without.calls).as("step 5: D3 is passed over").contains("pool-claim tank D4 release @volume")
                    .doesNotContain("pool-claim tank D3 release @volume");
                assertThat(Models.get(DiskPoolModel.class).findByServerId(server.get(HostModel.ID)))
                    .as("step 5: forgotten").isEmpty();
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
                "D4", "D5", "D9"), List.of("D5")), SMALL, null, SERVER + " has no drive with serial D9 now."),
            Arguments.of("a helper older than the pool", TANK, SMALL, PrivilegedHelper.TOO_OLD, "A disk pool needs the"
                + " privileged helper of version 10 on this server; its page says how to bring it level."));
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
                Machine machine = new Machine(true);
                machine.refusing = helper;
                assertThat(said(new DiskPools(sizing).preview(server, request, machine))).as(row)
                    .isEqualTo(request.name() + " cannot be made: " + refusal);
                assertThatThrownBy(() -> new DiskPools(sizing).make(server, request, machine, DiskPools.Progress.NONE))
                    .as(row + ": the making refuses the same, touching nothing").isInstanceOf(Violations.class);
                assertThat(machine.calls).as(row + ": only read").allMatch(call -> call.startsWith("pool-read "));
            } finally {
                HardDeletes.row(Models.get(HostModel.class), server);
            }
        });
    }

    /** Every step boundary of a making of two built parts: whether a settle finishes it or takes it back. */
    static Stream<String> boundaries() {
        return DiskPoolSteps.making(2).stream().map(DiskPoolSteps.Step::token);
    }

    @ParameterizedTest(name = "cut before {0}")
    @MethodSource("boundaries")
    void aMakingCutAtABoundaryIsFinishedWhileItsDrivesAreThere(String reached) {
        List<String> planned = List.of("D1", "D2", "D3", "D4", "D5");
        // 1. Every drive there: finished (by every step again, each asking the machine first).
        assertThat(DiskPoolSteps.decide("forward", reached, planned, List.of("D5", "D4", "D3", "D2", "D1", "D6")))
            .as("1: finished").isEqualTo(DiskPoolSteps.Decision.FINISH);
        // 2. A drive gone, a journal already taking back, or a step this build does not know: taken back.
        assertThat(DiskPoolSteps.decide("forward", reached, planned, List.of("D1", "D2", "D4", "D5")))
            .as("2: a drive gone").isEqualTo(DiskPoolSteps.Decision.TAKE_APART);
        assertThat(DiskPoolSteps.decide("undo", reached, planned, planned)).as("2: taking back goes on")
            .isEqualTo(DiskPoolSteps.Decision.TAKE_APART);
        assertThat(DiskPoolSteps.decide("forward", reached + "x", planned, planned)).as("2: an unknown step")
            .isEqualTo(DiskPoolSteps.Decision.TAKE_APART);
    }

    /** @return the journey's server, made anew with its drives as a sweep read them */
    private static @NonNull Row server() {
        HostModel hosts = Models.get(HostModel.class);
        Row old = hosts.findByName(SERVER);
        if (old != null) {
            HardDeletes.row(hosts, old);
        }
        Row server = hosts.createEmptyRow();
        server.set(HostModel.NAME, SERVER);
        server.set(HostModel.MODE, HostModel.MODE_SSH);
        hosts.save(server);
        List<HostDrives.Listed> listed = HostDrives.parse(INVENTORY, 0);
        HostDrives.record(server, new HostStorage.Read(Map.of(), listed), Now.instant());
        return hosts.findByName(SERVER);
    }

    /**
     * The helper's pool-drives of the journey's server (util-linux lsblk -J -b, the by-path links, the helper's own
     * POOL_* lines): four disks of 2 GiB, one of 3 GiB holding the ext4 filesystem films3, an 8 TB drive behind the
     * allowed controller, one of 2 GiB nobody allowed and the system disk.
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
          {"name": "vda", "type": "disk", "size": 10737418240, "serial": "SYS", "children": [
            {"name": "vda1", "type": "part", "fstype": "ext4", "mountpoint": "/"}]}
        ]}
        @@paths
        pci-0000:00:1f.2-ata-1 /dev/sdf
        @@allowed
        POOL_DRIVES=('D1' 'D2' 'D3' 'D4' 'D5')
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
        return said;
    }

    /** @return a progress whose stage {@code at} done runs {@code then} and asks to stop; null stage: after PARTS */
    private static DiskPools.@NonNull Progress stopAfter(DiskPoolSteps.Stage at, @NonNull Runnable then) {
        return new DiskPools.Progress() {
            private boolean stop;

            @Override
            public void stepDone(DiskPoolSteps.@NonNull Stage stage, @NonNull Microcopy words) {
                if (stage == DiskPoolSteps.Stage.PARTS) {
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

    /** The journey's server as its helper answers: what pool-read prints, every other arm done. */
    private static final class Machine implements HostShell {

        private final List<String> calls = new ArrayList<>();
        private final boolean withD3;
        private boolean answering = true;
        private String refusing;

        Machine(boolean withD3) {
            this.withD3 = withD3;
        }

        @Override
        public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
            if (!this.answering) {
                return new Result(255, "ssh: connect to host: No route to host");
            }
            if (PrivilegedHelper.POOL_DRIVES_LINES.equals(script)) {
                return new Result(0, INVENTORY);
            }
            if ("true".equals(script)) {
                return new Result(0, "");
            }
            if (this.refusing != null) {
                this.calls.add("pool-read refused @-");
                return new Result(1, this.refusing);
            }
            Matcher call = CALL.matcher(script);
            assertThat(call.find()).as("a pool arm through the helper: " + script).isTrue();
            String args = call.group(2).replace("'", "");
            Row journal = Models.get(DiskPoolJournalModel.class).find().noCache().first();
            this.calls.add(call.group(1) + args + " @" + (journal == null ? "-"
                : journal.get(DiskPoolJournalModel.STEP)));
            return call.group(1).equals("pool-read") ? new Result(0, read(this.withD3)) : new Result(0, "done");
        }
    }

    /** @return pool-read of a server whose pool drives are empty, its fast group with 1020 MiB free */
    private static @NonNull String read(boolean withD3) {
        StringBuilder disks = new StringBuilder();
        String[][] all = {{"sda", "D1", "2147483648"}, {"sdb", "D2", "2147483648"}, {"sdc", "D3", "2147483648"},
            {"sdd", "D4", "2147483648"}, {"sde", "D5", "3221225472"}, {"sdf", "D6", "8001563222016"},
            {"sdg", "D7", "2147483648"}, {"vda", "SYS", "10737418240"}};
        for (String[] disk : all) {
            if (!withD3 && disk[1].equals("D3")) {
                continue;
            }
            disks.append(disks.isEmpty() ? "" : ",\n").append("{\"name\": \"").append(disk[0])
                .append("\", \"type\": \"disk\", \"serial\": \"").append(disk[1]).append("\", \"size\": ")
                .append(disk[2]).append('}');
        }
        return "@@disks\n{\"blockdevices\": [\n" + disks + "\n]}\n@@md\n@@fast\n  hoh_fast 1069547520 1069547520\n"
            + "@@journals\n@@vg\n@@segments\n@@fs\n@@mount\n";
    }
}
