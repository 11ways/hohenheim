package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.server.ControllerIdentity;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.cms.ScreenShowsKinds;
import be.elevenways.hohenheim.server.cms.ServerScreenPages;
import be.elevenways.hohenheim.server.files.ServedNfs;
import be.elevenways.hohenheim.server.files.ServedState;
import be.elevenways.hohenheim.server.host.CardSpeed;
import be.elevenways.hohenheim.server.host.DrivesOutOfUse;
import be.elevenways.hohenheim.server.host.MemoryGuard;
import be.elevenways.hohenheim.server.host.JoinedVolumeKind;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.SshRecording;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.IncusStores;
import be.elevenways.hohenheim.server.host.LoopDirectIo;
import be.elevenways.hohenheim.server.host.ProcessorBoost;
import be.elevenways.hohenheim.server.host.RootFacts;
import be.elevenways.hohenheim.server.host.ScreenShows;
import be.elevenways.hohenheim.server.host.ServerCooling;
import be.elevenways.hohenheim.server.host.pool.SystemMirrorHalf;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.host.SshPasswords;
import be.elevenways.hohenheim.server.host.SshPenalties;
import be.elevenways.hohenheim.server.host.ThermalSources;
import be.elevenways.hohenheim.server.host.XfsVolumeOperations;
import be.elevenways.hohenheim.server.host.pool.DiskPools;
import be.elevenways.hohenheim.server.vpn.VpnLanRoute;
import be.elevenways.hohenheim.server.runtime.GuestSwap;
import be.elevenways.hohenheim.server.runtime.NativeSnapshotSupport;
import be.elevenways.hohenheim.server.network.OwnNetworkState;
import be.elevenways.hohenheim.test.host.HostFixtures;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The privileged helper exists twice -- as the script tools/install-host.sh installs and as
 * {@link PrivilegedHelper} the controller calls it through -- and this binds the two.
 *
 * AIDEV-NOTE: it lives in the instance package because the uid floor it binds is
 * {@link WorkspaceUids#LOWEST_SAFE_BASE}, package-private there. A verb the Java side sends
 * that the script does not answer is a volume operation that fails on every host; a floor
 * the two disagree on is a workspace uid the helper refuses (or a system uid it accepts).
 */
class PrivilegedHelperDriftTest {

    private static final Path SCRIPT = HostFixtures.INSTALLER;

    /** A verb arm of the helper's dispatch: four spaces, a dashed token, a closing paren. */
    private static final Pattern VERB_ARM = Pattern.compile("(?m)^    ([a-z]+(?:-[a-z]+)+)\\)\\s*$");

    @Test
    void theInstalledHelperAnswersExactlyWhatTheControllerSends() throws Exception {
        String script = Files.readString(SCRIPT);

        // 1. The script installs the helper at the path the controller calls and the
        //    sudoers grant names.
        Path helper = Path.of(PrivilegedHelper.PATH);
        assertThat(script)
            .as("step 1: the installer's helper directory is PrivilegedHelper.PATH's")
            .contains("HELPER_DIR=\"" + helper.getParent() + "\"")
            .as("step 1: and its file name")
            .contains("HELPER_PATH=\"$HELPER_DIR/" + helper.getFileName() + "\"");

        // 2. Its dispatch answers every verb of the Java vocabulary and nothing else.
        Set<String> scriptVerbs = new TreeSet<>();
        Matcher arms = VERB_ARM.matcher(script);
        while (arms.find()) {
            scriptVerbs.add(arms.group(1));
        }
        Set<String> javaVerbs = new TreeSet<>();
        for (PrivilegedHelper.Verb verb : PrivilegedHelper.Verb.values()) {
            javaVerbs.add(verb.token());
        }
        assertThat(scriptVerbs)
            .as("step 2: the helper's verbs are exactly PrivilegedHelper.Verb's tokens")
            .isEqualTo(javaVerbs);

        // 3. One uid floor on both sides, and it is the workspace uid floor itself.
        assertThat(PrivilegedHelper.MIN_OWNER_UID)
            .as("step 3: the helper's floor is the workspace uid floor")
            .isEqualTo(WorkspaceUids.LOWEST_SAFE_BASE);
        assertThat(script)
            .as("step 3: and the script spells the same number")
            .contains("MIN_OWNER_UID=" + PrivilegedHelper.MIN_OWNER_UID + "\n");

        // 4. The installer makes no spamservice account and no grant to launch one: Hohenheim's own spam service is
        //    an app like any other.
        assertThat(script)
            .as("step 4: no spamservice account")
            .doesNotContain("SPAMSERVICE_USER").doesNotContain("hohenheim-spamservice");

        // 5. The unrestricted pre-helper grants are never written again.
        assertThat(script)
            .as("step 5: no bare chown/chmod/rm/mkdir/btrfs grant survives")
            .doesNotContain("NOPASSWD: /usr/bin/btrfs")
            .doesNotContain("NOPASSWD: /usr/bin/chown")
            .as("step 5: nor a bare nft grant")
            .doesNotContain("NOPASSWD: $NFT_BIN")
            .doesNotContain("write_sudoers hohenheim-nft");

        // 6. (R10 N0) One helper version on both sides, and its text pinned to it: a change of what the helper does
        //    that keeps its version would leave every server's page saying an older helper is level. Change the
        //    helper, raise HELPER_VERSION and PrivilegedHelper.VERSION together, then pin the new text here.
        assertThat(script).as("step 6: the script's helper says the controller's version")
            .contains("\nHELPER_VERSION=" + PrivilegedHelper.VERSION + "\n");
        String body = HostFixtures.helperText();
        assertThat(PrivilegedHelper.VERSION + " " + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(body.getBytes(StandardCharsets.UTF_8))))
            .as("step 6: the helper's text is the one its version was pinned with")
            .isEqualTo("92 06f3a941d61ff7e72cc12027204dd7be7bfca0924166871d4c516456a83fde0e");
        assertThat(body).as("step 6: system-mirror says each step it writes in the words SystemMirrorHalf reads")
            .contains("\n    system-mirror)\n").contains("echo \"" + SystemMirrorHalf.STEP + "erase\"")
            .contains("echo \"" + SystemMirrorHalf.STEP + "add $md\"");

        // 7. The SMART read is one text: the helper's smart-health arm runs exactly the lines a root controller runs
        //    itself, so the two cannot drift apart (one waking sleeping drives, one dropping smartctl's status).
        assertThat(body).as("step 7: the smart-health arm runs PrivilegedHelper.SMART_HEALTH_LINES, as one line")
            .contains("\n    smart-health)\n").contains("\n        " + PrivilegedHelper.SMART_HEALTH_LINES + "\n");

        // 8. The drive inventory and the self-test start are one text each too: the pool-drives arm runs exactly
        //    PrivilegedHelper.POOL_DRIVES_LINES, and the pool-health arm its two arguments, then POOL_HEALTH_LINES.
        assertThat(body).as("step 8: the pool-drives arm runs PrivilegedHelper.POOL_DRIVES_LINES, as one line")
            .contains("\n    pool-drives)\n").contains("\n        " + PrivilegedHelper.POOL_DRIVES_LINES + "\n");
        assertThat(body).as("step 8: the pool-health arm names its serial and kind, then runs POOL_HEALTH_LINES")
            .contains("\n    pool-health)\n").contains("\n        serial=\"$1\"\n        kind=\"$2\"\n        "
                + PrivilegedHelper.POOL_HEALTH_LINES + "\n");
        assertThat(body).as("step 8: drive-stop prints the words DrivesOutOfUse reads, and asks before it stops")
            .contains("\n    drive-stop)\n")
            .contains("printf '" + DrivesOutOfUse.ASLEEP + " %s\\n' \"$serial\"")
            .contains("printf '" + DrivesOutOfUse.STOPPED + " %s\\n' \"$serial\"")
            .contains("printf '" + DrivesOutOfUse.ABSENT + " %s\\n' \"$serial\"")
            .contains("smartctl -n standby -s standby,now \"/dev/$d\"");

        // 9. A disk pool's names and place are one rule on both sides: the helper refuses a pool name the controller
        //    would not give, mounts pools where the controller registers them, and no pool verb has a root-shell text
        //    of its own, so the disks root allowed at install bind every caller.
        assertThat(body).as("step 9: the helper's pool name rule is DiskPools.NAME_RULE")
            .contains("    local plain='" + DiskPools.NAME_RULE + "'\n")
            .as("step 9: and pools are mounted below DiskPools.MOUNTS")
            .contains("\nPOOL_MOUNTS=" + DiskPools.MOUNTS + "\n")
            .as("step 9: the allowed disks are baked in by the installer")
            .contains("\nPOOL_DRIVES=(@POOL_DRIVES@)\n").contains("\nPOOL_CONTROLLERS=(@POOL_CONTROLLERS@)\n")
            .contains("\nPOOL_FAST='@POOL_FAST@'\n");
        // A pool's work needs every pool arm level (0b, 2026-12-05): a helper is asked for the highest of them, which a
        // server with a pool or a drive allowed one needs and one without is never asked for.
        for (PrivilegedHelper.Verb verb : List.of(PrivilegedHelper.Verb.POOL_CLAIM, PrivilegedHelper.Verb.POOL_JOURNAL,
                PrivilegedHelper.Verb.POOL_PART, PrivilegedHelper.Verb.POOL_VOLUME, PrivilegedHelper.Verb.POOL_READ,
                PrivilegedHelper.Verb.POOL_MEND, PrivilegedHelper.Verb.POOL_CHECK)) {
            assertThat(verb.forPools()).as("step 9: %s is a pool arm", verb.token()).isTrue();
            assertThat(verb.since()).as("step 9: %s is no newer than the pool's need", verb.token())
                .isLessThanOrEqualTo(PrivilegedHelper.poolNeeded());
        }
        assertThat(PrivilegedHelper.poolNeeded()).as("step 9: pool work asks for helper 15 (LVM and the mount unit"
            + " from the service's own machine)").isEqualTo(15);
        assertThat(PrivilegedHelper.needed()).as("step 9: a server without a pool is not asked for it")
            .isLessThan(PrivilegedHelper.poolNeeded());

        // 10. (C3) The programs-install arm is asked only by an operator's act (Install what is missing, a server's
        //     Kerberos set, a folder's mount on another machine): optional, so no server is told to bring its helper
        //     level for it, and every name it takes is checked against the table the installer writes into it before
        //     anything is installed.
        assertThat(PrivilegedHelper.Verb.PROGRAMS_INSTALL.optional()).as("step 10: the install arm is optional")
            .isTrue();
        assertThat(PrivilegedHelper.needed()).as("step 10: no server is asked for the helper that installs")
            .isLessThan(PrivilegedHelper.Verb.PROGRAMS_INSTALL.since());
        assertThat(body).as("step 10: the arm checks every name before its lock and its first install")
            .contains("\n    programs-install)\n").contains("        for program in \"$@\"; do\n            program_package"
                + " \"$program\"\n        done\n        exec 9>/run/hohenheim-programs.lock");

        // 11. (H1) The helper does its work in the machine's own mount namespace, decided once at its start, before
        //     its dispatch reads a verb: the service's sandbox holds /usr, /etc and /boot read-only for its children.
        //     The verbs a helper 14 could not do from there are since 15, and the drive reads a heartbeat asks are
        //     what a server's read wants of a helper beside what its work needs.
        int entered = body.indexOf("    exec nsenter --mount=/proc/1/ns/mnt -- \"$0\" \"$@\"\n");
        assertThat(entered).as("step 11: the helper re-enters the machine's mount namespace by its own path")
            .isPositive();
        assertThat(entered).as("step 11: before the dispatch reads a verb").isLessThan(body.indexOf("verb=\"${1:-}\""));
        assertThat(body.indexOf("refuse() {")).as("step 11: with its refusal in words at hand").isLessThan(entered);
        for (PrivilegedHelper.Verb verb : List.of(PrivilegedHelper.Verb.POOL_JOURNAL,
                PrivilegedHelper.Verb.POOL_VOLUME, PrivilegedHelper.Verb.PROGRAMS_INSTALL)) {
            assertThat(verb.since()).as("step 11: %s is since 15", verb.token()).isEqualTo(15);
        }
        assertThat(PrivilegedHelper.heartbeatWanted()).as("step 11: a heartbeat's drive reads are whole from helper 43,"
            + " which asks each drive for its own temperature limit").isEqualTo(43);

        // 12. (P2) A card given whole and a restart of the server: three arms of helper 16, each asked only by an
        //     operator's act, so no server is told to bring its helper level for them; the files the heartbeat reads as
        //     the service user are the very ones the helper writes, with the kernel setting it writes.
        for (PrivilegedHelper.Verb verb : List.of(PrivilegedHelper.Verb.DEVICE_ASIDE,
                PrivilegedHelper.Verb.DEVICE_START, PrivilegedHelper.Verb.SERVER_RESTART)) {
            assertThat(verb.since()).as("step 12: %s is since 16", verb.token()).isEqualTo(16);
            assertThat(verb.optional()).as("step 12: %s is an operator's act", verb.token()).isTrue();
        }
        assertThat(PrivilegedHelper.needed()).as("step 12: no server is asked for helper 16").isLessThan(16);
        assertThat(body).as("step 12: the helper writes the aside list the heartbeat reads")
            .contains("\nDEVICES_ASIDE=" + PrivilegedHelper.DEVICES_ASIDE_FILE + "\n")
            .as("step 12: and the kernel setting's drop-in")
            .contains("\nDEVICES_START=" + PrivilegedHelper.DEVICES_START_FILE + "\n")
            .as("step 12: with the setting itself")
            .contains("\nDEVICES_START_PARAMETER=" + PrivilegedHelper.DEVICES_START_PARAMETER + "\n")
            .as("step 12: each file it writes readable by the service user")
            .contains("devices_file \"$DEVICES_ASIDE\" 0644 ").contains("devices_file \"$DEVICES_START\" 0644 ")
            .as("step 12: a card the machine needs is refused by the helper's own reading before it writes")
            .contains("            card_not_needed \"$address\"\n        fi\n"
                + "        exec 8>/run/hohenheim-devices.lock");

        // 13. (P3) A server's own screen: two arms of helper 17, the read the heartbeat asks of a helper that answers it
        //     and the operator's choice, both optional, so no server is told to bring its helper level for them and
        //     no older helper's read is called older; a page's address is one rule on both sides, read from stdin and
        //     judged before the arm's lock; the unit's compositor reads no input device.
        for (PrivilegedHelper.Verb verb : List.of(PrivilegedHelper.Verb.SCREEN, PrivilegedHelper.Verb.SCREEN_SHOW)) {
            assertThat(verb.since()).as("step 13: %s is since 17", verb.token()).isEqualTo(17);
            assertThat(verb.optional()).as("step 13: %s is optional", verb.token()).isTrue();
            assertThat(verb.heartbeat()).as("step 13: %s calls no helper older", verb.token()).isFalse();
        }
        assertThat(PrivilegedHelper.needed()).as("step 13: no server is asked for helper 17").isLessThan(17);
        assertThat(body).as("step 13: the helper judges a page's address by ScreenShowsKinds.PLAIN_ADDRESS")
            .contains("            plain_address='" + ScreenShowsKinds.PLAIN_ADDRESS + "'\n")
            .as("step 13: and takes exactly the words of ScreenShows.Helper")
            .contains("        case \"$shows\" in " + String.join("|", Arrays.stream(ScreenShows.Helper.values())
                .map(ScreenShows.Helper::word).toList()) + ") ;; *) usage ;; esac\n");
        int read = body.indexOf("            IFS= read -r -n 4096 address || true\n");
        assertThat(read).as("step 13: the address is read from stdin").isPositive();
        assertThat(read).as("step 13: before the arm's lock").isLessThan(body.indexOf(
            "        exec 7>/run/hohenheim-screen.lock"));
        assertThat(body).as("step 13: the compositor draws through the display alone, no input device")
            .contains("'Environment=WLR_BACKENDS=drm'").contains("'Environment=WLR_LIBINPUT_NO_DEVICES=1'")
            .as("step 13: the key that restarts the machine is switched off while the unit runs")
            .contains("systemctl mask --runtime --quiet ctrl-alt-del.target");

        // 14. (D2) A dump staged on a storage area: the helper of 18 makes the area's staging folder, named as the
        //     controller names it, and gives it to the service, asked only when an area has the most room, so no
        //     server is told to bring its helper level for it.
        PrivilegedHelper.Verb own = PrivilegedHelper.Verb.STAGING_OWN;
        assertThat(own.since()).as("step 14: staging-own is since 18").isEqualTo(18);
        assertThat(own.optional()).as("step 14: and optional").isTrue();
        assertThat(own.heartbeat()).as("step 14: and calls no helper older").isFalse();
        assertThat(PrivilegedHelper.needed()).as("step 14: no server is asked for helper 18").isLessThan(18);
        assertThat(body).as("step 14: the folder is the one the controller stages in")
            .contains("\nSTAGING_FOLDER=" + PrivilegedHelper.STAGING_FOLDER + "\n")
            .contains("        own_area_folder staging-own \"$1\" \"$STAGING_FOLDER\"\n")
            .as("step 14: entered with the per-component checks, then given to the caller sudo names as \".\" alone")
            .contains("    enter \"$root\" \"$folder\"\n"
                + "    chown -h \"$SUDO_UID:$SUDO_GID\" .\n"
                + "    chmod 0700 .\n");

        // 15. (VR1) A server routing its local network into the VPN: the vpn-route arm of helper 22, asked only while
        //     an operator chose that server, so no server is told to bring its helper level for it. The client comes
        //     from NetBird's own repository at the version, address and key fingerprint the controller declares, the
        //     pinned key alone, by the programs-install arm, which marks the client its own; vpn-route enrolls, stops
        //     and removes no other, reads the setup key from stdin before it takes its lock, and turns forwarding on
        //     only after the client came up. Every refusal the controller words is a phrase the helper says.
        PrivilegedHelper.Verb route = PrivilegedHelper.Verb.VPN_ROUTE;
        assertThat(route.since()).as("step 15: vpn-route is since 22").isEqualTo(22);
        assertThat(route.optional()).as("step 15: and optional").isTrue();
        assertThat(route.heartbeat()).as("step 15: and calls no helper older").isFalse();
        assertThat(PrivilegedHelper.needed()).as("step 15: no server is asked for helper 22").isLessThan(22);
        assertThat(body).as("step 15: the client's version is the controller's")
            .contains("\nNETBIRD_VERSION=" + VpnLanRoute.CLIENT_VERSION + "\n")
            .as("step 15: from NetBird's own repository")
            .contains("\nNETBIRD_REPOSITORY=" + VpnLanRoute.REPOSITORY + "\n")
            .as("step 15: whose key is trusted by the controller's fingerprint alone")
            .contains("\nNETBIRD_FINGERPRINT=" + VpnLanRoute.FINGERPRINT + "\n")
            .contains("    if [ \"$primaries\" != 1 ] || [ \"$found\" != \"$NETBIRD_FINGERPRINT\" ]; then\n")
            .as("step 15: forwarding from the VPN passes for NetBird's own range as the controller declares it")
            .contains("\nNETBIRD_RANGE=" + VpnLanRoute.NETBIRD_RANGE + "\n")
            .as("step 15: installed pinned, and marked as the helper's own")
            .contains("                pin=\"=$NETBIRD_VERSION\"\n")
            .contains("                    : > \"$VPN_ROUTE_DIR/installed\"\n")
            .as("step 15: a client the helper did not install is never enrolled")
            .contains("                [ -f \"$VPN_ROUTE_DIR/installed\" ] \\\n"
                + "                    || refuse \"the NetBird client on this machine was not installed by Hohenheim;"
                + " nothing was changed\"\n");
        int key = body.indexOf("                IFS= read -r -n 128 setup_key || true\n");
        assertThat(key).as("step 15: the setup key is read from stdin").isPositive();
        assertThat(key).as("step 15: before the arm's lock")
            .isLessThan(body.indexOf("                exec 6>/run/hohenheim-vpn-route.lock"));
        int arm = body.indexOf("\n    vpn-route)\n");
        assertThat(body.indexOf("if ! said=\"$(timeout 120 netbird up ", arm)).as("step 15: the client comes up")
            .isPositive()
            .isLessThan(body.indexOf("if ! vpn_route_scope; then", arm))
            .isLessThan(body.indexOf("                printf '1\\n' > /proc/sys/net/ipv4/ip_forward\n", arm));
        for (VpnLanRoute.Trouble trouble : VpnLanRoute.Trouble.values()) {
            if (trouble.said() != null) {
                assertThat(body).as("step 15: the helper says what %s reads", trouble).contains(trouble.said());
            }
        }
        // 16. (SF2) A shared folder's group number is the machine's: both shared-folder arms of helper 23 read one
        //     ledger under one lock, whichever installation calls, asked only when a folder is made or shared, so no
        //     server is told to bring its helper level for them.
        for (PrivilegedHelper.Verb verb : List.of(PrivilegedHelper.Verb.VOLUME_SHARE,
                PrivilegedHelper.Verb.VOLUME_GROUP)) {
            assertThat(verb.since()).as("step 16: %s is since 23", verb.token()).isEqualTo(23);
            assertThat(verb.optional()).as("step 16: %s is optional", verb.token()).isTrue();
        }
        assertThat(PrivilegedHelper.needed()).as("step 16: no server is asked for helper 23").isLessThan(23);
        assertThat(body).as("step 16: one ledger of the machine's, outside every storage area")
            .contains("\nSHARED_GROUPS=/etc/hohenheim/shared-groups\n")
            .as("step 16: each arm reads it under its lock, and so does the list an installation settles from")
            .contains("        shared_ledger \"$folder\"\n").contains("            shared_ledger \"\"\n");

        // 17. (SF2e) Both arms judge a group held from one reading of the ledger and the disk, a group is a plain
        //     number with no leading zero, and root's subordinate groups are added through shadow's usermod and taken
        //     out under shadow's own lock on the file (helper 28): usermod refuses that while root runs anything, which
        //     is always (daystrom 2026-12-08). The lock goes on every exit (a trap), a lock a dead process left is taken
        //     over as shadow's own tools take it over and checked to be ours by inode, and the new file replaces the
        //     old only once checked. The release judges the ledger's number as a claim does, then drops the mapping
        //     before the ledger's line, so a refusal there leaves the number held and asked again; a claim drops the
        //     window's mappings no folder holds before it enters a number. The controller asks a release of helper 28
        //     alone, an older one refused before anything changes.
        assertThat(body).as("step 17: the share and the claim read what other folders hold through one function")
            .contains("        case \" $(shared_groups_elsewhere \"$folder\" | tr '\\n' ' ') \" in")
            .contains("            taken=\" $(shared_groups_elsewhere \"$folder\" | tr '\\n' ' ') \"")
            .as("step 17: a group is checked by one function")
            .contains("    local plain='^[1-9][0-9]{0,4}$'\n    [[ \"$1\" =~ $plain ]] ")
            .as("step 17: added through usermod, taken out under shadow's lock, never by usermod's busy check")
            .contains("--add-subgids \"$1-$1\" root").doesNotContain("--del-subgids")
            .contains("    trap subgid_unlock EXIT\n")
            .contains("    until ln -- \"$SUBGID_OWN\" \"$lock\" 2>/dev/null; do\n")
            .contains("        if [[ \"$holder\" =~ ^[1-9][0-9]{0,9}$ ]] && ! kill -0 \"$holder\" 2>/dev/null; then\n")
            .contains("    [ \"$SUBGID_OWN\" -ef \"$lock\" ] || refuse")
            .contains("        if [ \"$SUBGID_OWN\" -ef \"$SUBGID.lock\" ]; then\n")
            .contains("    sync -- \"$SUBGID_FRESH\" && mv -f -- \"$SUBGID_FRESH\" \"$SUBGID\" \\\n")
            .doesNotContain("> \"$SUBGID\"").doesNotContain(">> \"$SUBGID\"")
            .as("step 17: the release judges its number, then the mapping goes before the ledger's line")
            .contains("                shared_group \"$GROUP_OF\"\n                subgid_drop \"$GROUP_OF\"\n"
                + "                kept=\"$(grep -vxF -- \"$GROUP_OF $folder\"")
            .as("step 17: a claim heals the window before it hands a number out, and passes a number left mapped by")
            .contains("                subgid_heal \"$taken$own \"\n")
            .contains("                    case \"$taken$UNHEALED$owning\" in *\" $group \"*) continue ;; esac\n");
        assertThat(PrivilegedHelper.GROUP_RELEASE_SINCE).as("step 17: a release is asked of helper 28 alone")
            .isEqualTo(28);

        // 18. (SFC, SFCc) A shared folder on another machine: the remote-mount and remote-kerberos arms of helper 25
        //     (a machine by name at an address) and the remote-ticket arm of helper 24 work under the one root the
        //     controller names, asked only for such a folder, so no server is told to bring its helper level for them;
        //     an account's password and a keytab reach the helper on stdin.
        Map<PrivilegedHelper.Verb, Integer> remoteSince = Map.of(PrivilegedHelper.Verb.REMOTE_MOUNT, 25,
            PrivilegedHelper.Verb.REMOTE_KERBEROS, 25, PrivilegedHelper.Verb.REMOTE_TICKET, 24);
        remoteSince.forEach((remote, since) -> assertThat(List.of(remote.since(), remote.optional()))
            .as("step 18: %s is since %s and optional", remote.token(), since).containsExactly(since, true));
        assertThat(PrivilegedHelper.needed()).as("step 18: no server is asked for helper 24").isLessThan(24);
        assertThat(body).as("step 18: the root the controller mounts under")
            .contains("\nREMOTE_ROOT=" + PrivilegedHelper.REMOTE_ROOT + "\n")
            .as("step 18: the password read from stdin, refused past the controller's bound, never cut, into a"
                + " credentials file removed on every exit")
            .contains("IFS= read -r -d '' -n 514 password").contains("[ \"${#password}\" -le "
                + RemoteFolders.PASSWORD_MAX + " ]").contains("        trap remote_mount_cleanup EXIT\n")
            .contains("    [ -z \"${credentials:-}\" ] || rm -f -- \"$credentials\"\n")
            .as("step 18: a keytab refused past the controller's bound, never cut")
            .contains("\nKERBEROS_KEYTAB_MAX=" + RemoteFolders.KEYTAB_MAX + "\n")
            .as("step 18: the mount point immutable before anything is mounted on it")
            .contains("remote_step chattr +i -- \"$REMOTE_POINT\"")
            .as("step 18: a folder's keytab from stdin into a file removed on every exit, never kept")
            .contains("trap 'rm -f -- \"$keytab\" \"$fresh\"' EXIT").contains("            rm -f -- \"$keytab\"\n")
            .as("step 18: Kerberos of Hohenheim's own, never the server's /etc/krb5.conf")
            .contains("\nKERBEROS_DIR=/etc/hohenheim/kerberos\n").doesNotContain("> /etc/krb5.conf");

        // 19. (SFCb) One machine that hangs never holds another's folder nor the helper: each folder its own lock, a
        //     read none, the mount table read for what is mounted, every step on a mount under timeout -k, and an
        //     unmount that does not end falls back to a lazy one.
        String remoteArm = body.substring(body.indexOf("\n    remote-mount)\n"),
            body.indexOf("\n    remote-kerberos)\n"));
        assertThat(body).as("step 19: per-folder locks, no one lock of every folder")
            .contains("\nREMOTE_LOCKS=/run/hohenheim-remote\n").doesNotContain("REMOTE_LOCK=")
            .contains("    timeout -k \"$REMOTE_KILL\" \"$REMOTE_STEP\" \"$@\"\n")
            .contains("/proc/self/mountinfo")
            .as("step 19: globbing off in the whole helper, so no option is a file name")
            .contains("\nset -f\n");
        int spec = body.indexOf("\nremote_spec() {\n");
        assertThat(body.substring(spec, body.indexOf("\n}\n", spec))).as("step 19: and never back on for the options")
            .contains("for option in $options; do").doesNotContain("set +f");
        assertThat(remoteArm).as("step 19: the folder's own lock, after the read")
            .contains("        remote_lock \"$1\" \"$REMOTE_LOCK_WAIT\" \"$1\"\n")
            .as("step 19: lazy once the unmount does not end")
            .contains("remote_step umount -- \"$REMOTE_POINT\" 2>/dev/null || remote_step umount -l -- \"$REMOTE_POINT\"")
            .doesNotContain("mountpoint ").doesNotContain("findmnt ");
        assertThat(remoteArm.indexOf("            remote_facts\n            exit 0\n"))
            .as("step 19: the read takes no lock").isPositive().isLessThan(remoteArm.indexOf("remote_lock "));
        for (String line : remoteArm.split("\n")) {
            String code = line.trim();
            if (!code.startsWith("#") && code.matches(".*\\b(umount|mount -t|chattr|rmdir|ls -A|mkdir -m|test -d"
                    + "|test ! -L)\\b.*")) {
                assertThat(code).as("step 19: a step on a mount is bounded: %s", code)
                    .containsAnyOf("remote_step ", "timeout -k ");
            }
        }

        // 20. (W3b review 5) Every reason a Kerberos set leaves rpcbind open for is said in words, English and Dutch:
        //     the helper's RPCBIND_KEPT_WHY is the one list, RemoteFolders.rpcbindWords says each by its name, and every
        //     reason rpcbind_kept prints is one of that list.
        Matcher kept = Pattern.compile("\nRPCBIND_KEPT_WHY=\"([a-z0-9 -]+)\"\n").matcher(body);
        assertThat(kept.find()).as("step 20: the helper declares its reasons").isTrue();
        List<String> reasons = List.of(kept.group(1).split(" "));
        int judge = body.indexOf("\nrpcbind_kept() {\n");
        String judgeText = body.substring(judge, body.indexOf("\n}\n", judge));
        Set<String> printed = new TreeSet<>();
        Matcher echoes = Pattern.compile("echo \"?([a-z0-9]+(?:-[a-z0-9]+)*)").matcher(judgeText);
        while (echoes.find()) {
            printed.add(echoes.group(1));
        }
        int close = body.indexOf("\nrpcbind_close() {\n");
        Matcher closeEchoes = Pattern.compile("echo \"?([a-z0-9]+(?:-[a-z0-9]+)*)")
            .matcher(body.substring(close, body.indexOf("\n}\n", close)));
        while (closeEchoes.find()) {
            printed.add(closeEchoes.group(1));
        }
        assertThat(reasons).as("step 20: every reason the judge or the close prints is declared").containsAll(printed);
        for (String language : List.of("en", "nl")) {
            String words = Files.readString(Path.of("src/server/resources/META-INF/microcopy/" + language + ".json"));
            for (String reason : reasons) {
                assertThat(words).as("step 20: %s says why rpcbind stays for %s", language, reason)
                    .contains("\"kerberos_rpcbind_why_" + reason.replace('-', '_') + "\": {\"text\": ");
            }
        }

        // 21. (found 2026-12-07) The quota count of a btrfs filesystem is one text on both sides: the helper's
        //     incus-quota arm takes the pool (or, since 28, a storage area's root) and the action, sets its own storage
        //     areas as the positional parameters, then runs exactly PrivilegedHelper.INCUS_QUOTA_LINES, which a root
        //     controller runs itself after setting its records' areas: one check of a root for both. It is optional
        //     and new in 27, so no server's helper is behind for it; an area's root and sync are asked for by 28.
        assertThat(List.of(PrivilegedHelper.Verb.INCUS_QUOTA.since(), PrivilegedHelper.Verb.INCUS_QUOTA.optional(),
                PrivilegedHelper.QUOTA_AREAS_SINCE))
            .as("step 21: new in 27 and optional, areas in 28").containsExactly(27, true, 28);
        assertThat(PrivilegedHelper.needed()).as("step 21: so it raises what a server needs not").isLessThan(27);
        assertThat(PrivilegedHelper.INCUS_QUOTA_LINES).as("step 21: the one text refuses a root of no area given it")
            .contains("is no storage area of this machine");
        assertThat(body).as("step 21: the arm runs the one text after its arguments and its own areas")
            .contains("\n    incus-quota)\n")
            .contains("\n        pool=\"$1\"\n        action=\"$2\"\n        name=\"${3:-}\"\n        set --"
                + " \"$VOLUME_ROOT_FIRST\" ${AREA_ROOTS[@]+\"${AREA_ROOTS[@]}\"} $(pool_roots)\n        "
                + PrivilegedHelper.INCUS_QUOTA_LINES + "\n");

        // 22. (G2, 2026-12-08) A container's root limit is read on its btrfs pool by the same arm, since 30: the root
        //     action takes the container's name as a third argument (no other action takes one), reads a pool of
        //     Incus only, and needs the container's folder to be a subvolume root, so a plain folder never answers for
        //     the pool's own quota group. The version stands beside the verb's, so no server's helper is behind for
        //     anything else.
        assertThat(PrivilegedHelper.ROOT_LIMIT_SINCE).as("step 22: the root read is new in 30").isEqualTo(30);
        assertThat(PrivilegedHelper.needed()).as("step 22: it raises what a server needs not").isLessThan(27);
        assertThat(body).as("step 22: only the root action takes a third argument")
            .contains("\n        [ $# -eq 2 ] || { [ $# -eq 3 ] && [ \"$2\" = root ]; } || usage\n");
        assertThat(PrivilegedHelper.INCUS_QUOTA_LINES).as("step 22: the root read refuses an area and a plain folder")
            .contains("a root disk is read on a pool of Incus").contains("!= 256 ]")
            .contains("btrfs qgroup show -rf --raw \"$v\"")
            .as("step 22: and prints the pool's count in the same call, by the state's own lines")
            .contains("case \"$action\" in state|root) r=")
            .as("step 22: and reads the figures only after the pool's filesystem was synced (second review), the sync"
                + " bounded at 10 seconds within a save's bound (third review)")
            .contains("root) if timeout 10 btrfs filesystem sync \"$m\" >/dev/null 2>&1 && q=");

        // 23. (SG1, 2026-12-09) The screen read of 31 also says why a machine may draw on no display: its kernel
        //     started with its graphics driver switched off (nomodeset on its command line, as Lambik booted until
        //     2026-12-09) and each graphics card no driver drives, read with builtins alone from world-readable
        //     files; an older helper says neither, so its read keeps today's sentence and no server is asked for 31.
        //     No version gates it: a read that does not say "graphics" is one of an older helper.
        assertThat(PrivilegedHelper.VERSION).as("step 23: the graphics facts are new in 31").isGreaterThanOrEqualTo(31);
        assertThat(PrivilegedHelper.needed()).as("step 23: no server is asked for 31").isLessThan(27);
        assertThat(body).as("step 23: the read arm prints them after what it printed before")
            .contains("        screen_displays\n        screen_state\n        screen_graphics\n")
            .as("step 23: nomodeset as a whole word of the kernel's command line")
            .contains("    read -r cmdline < /proc/cmdline || true\n").contains("        *\" nomodeset \"*) printf"
                + " 'graphics off\\n' ;;\n")
            .as("step 23: a display-class card with no driver bound")
            .contains("        case \"$class\" in 0x03*) ;; *) continue ;; esac\n")
            .contains("        [ -e \"$card/driver\" ] || printf 'undriven %s\\n' \"${card##*/}\"\n");

        // 24. (SP1, 2026-12-09) A screen's brightness and its turns (board FO166), helper 32: the read says the
        //     backlight of the display the screen draws on (or none), the machine's boot and the version of its unit's
        //     files, after everything it said before; a new arm sets a whole percent 1 to 100 only, powering the
        //     backlight on first (an iMac's gmux_backlight takes no level while bl_power is not 0) and never switching
        //     it off (SP1d: a screen showing nothing switches its outputs off alone), asked only once an operator set a
        //     brightness, so no server is asked for 32. The unit reads Hohenheim's headers with curl -D (SP1b:
        //     %header{} needs curl 7.84), opens an outside address in a second browser, keeps Firefox's popup
        //     blocking, ends both browsers and its wait at once when the unit stops, and its stop runs as the screen's
        //     account (SP1d: root never signals a pid that account's file names).
        assertThat(PrivilegedHelper.Verb.SCREEN_BRIGHT.since()).as("step 24: screen-bright is since 32").isEqualTo(32);
        assertThat(PrivilegedHelper.Verb.SCREEN_BRIGHT.optional()).as("step 24: and optional").isTrue();
        assertThat(PrivilegedHelper.needed()).as("step 24: no server is asked for 32").isLessThan(32);
        // The unit came with helper 32; a later helper (33: pool-join) keeps it, so the number stays 32.
        assertThat(ServerScreens.GLASS_SINCE).as("step 24: a page's turns need the unit of helper 32")
            .isEqualTo(32);
        assertThat(body).as("step 24: the read arm prints the backlight and the boot last")
            .contains("        screen_graphics\n        screen_backlight\n        screen_boot\n        ;;\n")
            .as("step 24: a whole percent, 1 to 100, and nothing else")
            .contains("        whole_percent='^([1-9][0-9]?|100)$'\n        [[ \"$1\" =~ $whole_percent ]] || usage\n")
            .as("step 24: the backlight's power on before its level, never off")
            .contains("                printf '0\\n' > \"$light/bl_power\"")
            .doesNotContain("printf '4\\n'")
            .as("step 24: the unit's files say their helper, and the unit follows Hohenheim's headers")
            .contains("        devices_file \"$SCREEN_HOME/glass\" 0644 \"$HELPER_VERSION\"\n")
            .contains("-o /dev/null -D - --max-time 20 -K")
            .doesNotContain("%header{")
            .contains("screen=\"$(header " + ServerScreenPages.SCREEN_HEADER.toLowerCase(Locale.ROOT) + ")\"")
            .contains("opens=\"$(header " + ServerScreenPages.OPENS_HEADER.toLowerCase(Locale.ROOT) + ")\"")
            .contains("wait=\"$(header " + ServerScreenPages.WAIT_HEADER.toLowerCase(Locale.ROOT) + ")\"")
            .contains("[ \"$screen\" = " + ServerScreenPages.DARK + " ]")
            .as("step 24: the browser has a home it can write (PAM sets the account's own over the unit's)")
            .contains("\"        export HOME=/run/$SCREEN_UNIT\" \\\n")
            .as("step 24: no popup is let through, no link opened over the page")
            .doesNotContain("dom.disable_open_during_load").doesNotContain("browser.link.open_newwindow")
            .as("step 24: a stop ends both browsers and the wait, its program's TERM unblocked and asked first")
            .contains("trap '\"'\"'kill ${browser:-} ${other:-} ${pause:-} 2>/dev/null; rm -f \"$pidfile\"; exit 0'\"'\"'"
                + " TERM INT")
            .contains("--default-signal=TERM,INT $SCREEN_SCRIPT run")
            .as("step 24: by the screen's account, never root")
            .contains("\"ExecStop=$SCREEN_SCRIPT stop\"")
            .doesNotContain("ExecStop=+");

        // 25. (S3a, 2026-12-15) A server serving its shared folders to computers, helper 36: files-serve takes the
        //     state on stdin only, judges every line and the whole state before anything changes, takes an account's
        //     name by ServedState's own rule, never names an NT hash in an argument (pdbedit imports it from a file of
        //     root's) and gives a served folder's group a name its accounts can be members of, which the shared
        //     window's own check takes as the folder's; asked only of a server switched on, so no server is asked for 36.
        assertThat(PrivilegedHelper.Verb.FILES_SERVE.optional()).as("step 25: and optional").isTrue();
        assertThat(PrivilegedHelper.needed()).as("step 25: no server is asked for 36").isLessThan(36);
        assertThat(body).as("step 25: the account rule is ServedState's")
            .contains("\nSERVE_ACCOUNT_RULE='" + ServedState.ACCOUNT_RULE + "'\n")
            .as("step 25: the state is parsed and judged whole before it is written")
            .contains("                serve_parse\n                serve_judge\n                nfs_said=\"$(nfs_write"
                + " 2>&1)\" && nfs_said=\"\" || nfs_said=\"${nfs_said:-nfsd was not set}\"\n                serve_write\n")
            .as("step 25: the NT hashes reach Samba through an import file, never an argument")
            .contains("pdbedit -i \"smbpasswd:$SERVE_IMPORT\"").doesNotContain("--set-nt-hash")
            .as("step 25: a served folder's group may carry files-serve's name for it")
            .contains("[ -n \"$named\" ] && [ \"$named\" != \"$SERVE_GROUP_PREFIX$1\" ]\n")
            .contains("    ! machine_group \"$1\" || refuse \"group $1 is one of this machine's own groups\"\n");

        // 26. (G3, 2026-12-16) A network leaving through an app asks its other names through it, helper 38: the
        //     network-route arm sends the machine's own DNS questions from the bridge's address (its forwarder's)
        //     through the way out's table beside what arrives on the bridge, with the block's own route there; taking
        //     it away is the form helper 19 answered, so an older helper still takes away what it wrote.
        assertThat(PrivilegedHelper.Verb.NETWORK_ROUTE.since()).as("step 26: network-route is since 38").isEqualTo(38);
        assertThat(PrivilegedHelper.Verb.NETWORK_ROUTE.optional()).as("step 26: and optional").isTrue();
        assertThat(PrivilegedHelper.NETWORK_ROUTE_AWAY_SINCE).as("step 26: taken away as 19 did").isEqualTo(19);
        assertThat(body).as("step 26: the forwarder's questions and the bridge's packets go the way out's table")
            .contains("-v s1=\"iif $bridge\"")
            .contains("-v s2=\"from $own ipproto udp dport 53\" -v s3=\"from $own ipproto tcp dport 53\"")
            .contains("ip route replace \"$block\" dev \"$bridge\" table \"$table\"")
            .as("step 26: only an address the bridge holds and the block the machine routes on it")
            .contains("ip -4 -o addr show dev \"$bridge\" | grep -qF \" inet $own/\"")
            .as("step 26: taking it away takes every rule of the table")
            .contains("while ip rule del lookup \"$table\" 2>/dev/null; do :; done");

        // 27. (I1a, 2026-12-16) Helper 41: volume-own gives a folder to the owner its declaration names, below the uid
        //     floor but never root nor a number the machine's own accounts or groups hold, the folder itself only; and
        //     a claim never hands out a number already owning a top folder of the place.
        assertThat(PrivilegedHelper.DECLARED_OWNER_SINCE).as("step 27: since 41").isEqualTo(41);
        assertThat(body).as("step 27: the declared owner's numbers are judged, then the folder itself given")
            .contains("[[ \"$number\" =~ ^[1-9][0-9]{0,9}$ ]] && [ \"$number\" -le \"$MAX_OWNER_UID\" ]")
            .contains("|| refuse \"uid $2 is one of this machine's own accounts\"")
            .contains("            chown \"$2:$3\" .\n            chmod 0770 .\n")
            .as("step 27: the numbers a claim passes by (step 17) are read off the top folders of the place")
            .contains("find \"$VOLUME_ROOT/shared\" -mindepth 2 -maxdepth 2 -type d -printf '%U\\n%G\\n'");

        // 28. (LE2, 2026-12-16) Helper 46: files-serve writes Samba's own smb.conf whole, the include alone, so no
        //     section of Debian's (homes, printers, print$) is ever in force; the packaged file it first replaces is
        //     kept beside it once and never overwritten; the read names, smbd running or not, what is in force that it
        //     did not write, so the controller writes again (a reload) or says it. Asked only of a server switched on.
        assertThat(PrivilegedHelper.Verb.FILES_SERVE.since()).as("step 28: files-serve is since 46").isEqualTo(46);
        assertThat(PrivilegedHelper.needed()).as("step 28: no server is asked for 46").isLessThan(46);
        assertThat(body).as("step 28: smb.conf is the include alone")
            .contains("\nSERVE_SMB_TEXT=\"# Written whole by hohenheim-helper files-serve, Samba's settings all in"
                + " $SERVE_CONF; do not edit.\n$SERVE_INCLUDE\"\n")
            .contains("        replace_file \"$SERVE_SMB_CONF\" \"$SERVE_SMB_TEXT\"$'\\n' 0644\n")
            .as("step 28: the packaged file kept once, never over a kept one, less what a helper before 46 appended")
            .contains("        if [ -f \"$SERVE_SMB_CONF\" ] && [ ! -e \"$SERVE_PACKAGED\" ]; then\n"
                + "            replace_file \"$SERVE_PACKAGED\" \"$(grep -vxF -e \"$SERVE_INCLUDE\" \\\n")
            .as("step 28: never an include appended to a file of someone else's")
            .doesNotContain("$(cat -- \"$SERVE_SMB_CONF\")\"$'\\n'")
            .as("step 28: the read names the file and every section it did not write")
            .contains("|| printf 'foreign %s\\n' \"$SERVE_SMB_CONF\"")
            .contains("*) printf 'foreign [%s]\\n' \"$name\"; continue ;;");

        // 29. (C1, 2026-12-16) Helper 47: fan-control writes only pwm<n> and pwm<n>_enable of the one hwmon folder of a
        //     chip ThermalSources knows, found by the helper itself; the unit that keeps the fans safe is written
        //     before any connector is taken, and it takes them to full once Hohenheim's word is as old as
        //     ServerCooling says. Asked only once an operator chose, so no server is asked for 47.
        assertThat(PrivilegedHelper.Verb.FAN_CONTROL.since()).as("step 29: fan-control is since 47").isEqualTo(47);
        assertThat(PrivilegedHelper.Verb.FAN_CONTROL.optional()).as("step 29: and optional").isTrue();
        assertThat(PrivilegedHelper.needed()).as("step 29: no server is asked for 47").isLessThan(47);
        assertThat(body).as("step 29: the chips are ThermalSources' fan chips")
            .contains("\nFAN_CHIPS='" + ThermalSources.helperChips() + "'\n")
            .as("step 29: the last word's age is ServerCooling's")
            .contains("\nFAN_WORD_SECONDS=" + ServerCooling.LAST_WORD_SECONDS + "\n")
            .as("step 29: the folder is found by the chip's name under the kernel's own list, never given")
            .contains("\nFAN_HWMON=/sys/class/hwmon\n")
            .as("step 29: only the pwm and its mode are written, read back")
            .contains("fan_write \"$FAN_DIR\" \"pwm${connector}_enable\" 1")
            .contains("fan_write \"$FAN_DIR\" \"pwm$connector\" \"$value\"")
            .as("step 29: the guard never sets a fan slower than full")
            .contains("&& fan_write \"$FAN_DIR\" \"pwm$connector\" 255; then");
        assertThat(body.indexOf("                    fan_units\n")).as("step 29: the unit before any connector")
            .isPositive().isLessThan(body.indexOf("fan_write \"$FAN_DIR\" \"pwm$connector\" \"$value\""));

        // 30. (NA1, 2026-12-16) Helper 49: volume-repair takes a since and judges only what changed from then on (a
        //     chmod, a chown and a rename all set ctime), which a folder keeping its own access asks alone, so no
        //     server is asked for 49; the default ACL it sets never gives others write; the folder a pool makes of its
        //     drives gets volume-share's default ACL.
        assertThat(PrivilegedHelper.KEEP_ACCESS_SINCE).as("step 30: since 49").isEqualTo(49);
        assertThat(PrivilegedHelper.needed()).as("step 30: no server is asked for 49").isLessThan(49);
        assertThat(body).as("step 30: an entry changed before the since is walked, never judged")
            .contains("    return length $since && $st->[10] < $since;\n")
            .contains("fix_dir($fh, \\@fs, $gid, $path) unless unchanged(\\@fs);")
            .as("step 30: others keep at most what they had, without write")
            .contains("(my $kept = $others) =~ tr/w/-/;")
            .contains("push @spec, \"d:g:$gid:rwx\", \"d:o::$kept\";")
            .as("step 30: set in one call that names whom it must and (85) takes the users that left off")
            .contains("system('setfacl', (length $off ? ('-x', $off) : ()), '-m', $set, '--', @{ $wanted{$spec} }) == 0")
            .as("step 30: the folder of a pool's drives inherits as volume-share's does")
            .contains("setfacl -m \"d:g:$group:rwx,d:o::rx\" -- \"$point/shared/$folder\"")
            .as("step 30: a pool's inner group files-serve named is still its writers' (volume-files, volume-repair)")
            .contains("        ! machine_group \"$group\" || continue\n");

        // 31. (S4, 2026-12-16) Helper 51: vpn-route read says the interface the client was enrolled on and that
        //     interface's own address, only while the route is up, which a machine serving its folders asks alone, so
        //     no server is asked for 51 and an older helper lets nothing of the VPN in.
        assertThat(PrivilegedHelper.VPN_READ_SINCE).as("step 31: since 51").isEqualTo(51);
        assertThat(PrivilegedHelper.needed()).as("step 31: no server is asked for 51").isLessThan(51);
        assertThat(body).as("step 31: only while the route's scope is written, from the client's own interface")
            .contains("                if [ -f \"$VPN_ROUTE_DIR/forward.nft\" ]; then\n"
                + "                    own=\"$(ip -o -4 addr show dev \"$VPN_ROUTE_INTERFACE\" 2>/dev/null")
            .contains("                        echo \"through $VPN_ROUTE_INTERFACE $own\"\n");

        // 32. (P1, 2026-12-16) Helper 53: processor-boost writes only the files of one way of ProcessorBoost.WAYS below
        //     ProcessorBoost.CPU, each read back, takes and prints the words ProcessorBoost says; asked only of a
        //     machine an operator holds off, so no server is asked for 53.
        assertThat(PrivilegedHelper.Verb.PROCESSOR_BOOST.since()).as("step 32: since 53").isEqualTo(53);
        assertThat(PrivilegedHelper.Verb.PROCESSOR_BOOST.optional()).as("step 32: and optional").isTrue();
        assertThat(PrivilegedHelper.needed()).as("step 32: no server is asked for 53").isLessThan(53);
        assertThat(body).as("step 32: the ways are ProcessorBoost's, below its folder")
            .contains("\nBOOST_CPU=" + ProcessorBoost.CPU + "\n")
            .contains("\nBOOST_WAYS='" + ProcessorBoost.helperWays() + "'\n")
            .as("step 32: it takes and prints ProcessorBoost's words")
            .contains("\n            " + ProcessorBoost.ON + "|" + ProcessorBoost.OFF + ") ;;\n")
            .contains("printf 'boost %s %s\\n' \"$2\" \"$3\"");

        // 33. (LE4, 2026-12-16) Helper 54: while Hohenheim speaks, fan-control's guard keeps the machine's highest
        //     temperatures since the last set where the minute's reading reads them, and each set empties them; a
        //     helper older than it keeps none, so the fans follow the minute's instant as before.
        assertThat(body).as("step 33: the peaks are kept where ServerCooling reads them")
            .contains("\nFAN_PEAK=" + ServerCooling.PEAK_FILE + "\n")
            .as("step 33: kept by the guard only while Hohenheim speaks")
            .contains("                    fan_peak\n                    echo 'spoken'\n")
            .as("step 33: emptied by each set, after its word")
            .contains("Hohenheim's word could not be kept; the fans turn at full within $FAN_WORD_SECONDS seconds\"\n"
                + "                    rm -f -- \"$FAN_PEAK\"\n")
            .as("step 33: (91, 2027-01-02) a device that sleeps is asked that alone and never read, every 30 seconds")
            .contains("! device_asleep \"${input%/*}/device\" \\\n                    && read -r value < \"$input\"")
            .contains("    read -r status 2>/dev/null < \"$1/power/runtime_status\" || true\n");

        // 34. (R1, 2026-12-16) Helper 55: volume-repair's preview-close and repair-close take others' write away from
        //     a file or folder in the same chmod that gives the group its rights, after its group is set, so no member
        //     of the group loses write; a file of several names keeping another of the folder's groups, a set-id file
        //     and others' read and execute are left. Asked only by a repair closing so, so no server is asked for 55.
        assertThat(PrivilegedHelper.CLOSE_OTHERS_SINCE).as("step 34: since 55").isEqualTo(55);
        assertThat(PrivilegedHelper.needed()).as("step 34: no server is asked for 55").isLessThan(55);
        assertThat(body).as("step 34: the arm takes the two ways of closing")
            .contains("        case \"$2\" in preview|repair|preview-close|repair-close) ;; *) usage ;; esac\n")
            .as("step 34: only write of others is taken (G1: once the entry names every group of the folder)")
            .contains("    my $close = $closing && ($mode & 0002);\n")
            .contains("    my $want = $close ? $group & ~0002 : $group;\n")
            .as("step 34: a set-id file stays as it is, counted")
            .contains("    if ($mode & 06000) {\n        $n{world}++ if $mode & 0002;\n        $n{other}++;\n");
        int folderGroup = body.indexOf("    if ($repair && $ch_g) { chown(-1, $gid, $fh)");
        assertThat(folderGroup).as("step 34: a folder's group is set before its rights")
            .isPositive().isLessThan(body.indexOf("    if ($repair && $mode != $group) { chmod($group, $fh)"));
        int fileGroup = body.indexOf("        if ($ch_g) { chown(-1, $to, $fh)");
        assertThat(fileGroup).as("step 34: and a file's").isPositive()
            .isLessThan(body.indexOf("        if ($mode != $now) { chmod($now, $fh)"));

        // 36. (2026-12-29) Helper 79: memory-guard prints the lines MemoryGuard reads, and the guard itself is started
        //     with its memory locked and never chosen by the kernel. Asked of every server by its minute, yet optional.
        assertThat(PrivilegedHelper.Verb.MEMORY_GUARD.since()).as("step 36: since 79").isEqualTo(79);
        assertThat(PrivilegedHelper.Verb.MEMORY_GUARD.optional()).as("step 36: and optional").isTrue();
        assertThat(body).as("step 36: its lines are MemoryGuard's")
            .contains("echo '" + MemoryGuard.RUNS_LINE + "'; else echo '" + MemoryGuard.RESTS_LINE + "'")
            .contains("join(\"\\t\", '" + MemoryGuard.EVENT + "', time(), $outcome,")
            .contains(": '" + MemoryGuard.NOBODY + "';").contains("$outcome = '" + MemoryGuard.ENDED + "'")
            .contains("'OOMScoreAdjust=-1000'").contains("'LimitMEMLOCK=infinity'")
            .as("step 36: since 81, a server that is a container itself gets none, and systemd leaves one that ends")
            .contains("    echo '" + MemoryGuard.CONTAINED_LINE + "'\n")
            .contains("                ! memory_guard_contained || exit 0\n                memory_keep_host\n")
            .contains("'StartLimitBurst=5'");

        // 37. (2026-12-29) Helper 81: area-look takes only roots it knows and volumes below them, and runs the lines a
        //     controller runs itself. Run for real: a folder closed to who looks is neither there nor gone.
        assertThat(PrivilegedHelper.Verb.AREA_LOOK.optional()).as("step 37: no server is asked for 81").isTrue();
        assertThat(body).as("step 37: the area-look arm runs PrivilegedHelper.AREA_LOOK_LINES, confined first")
            .contains("        known_root \"$1\"\n        for f in \"${@:2}\"; do below \"$1\" \"$f\" 2 2; done\n        "
                + PrivilegedHelper.AREA_LOOK_LINES + "\n");
        Path area = Files.createTempDirectory("area-look");
        Files.createDirectories(area.resolve("1/data"));
        Files.createDirectories(area.resolve("2/data"));
        Files.setPosixFilePermissions(area.resolve("2"), Set.of());
        try {
            HostShell.Result look = HostShell.local().run("set -euf; set -- " + area + " " + area + "/1/data " + area
                + "/2/data " + area + "/3/data; " + PrivilegedHelper.AREA_LOOK_LINES);
            assertThat(look.ok()).as("step 37: it ends well").isTrue();
            RootFacts facts = RootFacts.parse(look.text());
            assertThat(facts).as("step 37: what is mounted is said").isNotNull();
            assertThat(facts.seen()).as("step 37: there").containsExactly(area + "/1/data");
            assertThat(facts.gone()).as("step 37: THE ASSERTION, the closed one is not gone").containsExactly(area + "/3/data");
        } finally {
            Files.setPosixFilePermissions(area.resolve("2"), PosixFilePermissions.fromString("rwx------"));
        }

        // 34. (2026-12-30) Helper 84: OpenSSH 10.6 spells the keywords of sshd -T as its manual does, older ones in
        //     lower case. Read case and all, a server exempting every address was said to exempt nothing.
        int answers = body.indexOf("\nsshd_answers() {\n");
        String answered = body.substring(answers, body.indexOf("\n}\n", answers) + 3);
        for (String[] spelled : new String[][] {{"PerSourcePenaltyExemptList", "PerSourcePenalties"},
                {"persourcepenaltyexemptlist", "persourcepenalties"}}) {
            assertThat(HostShell.local().run("sshd() { printf '%s\\n' '" + spelled[0] + " 10.0.0.0/8,FE80::/10' '"
                    + spelled[1] + " crash:90'; }" + answered + "sshd_answers").text().strip())
                .as("step 34: one spelling, its values as they are")
                .isEqualTo("persourcepenaltyexemptlist 10.0.0.0/8,FE80::/10\npersourcepenalties crash:90");
        }
        assertThat(HostShell.local().run("sshd() { echo '/etc/ssh/sshd_config: Bad option'; return 255; }" + answered
                + "sshd_answers || echo failed").text().strip()).as("step 34: a refusal fails, in sshd's words")
            .isEqualTo("/etc/ssh/sshd_config: Bad option\nfailed");
        assertThat(body).as("step 34: and nothing else reads sshd -T").containsOnlyOnce("$(sshd -T");

        // 35. (H1, 2026-12-16) Helper 56: ssh-penalties writes the one drop-in SshPenalties.FILE and takes away the
        //     interim file and nothing else, sshd checks the whole configuration before the reload, and a check or a
        //     reload that fails puts back what stood; it prints the lines SshPenalties reads. Asked of every server by
        //     its minute, yet optional: no server is asked for 56, and an older helper refuses it in words.
        assertThat(PrivilegedHelper.Verb.SSH_PENALTIES.since()).as("step 35: since 56").isEqualTo(56);
        assertThat(PrivilegedHelper.Verb.SSH_PENALTIES.optional()).as("step 35: and optional").isTrue();
        assertThat(PrivilegedHelper.needed()).as("step 35: no server is asked for 56").isLessThan(56);
        assertThat(body).as("step 35: its files are SshPenalties'")
            .contains("\nSSH_CONFIG=" + SshPenalties.CONFIG + "\n")
            .contains("\nSSH_DROP_INS=" + SshPenalties.DROP_INS + "\n")
            .contains("\nSSH_PENALTIES_FILE=" + SshPenalties.FILE + "\n")
            .contains("\nSSH_PENALTIES_INTERIM=" + SshPenalties.INTERIM + "\n")
            .as("step 35: every way out puts back what stood, until the reload went through")
            .contains("            trap 'ssh_penalties_restore \"$kept\" || exit 77' EXIT\n")
            .contains("            if ! checked=\"$(sshd -t 2>&1)\"; then\n"
                + "                refuse \"sshd's own check refused these ranges, so what stood is back")
            .as("step 35: it prints the lines SshPenalties reads")
            .contains("echo '" + SshPenalties.ABSENT_LINE + "'")
            .contains("echo '" + SshPenalties.NO_PENALTIES_LINE + "'")
            .contains("printf '" + SshPenalties.FOREIGN + "%s\\n' \"$conf\"")
            .contains("printf '" + SshPenalties.EXEMPT + "%s\\n' \"${exempt:-" + SshPenalties.NONE + "}\"");
        int restoring = body.indexOf("trap 'ssh_penalties_restore \"$kept\" || exit 77' EXIT");
        int written = body.indexOf("&& mv -f -- \"$fresh\" \"$SSH_PENALTIES_FILE\"");
        int checked = body.indexOf("if ! checked=\"$(sshd -t 2>&1)\"");
        int reloaded = body.indexOf("if ! reloaded=\"$(ssh_penalties_reload)\"");
        int disarmed = body.indexOf("            trap - EXIT HUP INT TERM\n");
        assertThat(List.of(restoring, written, checked, reloaded, disarmed))
            .as("step 35: put back armed, written, checked, reloaded, then disarmed").isSorted()
            .allSatisfy(at -> assertThat(at).isPositive());

        // 36. (G1, 2026-12-16) Helper 57: every entry of a folder of several groups names them all in its ACL and
        //     every folder's default ACL names them all, so a program holding any one changes all of it; others lose
        //     write only after that; a pool's join hands an ACL on (posix_acl). Asked only by a repair or keeping that
        //     closes, so no server is asked for 57. Helper 58 (T1): the entry's mask is set with the names, never
        //     recalculated, so a file's named entry for its own group from a default (rwx) gives it no execute bit.
        assertThat(PrivilegedHelper.NAMES_EVERY_GROUP_SINCE).as("step 36: since 57").isEqualTo(57);
        assertThat(PrivilegedHelper.needed()).as("step 36: no server is asked for 57").isLessThan(57);
        assertThat(body).as("step 36: every group but the entry's own, by name, and in a folder's default ACL")
            .contains("        my @named = $many ? grep { $_ != $gid } @every : ();\n")
            .as("step 36: and (85) the user of each program in none of them, the mask set with the names")
            .contains("push @spec, \"g::$p\", \"m::$p\", (map { \"g:$_:$p\" } @named), map { \"u:$_:$p\" } @users;\n")
            .contains("push @spec, (map { \"d:g:$_:rwx\" } @named), map { \"d:u:$_:rwx\" } @users;\n")
            .as("step 36: it says which groups every entry names")
            .contains("    print \"\\@\\@every \", join(',', @every), \"\\n\";\n");
        assertThat(script).as("step 36: the join hands an entry's ACL to the kernel")
            .containsPattern("\nJOIN_OPTIONS=[^\n]*,posix_acl=true,never-forget-nodes=true\n");
        assertThat(body.indexOf("system('setfacl', (length $off")).as("step 36: others lose write after the names")
            .isPositive().isLessThan(body.indexOf("chmod($e->{want}, $e->{fh})"));

        // 37. (B1, 2026-12-16) Helper 59: backups-own makes an area's backups folder, named as the controller names
        //     it, and gives it to the service as staging-own gives its own; both refuse a further area that is not
        //     mounted, before anything is made, so nothing lands on the system disk beneath an area whose drive is
        //     away. Asked only when an operator puts a storage on an area, so no server is asked for 59.
        PrivilegedHelper.Verb backups = PrivilegedHelper.Verb.BACKUPS_OWN;
        assertThat(backups.since()).as("step 37: backups-own is since 59").isEqualTo(59);
        assertThat(backups.optional()).as("step 37: and optional").isTrue();
        assertThat(PrivilegedHelper.needed()).as("step 37: no server is asked for 59").isLessThan(59);
        assertThat(body).as("step 37: the folder is the one the controller keeps a storage's backups in")
            .contains("\nBACKUPS_FOLDER=" + PrivilegedHelper.BACKUPS_FOLDER + "\n")
            .contains("        own_area_folder backups-own \"$1\" \"$BACKUPS_FOLDER\"\n");
        int judged = body.indexOf("    [ \"$root\" = \"$VOLUME_ROOT_FIRST\" ] || mountpoint -q -- \"$root\" \\\n"
            + "        || refuse \"$root is not mounted: its drive is away, so nothing is made there\"\n");
        assertThat(judged).as("step 37: a further area that is not mounted is refused").isPositive()
            .as("step 37: before the folder is made").isLessThan(body.indexOf("    ensure_dir \"$folder\"\n"));

        // 38. (RS2, 2026-12-17) Helper 60: volume-copy-usage counts one copy of the snapshot tree from its quota
        //     group, read only, the place checked as volume-read checks it and refused unless it is a subvolume. Asked
        //     only to count a release's copies, so no server is asked for 60.
        PrivilegedHelper.Verb copies = PrivilegedHelper.Verb.VOLUME_COPY_USAGE;
        assertThat(List.of(copies.since(), copies.optional(), PrivilegedHelper.needed() < 60))
            .as("step 38: volume-copy-usage is since 60, optional, and no server is asked for 60")
            .containsExactly(60, true, true);
        int counted = body.indexOf("    volume-copy-usage)\n");
        assertThat(body.indexOf("        below \"$VOLUME_ROOT/.snapshots\" \"$1\" 2 2\n", counted))
            .as("step 38: the copy lies in the snapshot tree").isPositive()
            .isLessThan(body.indexOf("        btrfs qgroup show --raw -f \"./$leaf\"\n", counted));

        //     (2027-01-02) Helper 90: volume-copies-apart compares copies of one app, in the same place and each a
        //     subvolume, reading no file, and a comparison that fails ends the verb.
        PrivilegedHelper.Verb apart = PrivilegedHelper.Verb.VOLUME_COPIES_APART;
        assertThat(List.of(apart.since(), apart.optional(), PrivilegedHelper.needed() < 90))
            .as("step 38: volume-copies-apart is since 90, optional, and no server is asked for 90")
            .containsExactly(90, true, true);
        int compared = body.indexOf("    volume-copies-apart)\n");
        assertThat(body.indexOf("            below \"$VOLUME_ROOT/.snapshots\" \"$copy\" 2 2\n", compared))
            .as("step 38: each copy lies in the snapshot tree").isPositive()
            .isLessThan(body.indexOf("btrfs -q send --no-data -p ", compared));

        // 39. (RB1, 2026-12-17) Helper 61: a copy is read with each entry's POSIX ACLs and a declared volume's content
        //     is put back with them (an app's kept folders ride its backup so); a shared folder's confined write keeps
        //     what it was. Nothing asks for 61: an older helper's archive carries no ACL, as every archive did.
        int reads = body.indexOf("    volume-read)\n");
        int write = body.indexOf("    volume-write)\n");
        assertThat(List.of(body.indexOf("        tar --numeric-owner --acls -cf - .\n", reads) > reads,
                body.indexOf("            tar --numeric-owner --acls -xf -\n", write) > write,
                body.contains("setpriv --bounding-set=-mknod -- tar --numeric-owner -xf -"),
                PrivilegedHelper.needed() < 61))
            .as("step 39: read and written with ACLs, the confined write as it was, and no server asked for 61")
            .containsExactly(true, true, true, true);

        // 40. (GS1, 2026-12-17) Helper 62: card-speed writes only CardSpeed.LEVELS to CardSpeed.LEVEL_FILE of the card
        //     below CardSpeed.PCI at the address named, only while its ids are those named and its driver one of
        //     CardSpeed.DRIVERS, read back, printing the words CardSpeed reads; asked only of a machine an operator keeps
        //     a card slow on, so no server is asked for 62.
        PrivilegedHelper.Verb speed = PrivilegedHelper.Verb.CARD_SPEED;
        assertThat(List.of(speed.since(), speed.optional(), PrivilegedHelper.needed() < 62))
            .as("step 40: card-speed is since 62, optional, and no server is asked for 62")
            .containsExactly(62, true, true);
        assertThat(body).as("step 40: the folder, file, drivers and levels are CardSpeed's")
            .contains("\nCARD_PCI=" + CardSpeed.PCI + "\n")
            .contains("\nCARD_LEVEL_FILE=" + CardSpeed.LEVEL_FILE + "\n")
            .contains("\nCARD_DRIVERS='" + String.join(" ", CardSpeed.DRIVERS) + "'\n")
            .contains("\nCARD_LEVELS='" + String.join(" ", CardSpeed.LEVELS) + "'\n")
            .as("step 40: it prints what CardSpeed reads")
            .contains("        printf 'card %s %s\\n' \"$2\" \"$level\"\n");

        // 41. (XF1, 2026-12-18) Helper 63: volume-create walks an XFS folder to give its files its project only while
        //     the record beside it that its walk finished does not stand (XfsVolumeOperations.WALKED_RECORD), written
        //     after the walk and removed before it, before a put-back's copy and with the folder. An older helper walks
        //     at every create, as before, so no server is asked for 63.
        assertThat(List.of(XfsVolumeOperations.WALKED_SINCE, PrivilegedHelper.needed() < 63))
            .as("step 41: the walk record is since 63 and no server is asked for 63").containsExactly(63, true);
        int created = body.indexOf("    volume-create)\n");
        int reverted = body.indexOf("    volume-revert)\n");
        int destroyed = body.indexOf("    volume-destroy)\n");
        assertThat(body).as("step 41: the record's suffix is the controller's")
            .contains("\nXFS_WALKED=" + XfsVolumeOperations.WALKED_RECORD + "\n");
        assertThat(List.of(body.indexOf("            if xfs_walked \"$leaf\"; then\n", created) > created,
                body.indexOf("            rm -f -- \"./.$leaf$XFS_WALKED\"\n", reverted)
                    < body.indexOf("            if ! cp -a --reflink=auto", reverted),
                body.indexOf("            xfs_walk \"$leaf\"\n", reverted) > reverted,
                body.indexOf("            rm -f -- \"./.$leaf$XFS_WALKED\"\n", destroyed) > destroyed))
            .as("step 41: create reads the record, a put-back drops it before its copy and walks again, a remove"
                + " drops it").containsExactly(true, true, true, true);

        // 42. (2026-12-19) Helper 64: machine-firmware reads only the qemu.nvram link of one machine's folder below
        //     PrivilegedHelper.INCUS_POOLS and prints MachineFirmware's words; asked only by the read of a machine
        //     that asks for Secure Boot, so no server is asked for 64.
        PrivilegedHelper.Verb firmware = PrivilegedHelper.Verb.MACHINE_FIRMWARE;
        assertThat(List.of(firmware.since(), firmware.optional(), PrivilegedHelper.needed() < 64))
            .as("step 42: machine-firmware is since 64, optional, and no server is asked for 64")
            .containsExactly(64, true, true);
        assertThat(body).as("step 42: the pools' folder and the words are the controller's")
            .contains("\nMACHINE_POOLS=" + PrivilegedHelper.INCUS_POOLS + "\n")
            .contains("\nMACHINE_SAID='" + MachineFirmware.SAID + "'\n")
            .contains("\nMACHINE_NONE=" + MachineFirmware.NONE + "\n")
            .as("step 42: it reads the link alone, in a machine's folder of any pool")
            .contains("for link in \"$MACHINE_POOLS\"/*/virtual-machines/\"$1\"/qemu.nvram; do\n");

        // 43. (2026-12-19) Helper 65: volume-files write takes the upload's size: the room free where it goes is read
        //     before the first byte (less is exit 5), and the part is renamed over the file only when it holds that
        //     size, else removed (exit 6), so a stream cut short never replaces a file truncated. Asked only by a
        //     streamed write into a shared folder, so no server is asked for 65.
        assertThat(List.of(PrivilegedHelper.FILES_WRITE_SIZED, PrivilegedHelper.needed() < 65))
            .as("step 43: the sized write is since 65 and no server is asked for 65").containsExactly(65, true);
        int filesArm = body.indexOf("    volume-files)\n");
        int landed = body.indexOf("rm -f -- \"$part\"; echo \"landed ${landed:-0}\" >&2; exit 6", filesArm);
        assertThat(List.of(body.indexOf("echo \"room $(( room * 1024 ))\" >&2; exit 5", filesArm) > filesArm,
                landed > filesArm, landed < body.indexOf("if mv -f -T -- \"$part\" \"$1\"; then exit 0; fi", filesArm)))
            .as("step 43: the room is judged, and the length before the rename").containsExactly(true, true, true);

        // 44. (2026-12-19) Helper 66: guest-swap clones an in-place restore's filled stand-in into its stopped
        //     machine (GuestSwap). It takes only a controller's instance names and derives the stand-in's, touches only
        //     the files a machine's archive carries, and checks every part before it renames any; a failure before
        //     the first rename removes every part. Asked only by an in-place restore, so no server is asked for 66.
        PrivilegedHelper.Verb swap = PrivilegedHelper.Verb.GUEST_SWAP;
        assertThat(List.of(swap.since(), swap.optional(), PrivilegedHelper.needed() < 66))
            .as("step 44: guest-swap is since 66, optional, and no server is asked for 66")
            .containsExactly(66, true, true);
        String guestShape = "^" + ControllerScope.PREFIX + "-[a-z0-9]{" + ControllerIdentity.TOKEN_LENGTH + "}-"
            + ControllerScope.KIND_INSTANCE + "-[0-9]+$";
        String token = "ab12cd34";
        assertThat(List.of(ControllerScope.isTokenShaped(token), (ControllerScope.PREFIX + "-" + token + "-"
                + ControllerScope.KIND_INSTANCE + "-7").matches(guestShape)))
            .as("step 44: a token-shaped instance handle has the shape the helper takes").containsExactly(true, true);
        assertThat(body).as("step 44: the names, files and words are the controller's")
            .contains("\nSWAP_GUEST='" + guestShape + "'\n")
            .contains("\nSWAP_STAND_IN=" + NativeSnapshotSupport.STAND_IN_SUFFIX + "\n")
            .contains("\nSWAP_PROJECT=" + IncusStores.PROJECT + "\n")
            .contains("\nSWAP_IMAGE=" + NativeSnapshotSupport.MACHINE_IMAGE + "\n")
            .contains("\nSWAP_VARIABLES=" + NativeSnapshotSupport.FIRMWARE_VARIABLES + "\n")
            .contains("\nSWAP_VARIABLES_FILE='^" + MachineFirmware.VARIABLES_FILE.pattern() + "$'\n")
            .contains("\nSWAP_TPM_STATE=" + NativeSnapshotSupport.TPM_STATE + "\n")
            .contains("\nSWAP_PART=" + GuestSwap.PART + "\n")
            .contains("\nSWAP_SAID='" + GuestSwap.SAID + "'\n")
            .contains("\nSWAP_REFLINK=" + GuestSwap.Way.REFLINK.word() + "\n")
            .contains("\nSWAP_REFRESH=" + GuestSwap.Way.REFRESH.word() + "\n")
            .contains("\nSWAP_SUBVOLUME=" + GuestSwap.Way.SUBVOLUME.word() + "\n")
            .contains("\nSWAP_DROPPED=" + GuestSwap.DROPPED + "\n");
        int swapArm = body.indexOf("    guest-swap)\n");
        int untouched = body.indexOf("rm -f -- ${swap_parts[@]+\"${swap_parts[@]}\"}", swapArm);
        int cloned = body.indexOf("cp --reflink=always --preserve=mode -- \"$swap_file\" \"$swap_part\"", swapArm);
        assertThat(List.of(swapArm > 0, untouched > swapArm,
                body.indexOf("exit " + GuestSwap.UNTOUCHED_EXIT + "\n", untouched) > untouched,
                body.indexOf("[ \"$(stat -c %s -- \"$swap_file\")\" = \"$(stat -c %s -- \"$swap_part\")\" ]", cloned)
                    > cloned,
                cloned > 0 && cloned < body.indexOf("mv -f -T -- \"${swap_parts[$swap_at]}\"", swapArm)))
            .as("step 44: a failure before the renames removes every part, each part's length is checked, and the"
                + " renames come after every clone").containsExactly(true, true, true, true, true);

        // 45. (2026-12-19) Helper 67: guest-swap's probe is given the state files its reflink will be given and judges
        //     them by the SAME list (swap_carried), which is the controller's STATE_FILE composed of the same facts;
        //     once the stand-in stands the probe judges its files by the same function reflink reads (swap_sources),
        //     so a name the reflink would refuse after the stop is a refresh decided before it.
        int carried = body.indexOf("        swap_carried() {\n", swapArm);
        int sources = body.indexOf("        swap_sources() {\n", swapArm);
        int probeArm = body.indexOf("        if [ \"$swap_mode\" = probe ]; then\n", swapArm);
        int probeSaid = body.indexOf("printf '%s%s\\n' \"$SWAP_SAID\" \"$swap_way\"", probeArm);
        int stopped = body.indexOf("|| refuse \"$swap_name is not stopped\"", probeArm);
        assertThat(NativeSnapshotSupport.STATE_FILE.pattern()).as("step 45: the controller's list of state files")
            .isEqualTo(Pattern.quote(NativeSnapshotSupport.FIRMWARE_VARIABLES) + "|tpm\\."
                + NativeSnapshotSupport.DEVICE_SHAPE + "/" + Pattern.quote(NativeSnapshotSupport.TPM_STATE));
        assertThat(body).as("step 45: the helper's list is composed of the same facts")
            .contains("\nSWAP_TPM_DEVICE='" + NativeSnapshotSupport.DEVICE_SHAPE + "'\n")
            .contains("            [ \"$1\" = \"$SWAP_VARIABLES\" ] \\\n                || [[ \"$1\" =~"
                + " ^tpm\\.$SWAP_TPM_DEVICE/(.+)$ && \"${BASH_REMATCH[1]}\" == \"$SWAP_TPM_STATE\" ]]\n");
        int itemTaken = body.indexOf("            elif swap_carried \"$item\"; then\n", sources);
        int standInJudged = body.indexOf("                elif ! swap_sources; then\n", probeArm);
        int reflinkJudged = body.indexOf("        swap_sources || swap_untouched \"$swap_why\"\n", stopped);
        assertThat(List.of(carried > swapArm, sources > carried, probeArm > sources,
                itemTaken > sources && itemTaken < probeArm, body.indexOf("swap_mode\" = reflink ] &&", swapArm) < 0,
                standInJudged > probeArm && standInJudged < probeSaid, stopped > probeSaid && reflinkJudged > stopped,
                PrivilegedHelper.VERSION >= 67))
            .as("step 45: one list read by both arms before either acts, the stand-in judged by the probe as by the"
                + " reflink, and the helper raised").containsExactly(true, true, true, true, true, true, true, true);

        // 46. (2026-12-19) Helper 68: network-route reads the machine's rules once, refusing where that read fails,
        //     and keeps one rule of each kind: added where there is none, the copies an earlier apply left deleted down
        //     to one (the owner's server held four of each); NetworkRouteConfinementTest runs it for real.
        int routeArm = body.indexOf("    network-route)\n");
        int rulesRead = body.indexOf("rules=\"$(ip rule show)\" || refuse", routeArm);
        int added = body.indexOf("ip rule add pref \"$pref\" $rule lookup \"$table\"", rulesRead);
        int deleted = body.indexOf("ip rule del pref \"$pref\" $rule lookup \"$table\"", added);
        assertThat(List.of(routeArm > 0, rulesRead > routeArm, added > rulesRead, deleted > added,
                body.indexOf("ip rule show | grep", routeArm) < 0, PrivilegedHelper.VERSION >= 68))
            .as("step 46: one read that refuses, then each kind added or deleted down to one, and the helper raised")
            .containsExactly(true, true, true, true, true, true);

        // 47. (2026-12-19) Helper 69: network-route holds its lock, the one root's shell takes in
        //     OwnNetworkState.routeScript, before it reads the rules (two applies at once deleted both copies, leaving
        //     none), and takes the later copies away by their priority so the first, the one in force, stays. Since 70
        //     the lock is the machine's, no longer the table's (step 48).
        int locked = body.indexOf("exec 9>\"" + OwnNetworkState.ROUTE_LOCK + "\"", routeArm);
        int waited = body.indexOf("flock -w 15 9 || refuse", locked);
        assertThat(List.of(locked > routeArm, waited > locked, waited < rulesRead,
                OwnNetworkState.routeScript("habcdefghijklmn", 20001, "10.10.0.2", "10.10.0.1", "10.10.0.0/24",
                    "10.10.0.2", List.of())
                    .startsWith("exec 9>" + OwnNetworkState.ROUTE_LOCK + " && flock -w 15 9 && "),
                PrivilegedHelper.VERSION >= 69))
            .as("step 47: both forms lock the table before they read its rules, and the helper raised")
            .containsExactly(true, true, true, true, true);

        // 48. (2026-12-19) Helper 70: network-route puts each rule in front of every foreign one (NetBird's, wg-quick's)
        //     under one lock for the whole machine, planned by the same awk program as root's shell's form, and moves
        //     a rule standing behind by adding it in front, confirming it listed, and only then deleting the old one;
        //     NetworkRouteConfinementTest runs both forms for real.
        int planned = body.indexOf("            place='" + OwnNetworkState.ROUTE_PLACE + "'\n", routeArm);
        int confirming = body.indexOf("            listed='" + OwnNetworkState.ROUTE_LISTED + "'\n", planned);
        int moving = body.indexOf("                    move)\n", confirming);
        int movedIn = body.indexOf("ip rule add pref \"$pref\" $rule lookup \"$table\"", moving);
        int confirmed = body.indexOf("-v sel=\"$rule\" \"$listed\"", movedIn);
        int movedOut = body.indexOf("ip rule del pref \"$old\" $rule lookup \"$table\"", confirmed);
        int refusedRoom = body.indexOf("refuse\\ *) refuse \"no priority is free in front of the rule", planned);
        assertThat(List.of(planned > routeArm, confirming > planned, refusedRoom > confirming,
                refusedRoom < moving, movedIn > moving, confirmed > movedIn, movedOut > confirmed,
                OwnNetworkState.routeScript("habcdefghijklmn", 20001, "10.10.0.2", "10.10.0.1", "10.10.0.0/24",
                    "10.10.0.2", List.of())
                    .contains("'" + OwnNetworkState.ROUTE_PLACE + "'"),
                PrivilegedHelper.VERSION >= 70))
            .as("step 48: the helper's plan is the controller's, refused before any change, a move added, confirmed"
                + " and only then deleted, and the helper raised")
            .containsExactly(true, true, true, true, true, true, true, true, true);

        // 49. (2026-12-19) Helper 71: guest-swap measure says what Incus's refresh of a system container writes, by
        //     rsync's dry run with the flags Incus 7.3 runs it with (seen in ps on Daystrom), in the words GuestSwap
        //     reads; only on btrfs, after a sync, and only where both folders hold a root, refused otherwise.
        int measureArm = body.indexOf("        if [ \"$swap_mode\" = measure ]; then\n", swapArm);
        int synced = body.indexOf("btrfs filesystem sync \"$MACHINE_POOLS/$swap_pool\" >/dev/null || refuse",
            measureArm);
        int dryRun = body.indexOf("rsync -n -a -HA --sparse --devices --delete --numeric-ids --modify-window=-1 \\\n"
            + "                --xattrs --filter='-x security.selinux' --stats -- \"$swap_source/\" \"$swap_folder\"",
            measureArm);
        int measureSaid = body.indexOf("printf '%s%s %s\\n' \"$SWAP_SAID\" \"$SWAP_WRITTEN\" \"$swap_bytes\"", dryRun);
        assertThat(List.of(measureArm > swapArm, measureArm < probeArm,
                body.indexOf("|| refuse \"$swap_root holds no root\"", measureArm) > measureArm
                    && body.indexOf("|| refuse \"$swap_root holds no root\"", measureArm) < synced,
                synced > measureArm && synced < dryRun,
                dryRun > 0 && measureSaid > dryRun, body.contains("\nSWAP_WRITTEN=" + GuestSwap.WRITTEN + "\n"),
                GuestSwap.written("g", true, GuestSwap.SAID + GuestSwap.WRITTEN + " 50335124"),
                String.valueOf(GuestSwap.written("g", true, GuestSwap.SAID + GuestSwap.WRITTEN + " ")),
                PrivilegedHelper.VERSION >= 71))
            .as("step 49: roots judged, the pool synced, the refresh's own rsync run dry, said in GuestSwap's words")
            .containsExactly(true, true, true, true, true, true, 50335124L, "null", true);

        // 50. (2026-12-19) Helper 72: guest-swap subvolume exchanges a stopped system container's subvolume with a
        //     snapshot of its stopped stand-in's (measured on Daystrom: no file skipped by size and time, its root size
        //     limit, snapshots, MAC and ID mapping kept). Both stopped and both whole subvolumes are judged before the
        //     part is made, the container's limits read before it too, its backup.yaml and credentials and limits
        //     carried into the part, and only then the one exchange; a failure before it removes the part (exit 5).
        //     drop removes only a subvolume, and says so in GuestSwap's words.
        int subvolumeArm = body.indexOf("        if [ \"$swap_mode\" = subvolume ]; then\n", swapArm);
        int bothStopped = body.indexOf("|| refuse \"$swap_name is not stopped\"", subvolumeArm);
        int bothJudged = body.indexOf("swap_subvolume \"$swap_source\" || swap_untouched \"$swap_why\"", subvolumeArm);
        int limits = body.indexOf("swap_limits=\"$(btrfs qgroup show -re --raw -f -- \"$swap_folder\"", subvolumeArm);
        int snapshot = body.indexOf("btrfs subvolume snapshot -- \"$swap_source\" \"$swap_aside\"", subvolumeArm);
        int carriedOver = body.indexOf("for swap_kept in backup.yaml credentials; do", snapshot);
        int limited = body.indexOf("btrfs qgroup limit $swap_limit -- \"$swap_aside\"", carriedOver);
        int exchange = body.indexOf("mv --exchange -T -- \"$swap_aside\" \"$swap_folder\" || swap_untouched", limited);
        int dropArm = body.indexOf("        if [ \"$swap_mode\" = drop ]; then\n", swapArm);
        assertThat(List.of(subvolumeArm > swapArm, bothStopped > subvolumeArm, bothJudged > bothStopped,
                limits > bothJudged,
                snapshot > limits, carriedOver > snapshot, limited > carriedOver, exchange > limited,
                body.indexOf("printf '%s%s\\n' \"$SWAP_SAID\" \"$SWAP_SUBVOLUME\"", exchange) > exchange,
                dropArm > swapArm && body.indexOf("|| refuse \"$swap_aside is no subvolume\"", dropArm) > dropArm,
                body.indexOf("printf '%s%s\\n' \"$SWAP_SAID\" \"$SWAP_DROPPED\"", dropArm) > dropArm,
                GuestSwap.answered("g", true, GuestSwap.SAID + "subvolume", GuestSwap.Way.SUBVOLUME),
                GuestSwap.answered("g", true, GuestSwap.SAID + "subvolume", GuestSwap.Way.REFLINK),
                PrivilegedHelper.VERSION >= 72))
            .as("step 50: stopped and whole judged, limits read, part made, carried, limited, then one exchange")
            .containsExactly(true, true, true, true, true, true, true, true, true, true, true,
                GuestSwap.Way.SUBVOLUME, GuestSwap.Way.REFRESH, true);

        // 51. (2026-12-20) Helper 73: guest-swap's probe and measure say a container's room in GuestSwap's words (its
        //     stand-in's referenced bytes, its own, its referenced limit), read from the subvolumes' own qgroups after
        //     a sync: the probe before its answer, the measure before any refusal of its roots, so GuestSwap judges
        //     the root size limit before anything stops.
        int qgroupRead = body.indexOf("        swap_qgroup() {\n", swapArm);
        int roomSaid = body.indexOf("        swap_room() {\n", swapArm);
        int measureRoom = body.indexOf("            swap_room\n", measureArm);
        int containerProbe = body.indexOf("        if [ \"$swap_mode\" = probe ] && [ -d \"$swap_folder\" ]", swapArm);
        int probeRoom = body.indexOf("            swap_room\n", containerProbe);
        assertThat(List.of(body.contains("\nSWAP_ROOM=" + GuestSwap.ROOM + "\n"),
                qgroupRead > swapArm && qgroupRead < measureArm, roomSaid > qgroupRead && roomSaid < measureArm,
                body.indexOf("[ \"$(stat -c %i -- \"$1\" 2>/dev/null || true)\" = 256 ]", qgroupRead) < roomSaid,
                body.indexOf("printf '%s%s %s %s %s\\n' \"$SWAP_SAID\" \"$SWAP_ROOM\" \"$swap_held\" \"$swap_own\""
                    + " \"$swap_limit\"", roomSaid) < measureArm,
                measureRoom > measureArm && measureRoom < body.indexOf("|| refuse \"$swap_root holds no root\"",
                    measureArm),
                containerProbe > measureArm && probeRoom > containerProbe && probeRoom < body.indexOf(
                    "printf '%s%s\\n' \"$SWAP_SAID\" \"$swap_way\"", containerProbe), PrivilegedHelper.VERSION >= 73))
            .as("step 51: the room read from each subvolume's own qgroup, said by probe and measure before they end")
            .containsExactly(true, true, true, true, true, true, true, true);

        // 52. (2026-12-20) Helper 74: guest-swap back puts a stopped container back on the subvolume its way back was
        //     taken of (that snapshot's parent), exchanging it back from aside or saying it is held already, and
        //     refuses anything else; drop awaits every subvolume removed before it (the way back) before its own, as
        //     btrfs marks the qgroups inconsistent when a subvolume born a snapshot goes while a snapshot of it holds
        //     its tree (Daystrom, kernel 7.1.5). The words are GuestSwap's.
        int backArm = body.indexOf("        if [ \"$swap_mode\" = back ]; then\n", swapArm);
        int backStopped = body.indexOf("|| refuse \"$swap_guest is not stopped\"", backArm);
        int origin = body.indexOf("swap_origin=\"$(swap_uuid \"$MACHINE_POOLS/$swap_pool/containers-snapshots/"
            + "$swap_guest/$1\" Parent)\"", backStopped);
        int held = body.indexOf("printf '%s%s\\n' \"$SWAP_SAID\" \"$SWAP_HELD\"", origin);
        int exchangedBack = body.indexOf("mv --exchange -T -- \"$swap_aside\" \"$swap_folder\" || refuse", held);
        int dropSync = body.indexOf("timeout 100 btrfs subvolume sync -- \"$MACHINE_POOLS/$swap_pool\"", dropArm);
        assertThat(List.of(body.contains("\nSWAP_RETURNED=" + GuestSwap.RETURNED + "\n"),
                body.contains("\nSWAP_HELD=" + GuestSwap.HELD + "\n"),
                body.contains("        case \"$swap_mode\" in probe|reflink|measure|subvolume|drop|back) ;;"),
                backArm > dropArm, backStopped > backArm, origin > backStopped, held > origin,
                exchangedBack > held, body.indexOf("printf '%s%s\\n' \"$SWAP_SAID\" \"$SWAP_RETURNED\"", exchangedBack)
                    > exchangedBack,
                dropSync > dropArm && dropSync < body.indexOf("btrfs subvolume delete -- \"$swap_aside\" >/dev/null"
                    + " || refuse", dropArm),
                PrivilegedHelper.VERSION >= GuestSwap.BACK_SINCE))
            .as("step 52: back exchanges only the way back's own subvolume; drop awaits the drops before it")
            .containsExactly(true, true, true, true, true, true, true, true, true, true, true);

        // 53. (2026-12-22) Helper 75: network-route takes the ranges a network reaches over the VPN, each sent to the
        //     way in with an unreachable route behind it and read for its shape first, for a network that leaves
        //     through no app ('direct') too; what the call does not name goes from the table, as root's shell's form
        //     does it.
        int rangeShape = body.indexOf("refuse \"'$range' is not an IPv4 range\"", routeArm);
        int rangeSent = body.indexOf("ip route replace \"$range\" via \"$way_in\" dev \"$bridge\" table \"$table\"",
            rangeShape);
        int rangeClosed = body.indexOf("ip route replace unreachable \"$range\" metric 4000 table \"$table\"", rangeSent);
        int othersGone = body.indexOf("ip route del \"$to\" table \"$table\" || refuse", rangeClosed);
        String direct = OwnNetworkState.routeScript("habcdefghijklmn", 20001, null, "10.10.0.1", "10.10.0.0/24",
            "10.10.0.2", List.of("10.47.0.0/16"));
        assertThat(List.of(rangeShape > routeArm, rangeSent > rangeShape, rangeClosed > rangeSent,
                othersGone > rangeClosed, othersGone < rulesRead,
                direct.contains("ip route replace 10.47.0.0/16 via 10.10.0.2 dev habcdefghijklmn table 20001"),
                direct.contains("ip route replace unreachable 10.47.0.0/16 metric 4000 table 20001"),
                !direct.contains("replace default"), PrivilegedHelper.VERSION >= PrivilegedHelper.NETWORK_ROUTE_REACHES_SINCE))
            .as("step 53: both forms send a range to the way in, closed behind it, and take away what is not named")
            .containsExactly(true, true, true, true, true, true, true, true, true);

        // 54. (2026-12-24) Helper 76: loop-direct takes no argument and answers per storage root in LoopDirectIo's
        //     words, so no caller names a device; it is optional, and no server is asked for 76.
        PrivilegedHelper.Verb loops = PrivilegedHelper.Verb.LOOP_DIRECT;
        assertThat(List.of(loops.since(), loops.optional(), PrivilegedHelper.needed() < 76,
                PrivilegedHelper.heartbeatWanted() < 76))
            .as("step 54: loop-direct is since 76 and optional").containsExactly(76, true, true, true);
        assertThat(body).as("step 54: the arm's place and words are LoopDirectIo's")
            .contains("\nLOOP_BLOCKS=" + LoopDirectIo.BLOCKS + "\nLOOP_NONE=" + LoopDirectIo.NONE + "\nLOOP_DIRECT="
                + LoopDirectIo.DIRECT + "\nLOOP_SWITCHED=" + LoopDirectIo.SWITCHED + "\nLOOP_REFUSED="
                + LoopDirectIo.REFUSED + "\nLOOP_UNKNOWN=" + LoopDirectIo.UNKNOWN + "\nLOOP_WHY='" + LoopDirectIo.WHY
                + "'\n");

        // 55. (2026-12-24) Helper 77: volume-renumber keeps to the uids volume-own gives folders to, on both sides, and
        //     only the restore of an app that runs as its own user into another app asks it, so no server needs 77.
        PrivilegedHelper.Verb renumbers = PrivilegedHelper.Verb.VOLUME_RENUMBER;
        String renumber = body.substring(body.indexOf("    volume-renumber)\n"), body.indexOf("    nft-apply)\n"));
        assertThat(List.of(renumbers.since(), PrivilegedHelper.needed() < 77,
                renumber.contains("[ \"$2\" -lt \"$MIN_OWNER_UID\" ]"),
                renumber.contains("[ \"$from\" -lt \"$MIN_OWNER_UID\" ]")))
            .as("step 55: since 77, asked of no other server, both numbers above the floor")
            .containsExactly(77, true, true, true);

        // 56. (2026-12-30) Helper 82: reset-reason only reads, through a mapping that cannot write and never on a
        //     virtual machine or another maker's processor; a boost held off is held from the machine's start on.
        String reset = body.substring(body.indexOf("    reset-reason)\n"), body.indexOf("    area-look)\n"));
        assertThat(List.of(PrivilegedHelper.Verb.RESET_REASON.since(), PrivilegedHelper.needed() < 82,
                reset.contains("sysopen(my $m, \"/dev/mem\", O_RDONLY)"),
                reset.contains("syscall(9, 0, 4096, 1, 1, fileno($m), 0xFED80000)"),
                !reset.contains("O_RDWR") && !reset.contains("syswrite"),
                reset.contains(": AuthenticAMD$'") && reset.contains(" hypervisor'")
                    && reset.contains("! systemd-detect-virt --quiet"),
                body.contains("\n        boost_at_start \"$2\" \"$3\" || refuse ")))
            .as("step 56: read only, on the machine itself").containsExactly(82, true, true, true, true, true, true);

        // 57. (2026-12-30) Helper 83: ssh-passwords writes SshPasswords' two files and prints its lines. Every way out
        //     puts back what stood, armed before anything is written and disarmed only by a key that got in after; what
        //     refuses is written before sshd is pointed at it, as PAM takes passwords for a service without a file.
        PrivilegedHelper.Verb passwords = PrivilegedHelper.Verb.SSH_PASSWORDS;
        assertThat(List.of(passwords.since(), passwords.optional(), PrivilegedHelper.needed() < 83))
            .as("step 57: since 83, asked of no server").containsExactly(83, true, true);
        assertThat(body).as("step 57: its files are SshPasswords'")
            .contains("\nSSH_PASSWORDS_FILE=" + SshPasswords.FILE + "\nSSH_PASSWORDS_SERVICE=" + SshPasswords.SERVICE
                + "\nSSH_PASSWORDS_PAM=" + SshPasswords.PAM + "\n");
        String passwordsArm = body.substring(body.indexOf("    ssh-passwords)\n"), body.indexOf("    backups-own)\n"));
        for (SshPasswords.Sshd sshd : SshPasswords.Sshd.values()) {
            assertThat(passwordsArm).as("step 57: %s", sshd).contains(sshd == SshPasswords.Sshd.PEOPLE
                ? "printf '" + sshd.line() + " %s\\n' \"$people\"" : "echo '" + sshd.line() + "'");
        }
        String switched = body.substring(body.indexOf("\nssh_passwords_switch() {\n"));
        assertThat(List.of("trap ssh_passwords_end EXIT", "ssh_passwords_prove \"$2\"", "SSH_KEPT=\"$said\"",
                "ssh_passwords_write \"$SSH_PASSWORDS_PAM\"", "ssh_passwords_write \"$SSH_PASSWORDS_FILE\"",
                "sshd -t 2>&1", "ssh_passwords_tell", "ssh_passwords_sign_in 5", "SSH_KEPT=\"\"").stream()
                .map(switched::indexOf).toList())
            .as("step 57: the order that never locks anybody out").doesNotContain(-1).isSorted();

        // 58. (2026-12-31) Helper 86: the volume verbs take the places folder of a pool's drive as a root, only while
        //     that drive's own file system is mounted there; no size limit; its paths are none of the pool's; and what
        //     the join keeps free of each drive is what a backup leaves free of it.
        assertThat(body).as("step 58: one name").contains("\nPLACES_FOLDER=" + PrivilegedHelper.PLACES_FOLDER + "\n")
            .as("step 58: its own file system").contains("= \"btrfs ${PLACES_MOUNT##*/}\" ] || refuse ")
            .as("step 58: judged before a verb's work").contains("    if [ -n \"$PLACES_ROOT\" ]; then\n        places_there\n")
            .as("step 58: no size limit").contains("[ -z \"$PLACES_ROOT\" ] || refuse ")
            .as("step 58: no path of the pool's").contains("-path \"$2/$PLACES_FOLDER\" -prune -o -printf")
            .as("step 58: the reserve").contains(",minfreespace="
                + JoinedVolumeKind.KEPT_FREE_BYTES / (1024 * 1024 * 1024) + "G,");
        assertThat(PrivilegedHelper.needed()).as("step 58: asked of no other server").isLessThan(86);

        // 59. (2026-12-31) Helper 88: ssh-keys only reads and says no line of a file itself; it ends with the word its
        //     reader takes an answer for whole by, and says the keys ssh-passwords proved with, noted before their use.
        PrivilegedHelper.Verb keys = PrivilegedHelper.Verb.SSH_KEYS;
        String keysArm = body.substring(body.indexOf("    ssh-keys)\n"), body.indexOf("    ssh-recording)\n"));
        assertThat(List.of(keys.since(), keys.optional(), PrivilegedHelper.needed() < 88)).as("step 59")
            .containsExactly(88, true, true);
        assertThat(keysArm).as("step 59").contains("echo 'read'\n        ;;", "echo 'sshd none'", "'unread %s\\n'",
            "echo 'also command'", "echo 'also certificates'", "sed 's/^/proof /'").doesNotContain(" rm ", " > ", "tee");
        String proves = body.substring(body.indexOf("\nssh_passwords_prove() {\n"));
        assertThat(proves.indexOf(">> \"$SSH_PROOFS\"")).as("step 59: noted before it signs in")
            .isBetween(0, proves.indexOf("ssh_passwords_sign_in"));

        // 60. (2026-12-31) Helper 89: ssh-recording can keep nobody out (a full queue drops, it never waits), looks at no
        //     process without a sign-in, writes nothing raw to a disk, never runs the distribution's own service, and
        //     says how it stands in the words SshRecording reads.
        PrivilegedHelper.Verb recording = PrivilegedHelper.Verb.SSH_RECORDING;
        assertThat(List.of(recording.since(), recording.optional(), PrivilegedHelper.needed() < 89)).as("step 60")
            .containsExactly(89, true, true);
        String recorder = body.substring(body.indexOf("\nssh_recording_runs() {\n"), body.indexOf("\n# What ssh-passwords writes"));
        assertThat(recorder).as("step 60").contains("'--backlog_wait_time 0'", "'-f 1'", "'-a never,task -F auid=unset'",
            "'-a never,task -F auid>=65536'", "\nwrite_logs = no\n", "-F auid<65536 -k hohenheim-run", " hohenheim-in\n",
            " hohenheim-starts\n", "args = /run/hohenheim-ssh\n").doesNotContain("systemctl start auditd", "/var/log");
        String recordingArm = body.substring(body.indexOf("    ssh-recording)\n"), body.indexOf("    backups-own)\n"));
        for (SshRecording.Standing standing : List.of(SshRecording.Standing.ON, SshRecording.Standing.OFF,
                SshRecording.Standing.STOPPED, SshRecording.Standing.NONE, SshRecording.Standing.CONTAINED,
                SshRecording.Standing.MISSING, SshRecording.Standing.TAKEN)) {
            assertThat(recordingArm).as("step 60").contains("recording " + standing.token());
        }
        assertThat(script).as("step 60: kept from starting as it is installed")
            .contains("[ \"$PACKAGE_STEP\" = record ] && ! systemctl mask --quiet auditd.service audit-rules.service");

        // 61. (2027-01-02) Helper 92: files-serve opens folders by NFS too. Every computer's file lands as the served
        //     files' account in the folder's group, over NFS 4.2 alone, whose default access is the server's to apply;
        //     its server is kept from starting as it is installed, and every line it takes and prints is one
        //     ServedState writes and reads.
        assertThat(List.of(PrivilegedHelper.NFS_SINCE, PrivilegedHelper.Verb.FILES_SERVE.since())).as("step 61: asked"
            + " of no server that opens nothing by NFS").containsExactly(92, 46);
        String nfs = body.substring(body.indexOf("\n# --- a server opening its shared folders by NFS"),
            body.indexOf("\n# A storage root in a loop file"));
        assertThat(nfs).as("step 61: nobody lands as another").contains("($entry,sync,no_subtree_check,all_squash,"
                + "anonuid=$FILES_UID,anongid=$group,sec=sys,fsid=$fsid)")
            .as("step 61: NFS 4.2 alone").contains("'vers2=n' 'vers3=n' 'vers4=y' 'vers4.0=n' 'vers4.1=n' \\\n"
                + "        'vers4.2=y'").doesNotContain("no_root_squash", "chmod", "777");
        ServedNfs.Export film = new ServedNfs.Export("Films", "/srv/a/shared/Films", 8001,
            ServedNfs.fsidOf("/srv/a/shared/Films"), new TreeSet<>(), new TreeSet<>(Set.of("10.0.0.9")));
        ServedState opened = ServedState.NOTHING.with(new ServedNfs(2049, List.of("10.0.0.2"), List.of(film)));
        for (String line : opened.text().split("\n")) {
            assertThat(body).as("step 61: the helper takes '" + line + "'").contains("\n            "
                + line.split(" ")[0] + ")\n");
        }
        assertThat(ServedState.read("nfsd running\nnfs 2049\nnfs-address 10.0.0.2\nexport Films /srv/a/shared/Films 8001 "
                + film.fsid() + " - 10.0.0.9\n").nfs()).as("step 61: and what it prints is read as the same")
            .isEqualTo(opened.nfs());
        for (String fact : List.of("nfsd running", "nfs %s", "nfs-address %s", "nfs-foreign %s", "nfs-client %s",
                "forgets %s", "\"export\", name, path, groups[path], ids[path],")) {
            assertThat(nfs).as("step 61: it prints " + fact).contains(fact);
        }
        assertThat(script).as("step 61: kept from starting as it is installed").contains("! nfs_install_closed; then\n");
    }
}
