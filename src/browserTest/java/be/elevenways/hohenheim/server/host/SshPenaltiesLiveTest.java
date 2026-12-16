package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.HohenheimServedApp;
import be.elevenways.hohenheim.test.host.LiveIncusHost;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Db;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.test.support.ServedApp;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A server's sshd never penalising the addresses Hohenheim never bans, on a real sshd: one throwaway Debian 13
 * container on the test server with OpenSSH and the REAL helper installed by install-host.sh, written through
 * Hohenheim's own SshPenalties as the service user and as a root shell, its configuration broken beside the file and
 * the arm's own check refusing, and failed logins from an exempt and a penalised address.
 *
 * AIDEV-NOTE: never the test server's own sshd: the container is named {@code h1-<random>} and deleted at the end, also
 * when the test fails. The penalised source is a documentation address bound to the container's own loopback, so its
 * logins reach the container's sshd from an address outside the set. Measured by hand first (2026-12-16, OpenSSH
 * 10.0p2): the fifth failed login of an address outside the list is dropped, "drop connection #0 from
 * [198.51.100.7]:43921 on [127.0.0.1]:22 penalty: failed authentication", as Gobelijn logged the office's address.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@Tag("slow") // live lane: a real Incus host and a container; runs only when asked for by class
class SshPenaltiesLiveTest {

    @RegisterExtension
    static final ServedApp APP = HohenheimServedApp.app();

    private static final String PENALISED = "198.51.100.7";

    private static LiveIncusHost daystrom;
    private static String guest;
    private static HostShell.Shells shellsBefore;
    private static List<String> neverBanBefore;

