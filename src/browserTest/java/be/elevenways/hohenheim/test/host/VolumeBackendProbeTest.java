package be.elevenways.hohenheim.test.host;

import org.junit.jupiter.api.extension.RegisterExtension;
import be.elevenways.zenit.test.support.ServedApp;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.host.VolumeBackend;
import be.elevenways.hohenheim.host.VolumeBackendRegistry;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.StorageAreas;
import be.elevenways.hohenheim.server.host.VolumeBackends;
import be.elevenways.hohenheim.server.runtime.IncusRootDiskCount;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the volume probe concludes from real {@code stat -f} / {@code findmnt} output, and
 * that it fails CLOSED for everything it does not recognise.
 *
 * AIDEV-NOTE: the classification is tested against LITERAL probe output rather than a
 * mocked filesystem because that string IS the contract with the host -- the defect this
 * guards is reading "xfs" and promising a quota that only a {@code prjquota} mount can
 * enforce. The live btrfs lane runs on daystrom/nightstrom; here the local controller's own
 * root is probed for real and asserted only on the properties every filesystem must have.
 */
class VolumeBackendProbeTest {


    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    @Test
    @DisplayName("the probe reads the filesystem, and an unrecognised one refuses")
    void classificationIsEvidenceBased() {

        // 1. The probe names the FILESYSTEM it found. Whether this build can drive it is
        //    a separate fact on the member (isImplemented), never the probe's business.
        assertThat(classify("/data\nbtrfs\nrw,relatime,subvol=/x").backend())
            .as("step 1: btrfs is recognised").isEqualTo(HostFixtures.btrfs());
        assertThat(classify("/data\nzfs\nrw,xattr,noacl").backend())
            .as("step 1: zfs is recognised too")
            .isEqualTo(HostFixtures.zfs());

        // 2. XFS is the whole reason the mount options are read: the SAME fstype answers
        //    differently depending on whether project quota is actually on.
        assertThat(classify("/data\nxfs\nrw,relatime,attr2,prjquota").backend())
            .as("step 2: xfs WITH prjquota can enforce a quota")
            .isEqualTo(HostFixtures.xfs());
        assertThat(classify("/data\nxfs\nrw,relatime,attr2,inode64").backend())
            .as("step 2: xfs WITHOUT it cannot, and must not claim it")
            .isEqualTo(VolumeBackend.NONE);
        assertThat(classify("/data\nxfs\nrw,relatime,attr2,inode64").detail())
            .as("step 2: and the row says why, so an operator can fix it")
            .contains("prjquota");
        // 2b. A storage area is a mount point: the probe names the one its path lies on, which a registration reads.
        VolumeBackends.Detection fast = classify("/srv/fast\nxfs\nrw,prjquota\ntarget=/srv/fast");
        assertThat(List.of(fast.backend(), fast.mountedAt("/srv/fast"), fast.mountedAt("/srv")))
            .as("step 2b: the mount point is read beside the kind")
            .containsExactly(HostFixtures.xfs(), true, false);

        // 3. Everything else fails CLOSED. ext4 and tmpfs are what the controller and every
        //    CI runner actually have, so this is the common answer, not the exotic one.
        for (String fstype : List.of("ext2/ext3", "tmpfs", "overlayfs", "wat")) {
            assertThat(classify("/data\n" + fstype + "\nrw,relatime").backend())
                .as("step 3: '%s' promises nothing", fstype)
                .isEqualTo(VolumeBackend.NONE);
        }

        // 4. A probe that ran but named no filesystem is NONE too, never an exception and never a guess (a probe the
        //    host refused to run at all is UNCHECKED, HostCheckAndAdmitJourneyTest step 3b).
        assertThat(classify("").backend())
            .as("step 4: empty probe output is not a filesystem")
            .isEqualTo(VolumeBackend.NONE);

        // 5. (R12 B2) A btrfs root says whether it counts what its folders hold. Off, the check warns in words with
        //    the command that switches it on; on, it passes; a root whose accounting was not read, or another
        //    filesystem, says nothing. Red on eb5e8894: nothing read it, and a fresh root's first limit went unjudged.
        VolumeBackends.Detection off = classify("/data\nbtrfs\nrw,relatime\naccounting=off");
        assertThat(List.of(off.backend(), String.valueOf(off.accounting()), off.detail()))
            .as("step 5: the accounting line is no mount option")
            .containsExactly(HostFixtures.btrfs(), "false", "path=/data fstype=btrfs options=rw,relatime");
        HostPreflight.Check warned = VolumeBackends.accountingCheck(off);
        assertThat(List.of(warned.name(), warned.status())).as("step 5: off warns")
            .containsExactly(VolumeBackends.ACCOUNTING_CHECK, HostPreflight.STATUS_WARN);
        assertThat(warned.detail()).as("step 5: THE ASSERTION, in words with the command that switches it on")
            .contains("counts nothing yet").contains("sudo btrfs quota enable '/data'");
        assertThat(VolumeBackends.accountingCheck(classify("/data\nbtrfs\nrw\naccounting=on")).status())
            .as("step 5: on passes").isEqualTo(HostPreflight.STATUS_PASS);
        assertThat(VolumeBackends.accountingCheck(classify("/data\nbtrfs\nrw"))).as("step 5: unread says nothing")
            .isNull();
        assertThat(VolumeBackends.accountingCheck(classify("/data\nzfs\nrw"))).as("step 5: nor does zfs").isNull();
        // 5b. (daystrom 2026-12-08) A btrfs root that counts but whose count the kernel calls inconsistent keeps no
        //     size limit: its finding says so and that Hohenheim counts it again by itself, no command to type; one
        //     whose kernel flag could not be read is no kept count either, its own answer ("not known"), warned the
        //     same way and claiming nothing it does.
        record Counted(String line, VolumeBackends.Counted counted, String said, String finding) {}
        for (Counted row : List.of(
                new Counted("uncounted", VolumeBackends.Counted.NOT_KEPT, "size limits not kept",
                    "the filesystem calls that count inconsistent"),
                new Counted("unknown", VolumeBackends.Counted.NOT_KNOWN, "not known whether size limits are kept",
                    "whether that count is kept could not be read"))) {
            VolumeBackends.Detection read = classify("/data\nbtrfs\nrw\naccounting=" + row.line());
            HostPreflight.Check recount = VolumeBackends.accountingCheck(read);
            assertThat(List.of(read.backend(), read.counted(), read.detail().contains(row.said()), recount.status()))
                .as("step 5b: %s: still btrfs, said so, and warned", row.line())
                .containsExactly(HostFixtures.btrfs(), row.counted(), true, HostPreflight.STATUS_WARN);
            assertThat(recount.detail()).as("step 5b: THE ASSERTION, %s in words, no command", row.line())
                .contains(row.finding()).doesNotContain("btrfs quota").doesNotContain("sudo");
            assertThat(recount.detail().contains("Hohenheim counts it again by itself"))
                .as("step 5b: %s says Hohenheim counts it again where it does", row.line())
                .isEqualTo(row.counted() == VolumeBackends.Counted.NOT_KEPT);
        }
        assertThat(HostPreflight.declaredCheck(VolumeBackends.ACCOUNTING_CHECK))
            .as("step 5: a check the batteries keep, worded and with its fix").isTrue();
        assertThat(HostPreflight.declaredCheck(IncusRootDiskCount.POOL_ACCOUNTING_CHECK))
            .as("step 5: so is the storage pools' own").isTrue();
    }