    @Test
    void theServersSshNeverPenalisesTheAddressesHohenheimNeverBansOnRealSshd() throws Exception {
        daystrom = LiveIncusHost.requirePrimary();
        guest = "h1-" + UUID.randomUUID().toString().substring(0, 8);
        daystrom.hostCommand(300, "incus", "launch", "images:debian/13", guest);
        daystrom.guestRun(guest, "for i in $(seq 30); do ip -4 route | grep -q default && break; sleep 1; done;"
            + " apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends"
            + " openssh-server openssh-client sudo iproute2 >/dev/null && mkdir -p /srv/hoh-volumes", 600);
        daystrom.installHelper(guest, "--volume-root /srv/hoh-volumes");
        // The interim file Gobelijn holds, and the penalised address on the container's own loopback.
        daystrom.guestRun(guest, "printf 'PerSourcePenaltyExemptList 192.0.2.1/32\\n' > " + SshPenalties.INTERIM
            + " && ip addr add " + PENALISED + "/32 dev lo && ssh-keygen -q -t ed25519 -N '' -f /root/wrong", 60);
        HostShell root = daystrom.guestShell(guest);
        // The service's own shell: its account, the helper through sudo, as on Gobelijn.
        HostShell service = new HostShell() {
            @Override
            public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
                return root.run("runuser -u hohenheim -- sh -c " + HostShell.quote(script), timeoutSeconds);
            }

            @Override
            public boolean elevated() {
                return false;
            }
        };
        HostShell[] current = {service};
        shellsBefore = HostShell.SHELLS.installed();
        HostShell.Shells real = HostShell.SHELLS.require();
        neverBanBefore = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN);
        int id = Db.supply(APP.database(), () -> {
            Row server = Models.get(HostModel.class).createEmptyRow();
            server.set(HostModel.NAME, guest);
            server.set(HostModel.MODE, HostModel.MODE_SSH);
            server.set(HostModel.SSH_TARGET, "root@" + guest + ".test");
            Models.get(HostModel.class).save(server);
            return (int) server.get(HostModel.ID);
        });
        HostShell.SHELLS.install(server -> server != null && Objects.equals(server.get(HostModel.ID), id)
            ? current[0] : real.of(server));
        Instant start = Now.instant();

        // 1. As installed, sshd penalises every source but the interim file's one address, loopback too: failed
        //    logins from 127.0.0.2 are dropped.
        assertThat(sshd("-T | grep '^persourcepenaltyexemptlist '")).as("step 1: the interim file's address alone")
            .isEqualTo("persourcepenaltyexemptlist 192.0.2.1/32");
        assertThat(failedLogins("127.0.0.2")).as("step 1: loopback dropped").contains("drop connection");

        // 2. The office's address in never_ban, the helper level as its check stored it: the minute writes, as the
        //    service user, exactly the ranges the bans refuse; sshd answers them, the interim file is gone, and the
        //    read says what sshd exempts.
        String beforeWrite = daystrom.guestRun(guest, "date +%s", 30);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("203.0.113.50"));
        String file = Db.supply(APP.database(), () -> {
            HostPreflight.storeCheck(server(id), PrivilegedHelperCheck.NAME,
                PrivilegedHelperCheck.of(new PrivilegedHelper.Standing(PrivilegedHelper.VERSION), "true"));
            settle(id, start);
            SshPenalties.State state = Objects.requireNonNull(SshPenalties.stateOf(server(id)));
            List<String> wanted = BanService.protectedRanges();
            assertThat(state.refusal()).as("step 2: not refused").isNull();
            assertThat(state.inForce()).as("step 2: in force: " + state).isTrue();
            assertThat(state.exempt()).as("step 2: the set").containsExactlyElementsOf(wanted)
                .contains("127.0.0.0/8", "203.0.113.50/32");
            assertThat(sshd("-T | grep '^persourcepenaltyexemptlist '")).as("step 2: sshd answers the set")
                .isEqualTo("persourcepenaltyexemptlist " + String.join(",", wanted));
            assertThat(say(Objects.requireNonNull(SshPenalties.words(state)))).as("step 2: the read")
                .startsWith("SSH: sshd never penalises the " + wanted.size() + " address ranges Hohenheim never bans");
            return daystrom.guestRun(guest, "sha256sum " + SshPenalties.FILE + "; test ! -e " + SshPenalties.INTERIM
                + " && echo interim gone", 30);
        });
        assertThat(file).as("step 2: the interim file gone").endsWith("interim gone");
        assertThat(reloads(beforeWrite)).as("step 2: sshd reloaded once").isEqualTo("1");

        // 3. Failed logins from an exempt address are never dropped; from one outside the set they are.
        assertThat(failedLogins("127.0.0.3")).as("step 3: exempt").doesNotContain("drop connection")
            .contains("Permission denied");
        assertThat(failedLogins(PENALISED)).as("step 3: outside the set").contains("drop connection #0 from ["
            + PENALISED + "]").contains("penalty: failed authentication");

        // 4. A broken configuration beside the file: the next change is refused before anything is written, in
        //    sshd's words; the file and the running sshd stay as they were, never reloaded.
        String beforeBroken = daystrom.guestRun(guest, "date +%s", 30);
        daystrom.guestRun(guest, "echo 'NoSuchKeyword yes' > " + SshPenalties.DROP_INS + "/99-h1-broken.conf", 30);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("203.0.113.50", "203.0.113.51"));
        Db.run(APP.database(), () -> {
            settle(id, start.plusSeconds(60));
            SshPenalties.State state = Objects.requireNonNull(SshPenalties.stateOf(server(id)));
            assertThat(Objects.requireNonNull(state.refusal()).words()).as("step 4: refused in sshd's words")
                .startsWith("sshd's configuration as it stands does not pass its own check, so nothing was written")
                .contains("99-h1-broken.conf");
            assertThat(state.troubled()).as("step 4: trouble").isTrue();
        });
        assertThat(daystrom.guestRun(guest, "sha256sum " + SshPenalties.FILE, 30)).as("step 4: the file as it was")
            .isEqualTo(file.lines().findFirst().orElseThrow());
        assertThat(daystrom.guestRun(guest, "systemctl is-active ssh", 30)).as("step 4: sshd runs on")
            .isEqualTo("active");
        assertThat(reloads(beforeBroken)).as("step 4: never reloaded").isEqualTo("0");
        daystrom.guestRun(guest, "rm " + SshPenalties.DROP_INS + "/99-h1-broken.conf", 30);

        // 5. A list sshd's own check refuses (the arm's last guard; Hohenheim never sends one): what stood is put
        //    back, the interim file too, and sshd is not reloaded.
        daystrom.guestRun(guest, "printf 'PerSourcePenaltyExemptList 192.0.2.1/32\\n' > " + SshPenalties.INTERIM, 30);
        String before = daystrom.guestRun(guest, "sha256sum " + SshPenalties.FILE + " " + SshPenalties.INTERIM
            + "; sshd -T | grep '^persourcepenaltyexemptlist '", 30);
        HostShell.Result refused = root.run(PrivilegedHelper.throughHelper(root, PrivilegedHelper.Verb.SSH_PENALTIES,
            "write", "127.0.0.0/8,192.0.2.1/99"), 60);
        assertThat(refused.exitCode()).as("step 5: refused: " + refused.text()).isEqualTo(77);
        assertThat(PrivilegedHelper.saidBy(refused.text())).as("step 5: in sshd's words")
            .startsWith("sshd's own check refused these ranges, so what stood is back and sshd was not reloaded:")
            .contains("PerSourcePenaltyExemptList");
        assertThat(daystrom.guestRun(guest, "sha256sum " + SshPenalties.FILE + " " + SshPenalties.INTERIM
            + "; sshd -T | grep '^persourcepenaltyexemptlist '", 30)).as("step 5: what stood is back")
            .isEqualTo(before);
        assertThat(daystrom.guestRun(guest, "systemctl is-active ssh", 30)).as("step 5: sshd runs on")
            .isEqualTo("active");
        assertThat(reloads(beforeBroken)).as("step 5: never reloaded").isEqualTo("0");

        // 6. Through a root shell (its helper probed first), RETRY after the refusal: the set with the new address is
        //    written, the interim file goes again, and the trouble leaves.
        current[0] = root;
        Db.run(APP.database(), () -> {
            settle(id, start.plusSeconds(60).plus(SshPenalties.RETRY));
            SshPenalties.State state = Objects.requireNonNull(SshPenalties.stateOf(server(id)));
            assertThat(state.inForce()).as("step 6: in force: " + state).isTrue();
            assertThat(state.exempt()).as("step 6: with the new address").contains("203.0.113.51/32");
            assertThat(state.troubled()).as("step 6: the trouble left").isFalse();
        });
        assertThat(daystrom.guestRun(guest, "test ! -e " + SshPenalties.INTERIM + " && echo gone; sshd -T | grep -c"
            + " '^persourcepenaltyexemptlist .*203.0.113.51/32'", 30)).as("step 6: sshd answers it")
            .isEqualTo("gone\n1");
    }

    /** @return how often sshd in the container restarted on a reload since that epoch second, as its journal says */
    private static @NonNull String reloads(@NonNull String since) {
        return daystrom.guestRun(guest, "journalctl -u ssh --since @" + since + " --no-pager | grep -c 'Received"
            + " SIGHUP; restarting' || true", 30);
    }

    /** Settles the server's sshd as its minute does at {@code at}, and saves the record. */
    private static void settle(int id, @NonNull Instant at) {
        Row server = server(id);
        SshPenalties.settle(server, at);
        Models.get(HostModel.class).save(server);
    }

    private static @NonNull Row server(int id) {
        return Objects.requireNonNull(Models.get(HostModel.class).find().noCache().where(HostModel.ID.eq(id)).first());
    }

    /** @return what sshd in the container prints, its arguments and any pipe after it given */
    private static @NonNull String sshd(@NonNull String arguments) {
        return daystrom.guestRun(guest, "sshd " + arguments, 30);
    }

    /**
     * Eight logins with a key the container does not know, from one source address, then what sshd's journal says of
     * that address since: each answer, then its drop lines.
     */
    private static @NonNull String failedLogins(@NonNull String from) {
        return daystrom.guestRun(guest, "since=$(date +%s); for i in 1 2 3 4 5 6 7 8; do ssh -b " + from
            + " -i /root/wrong -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null"
            + " -o ConnectTimeout=5 -o LogLevel=ERROR root@127.0.0.1 true 2>&1 || true; done;"
            + " journalctl -u ssh --since @$since --no-pager | grep -F '[" + from + "]' || true", 120);
    }

    private static @NonNull String say(@NonNull Microcopy words) {
        return words.resolve(LocaleChain.ofTags("en"), Zenit.getMessageResolver());
    }

    @AfterAll
    static void tearDown() {
        if (guest == null) {
            return;
        }
        if (shellsBefore != null) {
            HostShell.SHELLS.restoreInstalled(shellsBefore);
        }
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN,
            neverBanBefore == null ? List.of() : neverBanBefore);
        try {
            Db.run(APP.database(), () -> {
                Row server = Models.get(HostModel.class).findByName(guest);
                if (server != null) {
                    HardDeletes.row(Models.get(HostModel.class), server);
                }
            });
        } finally {
            daystrom.forceDelete(guest);
        }
    }
}