    @Test
    @DisplayName("every kind declares its facts, its former token reads as its id, and an unknown one fails closed")
    void capabilitiesAndTokensAgree() {

        // 1. The facts placement, backups and moves read, declared per member: size limit, instant snapshot, put back
        //    keeping snapshots, in-place mark, fast synchronous writes. NONE and UNCHECKED offer nothing.
        record Facts(String kind, boolean quota, boolean snapshot, boolean putsBack, boolean inPlace, boolean fast) {}
        List<Facts> declared = List.of(
            new Facts("btrfs", true, true, true, true, false),
            new Facts("zfs", true, true, false, false, false),
            new Facts("xfs_prjquota", true, false, true, true, true),
            new Facts("none", false, false, false, false, false),
            new Facts("unchecked", false, false, false, false, false));
        for (Facts facts : declared) {
            VolumeBackend kind = VolumeBackend.resolve(facts.kind());
            assertThat(new Facts(facts.kind(), kind.supportsQuota(), kind.supportsSnapshot(),
                kind.putsBackKeepingSnapshots(), kind.supportsOverwriteInPlace(), kind.fastSynchronousWrites()))
                .as("step 1: %s declares its facts", facts.kind()).isEqualTo(facts);
        }
        assertThat(VolumeBackend.NONE.filesystemEnforcesQuota())
            .as("step 1: and NONE's filesystem could not enforce a limit either").isFalse();

        // 2. The stored value is the kind's id; the tokens servers stored before kinds were a registry read as it.
        for (VolumeBackend kind : VolumeBackendRegistry.REGISTRY) {
            assertThat(VolumeBackend.forToken(kind.token()))
                .as("step 2: '%s' round-trips", kind.token()).isSameAs(kind);
        }
        assertThat(VolumeBackend.forToken("btrfs")).as("step 2: a former token reads as today's id")
            .isSameAs(HostFixtures.btrfs());
        assertThat(VolumeBackend.forToken("BTRFS")).as("step 2: a Java name is not a token").isNull();
        assertThat(VolumeBackend.forToken("ext4")).as("step 2: an unknown token resolves to nothing").isNull();
        assertThat(VolumeBackend.forToken(null)).isNull();

        // 3. resolve() is the read a host row takes: absent (never probed) reads as not checked, unknown folds onto
        //    the refusing member, and neither is capable.
        assertThat(VolumeBackend.resolve(null)).as("step 3: never probed reads as not checked")
            .isSameAs(VolumeBackend.UNCHECKED);
        assertThat(VolumeBackend.resolve(null).supportsQuota()).as("step 3: and is not capable").isFalse();
        assertThat(VolumeBackend.resolve("hohenheim:ext4")).isSameAs(VolumeBackend.NONE);
    }

    @Test
    @DisplayName("the controller's own root is probed for real and stored on the host row")
    void theLocalHostIsProbedAndStored() {

        Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
        assertThat(local).as("the local host row exists").isNotNull();
        // What this machine's real probe stores would make the shared local host take folders for every later class
        // on the fork: its first area is put back as it was.
        HostFixtures.LocalHostState before = HostFixtures.captureLocal();
        try {

            // 1. A REAL probe of a real path: whatever this machine runs, the probe answers a
            //    declared member and says what it saw.
            VolumeBackends.Detection detection = VolumeBackends.probe(local);
            assertThat(detection.backend()).as("step 1: the probe answers a declared member").isNotNull();
            assertThat(detection.detail()).as("step 1: and carries its evidence").isNotBlank();
            assertThat(detection.root()).as("step 1: naming the directory it probed")
                .isEqualTo(VolumeBackends.volumeRoot());

            // 2. Storing it makes the answer readable without re-probing, which is what
            //    placement depends on. It is bookkeeping of the check that probed it, so it writes no history: one
            //    Check again is one row on the host's Recent card, the report's.
            int changes = RecordedChanges.of(Models.get(HostModel.class), local.get(HostModel.ID)).size();
            VolumeBackends.store(local, detection);
            assertThat(RecordedChanges.of(Models.get(HostModel.class), local.get(HostModel.ID)))
                .as("step 2: storing the finding recorded no history change").hasSize(changes);
            Row reread = Models.get(HostModel.class).findById(HostModel.localHostId());
            assertThat(HostModel.volumeBackendOf(reread))
                .as("step 2: the stored token reads back as the same member")
                .isEqualTo(detection.backend());
            assertThat(StorageAreas.first(reread).probedAt())
                .as("step 2: and a never-probed host stays distinguishable from a probed one: its first storage area"
                    + " says")
                .isNotNull();
        } finally {
            before.restore();
        }
    }

    private static VolumeBackends.Detection classify(String probeOutput) {
        return VolumeBackends.classify("/data", probeOutput);
    }
}
