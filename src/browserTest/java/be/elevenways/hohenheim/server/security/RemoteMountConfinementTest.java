package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.instance.RemoteFolders;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.protoblast.server.process.RunningProcess;
import be.elevenways.protoblast.server.process.Subprocess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The privileged helper's remote-mount arm: a shared folder of another machine is mounted only by the name of its
 * record ({@code sf<id>}), from a machine named by a plain name or address, of a kind it knows (NFS by address, or by
 * name at an address given as {@code addr=}; SMB 3 encrypted with an account), with a version and options of that
 * kind's allowed set, and an account's password only on stdin; every other call is refused before anything is
 * mounted, and a valid one goes on to the machine.
 *
 * AIDEV-NOTE: run for real as VolumeShareConfinementTest runs the shared-folder arms (bash, the helper body the
 * installer writes, an unprivileged user namespace), with its mount root and lock moved into the test's folder (the
 * two lines of the helper the test rewrites). No call here mounts anything: a valid spec is proven "handed on" by the
 * refusal that only comes after every shape check (the mount program missing, or the machine not answering on the
 * loopback address, where nothing serves NFS or SMB here). What a mount does on a real machine is the Daystrom proof.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class RemoteMountConfinementTest {

    private static final int REFUSED = 77;

    private static final int USAGE = 64;

    @TempDir
    Path folder;

    private Path helper;

    /** The first and last line of the helper's own block of the machine's name list, as its text gives them. */
    private List<String> hostsBlock;

    @BeforeEach
    void writeHelper() throws IOException {
        String root = "\nREMOTE_ROOT=" + PrivilegedHelper.REMOTE_ROOT + "\n";
        String locks = "\nREMOTE_LOCKS=/run/hohenheim-remote\n";
        String wait = "\nREMOTE_LOCK_WAIT=20\n";
        String kerberos = "\nKERBEROS_DIR=/etc/hohenheim/kerberos\n";
        String hosts = "\nHOSTS_FILE=/etc/hosts\n";
        String text = HostFixtures.helperFor(this.folder.resolve("volumes").toString());
        assertThat(text).as("the helper keeps its mount root, locks, Kerberos and name list where the test moves them from")
            .contains(root, locks, wait, kerberos, hosts);
        this.helper = this.folder.resolve("hohenheim-helper");
        this.hostsBlock = List.of(quoted(text, "HOSTS_BEGIN"), quoted(text, "HOSTS_END"));
        Files.writeString(this.helper, text.replace(root, "\nREMOTE_ROOT=" + this.folder.resolve("remote") + "\n")
            .replace(locks, "\nREMOTE_LOCKS=" + this.folder.resolve("locks") + "\n")
            .replace(wait, "\nREMOTE_LOCK_WAIT=1\n")
            .replace(kerberos, "\nKERBEROS_DIR=" + this.folder.resolve("kerberos") + "\n")
            .replace(hosts, "\nHOSTS_FILE=" + this.folder.resolve("hosts") + "\n"));
    }

    /** @return the single-quoted value the helper's text gives {@code name} */
    private static String quoted(String text, String name) {
        int start = text.indexOf("\n" + name + "='") + name.length() + 3;
        return text.substring(start, text.indexOf("'\n", start));
    }

    /** @return per refused call: what it is, and its arguments after the arm's name */
    static Stream<Arguments> refusedCalls() {
        return Stream.of(
            Arguments.of("a name that is no record's", List.of("archive", "read", "nfs", "nas", "/a", "4", "-")),
            Arguments.of("a name stepping out", List.of("../etc", "unmount")),
            Arguments.of("a name of number zero", List.of("sf0", "unmount")),
            Arguments.of("a kind it does not know", List.of("sf1", "read", "sshfs", "nas", "/a", "4", "-")),
            Arguments.of("a machine starting with a dash", List.of("sf1", "read", "nfs", "-onas", "/a", "4", "-")),
            Arguments.of("a machine with a space", List.of("sf1", "read", "nfs", "n as", "/a", "4", "-")),
            Arguments.of("a machine with a colon", List.of("sf1", "read", "nfs", "nas:/x", "/a", "4", "-")),
            Arguments.of("an NFS folder that is relative", List.of("sf1", "read", "nfs", "nas", "a/b", "4", "-")),
            Arguments.of("an NFS folder stepping up", List.of("sf1", "read", "nfs", "nas", "/a/../etc", "4", "-")),
            Arguments.of("an NFS folder with a comma", List.of("sf1", "read", "nfs", "nas", "/a,b", "4", "-")),
            Arguments.of("an NFS version it does not offer", List.of("sf1", "read", "nfs", "nas", "/a", "2", "-")),
            Arguments.of("an NFS option outside its set", List.of("sf1", "read", "nfs", "nas", "/a", "4", "nolock")),
            Arguments.of("an NFS option smuggling another", List.of("sf1", "read", "nfs", "nas", "/a", "4",
                "noatime,sec=none")),
            Arguments.of("an NFS security outside its set", List.of("sf1", "read", "nfs", "nas", "/a", "4",
                "sec=none")),
            Arguments.of("Kerberos before the machine's Kerberos settings", List.of("sf1", "read", "nfs", "nas",
                "/a", "4", "sec=krb5p")),
            Arguments.of("an nconnect out of range", List.of("sf1", "read", "nfs", "nas", "/a", "4", "nconnect=17")),
            Arguments.of("an rsize too small", List.of("sf1", "read", "nfs", "nas", "/a", "4", "rsize=512")),
            Arguments.of("an SMB option of NFS's", List.of("sf1", "read", "smb", "nas", "alia", "3", "nconnect=2",
                "skerit")),
            Arguments.of("an NFS address that is a name", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "addr=nas.example")),
            Arguments.of("an NFS address beside an address", List.of("sf1", "read", "nfs", "10.0.0.2", "/a", "4.1",
                "addr=10.0.0.3")),
            Arguments.of("two NFS addresses", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "addr=10.0.0.3,addr=10.0.0.4")),
            Arguments.of("an SMB address", List.of("sf1", "read", "smb", "nas", "alia", "3", "addr=10.0.0.3",
                "skerit")),
            Arguments.of("an SMB share that is a path", List.of("sf1", "read", "smb", "nas", "/volume1/alia", "3", "-",
                "skerit")),
            Arguments.of("an SMB share stepping up", List.of("sf1", "read", "smb", "nas", "alia/../x", "3", "-",
                "skerit")),
            Arguments.of("an SMB version below 3", List.of("sf1", "read", "smb", "nas", "alia", "2.1", "-", "skerit")),
            Arguments.of("an SMB account with a comma", List.of("sf1", "read", "smb", "nas", "alia", "3", "-",
                "skerit,password=x")),
            Arguments.of("an SMB file mode that is no mode", List.of("sf1", "read", "smb", "nas", "alia", "3",
                "file_mode=777", "skerit")),
            Arguments.of("an SMB option asking a password", List.of("sf1", "read", "smb", "nas", "alia", "3",
                "password=x", "skerit")),
            Arguments.of("a second NFS security", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "sec=sys,noatime,sec=sys")),
            Arguments.of("an empty NFS address", List.of("sf1", "read", "nfs", "nas", "/a", "4.1", "addr=")),
            Arguments.of("a loopback address", List.of("sf1", "read", "nfs", "nas", "/a", "4.1", "addr=127.0.1.1")),
            Arguments.of("the address of this network", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "addr=0.0.0.0")),
            Arguments.of("an IPv4 octet past 255", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "addr=10.0.0.256")),
            Arguments.of("the unspecified IPv6 address", List.of("sf1", "read", "nfs", "nas", "/a", "4.1", "addr=::")),
            Arguments.of("the IPv6 loopback", List.of("sf1", "read", "nfs", "nas", "/a", "4.1", "addr=::1")),
            Arguments.of("a loopback mapped into IPv6", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "addr=::ffff:127.0.0.1")),
            Arguments.of("an IPv6 address of three groups", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "addr=fd00:1:2")),
            Arguments.of("an IPv6 address with two ::", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "addr=fd00::1::2")),
            Arguments.of("an IPv6 group of five digits", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "addr=fd00::12345")),
            Arguments.of("an IPv6 address of nine groups", List.of("sf1", "read", "nfs", "nas", "/a", "4.1",
                "addr=1:2:3:4:5:6:7:8:9")));
    }

    /** (SFCc review 6) Another machine's address is taken as IPv4 or IPv6, in each of their written forms. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"192.0.2.10", "fd00::5", "fe80::1", "1:2:3:4:5:6:7:8", "::ffff:192.0.2.10", "2001:db8::"})
    void anAddressOfAnotherMachineIsTaken(String address) {
        Result read = run(null, List.of("sf7", "read", "nfs", "nas.example", "/volume1/alia", "4.1",
            "sec=sys,addr=" + address));
        assertThat(read.exitCode()).as(address + " is taken (" + read.stderr().trim() + ")").isZero();
    }

    /** @return per name list the helper refuses to write a folder's line into: what it is, its text and the words */
    static Stream<Arguments> refusedNameLists() throws IOException {
        String self = Files.readString(Path.of("/proc/sys/kernel/hostname")).trim();
        return Stream.of(
            Arguments.of("the name localhost", "localhost", "", "names this machine itself"),
            Arguments.of("this machine's own name", self, "", "names this machine itself"),
            Arguments.of("this machine's own short name", self.split("\\.")[0].toUpperCase(Locale.ROOT), "",
                "names this machine itself"),
            Arguments.of("a name the list gives a loopback address", "nas.example", "127.0.1.1 nas.example nas\n",
                "the loopback address 127.0.1.1"),
            Arguments.of("a line like a marker that is none", "nas.example", "# hohenheim: my own note\n",
                "looks like a line of the helper's block but is not one"),
            Arguments.of("an end without a begin", "nas.example", "@END@\n", "without its begin"),
            Arguments.of("a begin without an end", "nas.example", "@BEGIN@\n10.0.0.3 nas.example # sf2\n",
                "has no end"),
            Arguments.of("a second begin", "nas.example", "@BEGIN@\n@BEGIN@\n@END@\n", "a second begin"));
    }

    /**
     * (SFCc review 2, 3, 5) A folder's name line is refused before anything is mounted, the name list left as it was,
     * where the name is this machine itself or the list's block is not the helper's own as it writes it.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedNameLists")
    void aNameListTheHelperWouldNotWriteIsLeftAsItWas(String shape, String name, String lines, String words)
            throws IOException {
        Path hosts = this.folder.resolve("hosts");
        String text = "127.0.0.1 localhost\n" + lines.replace("@BEGIN@", this.hostsBlock.get(0))
            .replace("@END@", this.hostsBlock.get(1));
        Files.writeString(hosts, text);
        Result result = run(null, List.of("sf1", "mount", "nfs", name, "/volume1/alia", "4.1", "addr=10.0.0.3"));
        assertThat(result.exitCode()).as(shape + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as(shape + " says so").contains(words).contains("nothing was mounted");
        assertThat(hosts).as(shape + ": the list as it was").hasContent(text);
        assertThat(this.folder.resolve("remote")).as(shape + ": no mount point was made").doesNotExist();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedCalls")
    void everyOtherCallIsRefusedBeforeAnythingIsMounted(String shape, List<String> arguments) {
        Result result = run(null, arguments);
        assertThat(result.exitCode()).as(shape + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as(shape + " says so").contains("hohenheim-helper: refused:");
        assertThat(this.folder.resolve("remote")).as(shape + ": no mount point was made").doesNotExist();
    }

    /** @return per refused Kerberos call: what it is, its arm and its arguments */
    static Stream<Arguments> refusedKerberosCalls() {
        return Stream.of(
            Arguments.of("a realm in small letters", "remote-kerberos", List.of("set", "example.org", "example.org",
                "kdc.example.org")),
            Arguments.of("a domain with an underscore", "remote-kerberos", List.of("set", "EXAMPLE.ORG", "ex_ample.org",
                "kdc.example.org")),
            Arguments.of("a KDC starting with a dash", "remote-kerberos", List.of("set", "EXAMPLE.ORG", "example.org",
                "-okdc")),
            Arguments.of("a KDC with a space", "remote-kerberos", List.of("set", "EXAMPLE.ORG", "example.org",
                "kdc one")),
            Arguments.of("nine KDCs", "remote-kerberos", List.of("set", "EXAMPLE.ORG", "example.org",
                "a,b,c,d,e,f,g,h,i")),
            Arguments.of("a ticket of no record's name", "remote-ticket", List.of("../x", "1000", "a@EXAMPLE.ORG")),
            Arguments.of("a ticket for root", "remote-ticket", List.of("sf1", "0", "a@EXAMPLE.ORG")),
            Arguments.of("a ticket for no number", "remote-ticket", List.of("sf1", "1000x", "a@EXAMPLE.ORG")),
            Arguments.of("a principal without its realm", "remote-ticket", List.of("sf1", "1000", "archive")),
            Arguments.of("a principal of a small-letter realm", "remote-ticket", List.of("sf1", "1000",
                "archive@example.org")),
            Arguments.of("a principal with a space", "remote-ticket", List.of("sf1", "1000", "arc hive@EXAMPLE.ORG")),
            Arguments.of("a ticket before the machine's Kerberos settings", "remote-ticket", List.of("sf1",
                nologinNumber(), "archive@EXAMPLE.ORG")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedKerberosCalls")
    void everyOtherKerberosCallIsRefusedBeforeAnythingIsWritten(String shape, String arm, List<String> arguments) {
        Result result = run(arm, "a2V5dGFi\n", arguments);
        assertThat(result.exitCode()).as(shape + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as(shape + " says so").contains("hohenheim-helper: refused:");
        assertThat(this.folder.resolve("kerberos")).as(shape + ": nothing was written").doesNotExist();
    }

    /** A call of the wrong shape is the usage: an SMB folder without its account, an NFS one with one. */
    @Test
    void aMissingOrExtraAccountIsTheUsage() {
        assertThat(run(null, List.of("sf1", "read", "smb", "nas", "alia", "3", "-")).exitCode())
            .as("an SMB folder without its account").isEqualTo(USAGE);
        assertThat(run(null, List.of("sf1", "read", "nfs", "nas", "/a", "4", "-", "skerit")).exitCode())
            .as("an NFS folder with an account").isEqualTo(USAGE);
        assertThat(run(null, List.of("sf1", "unmount", "now")).exitCode()).as("an unmount with more").isEqualTo(USAGE);
    }

    /**
     * Valid calls pass every shape check: a read says nothing is mounted and the machine does not answer; an SMB
     * mount without a password on stdin is refused for that; a mount of each kind given what it needs reaches the
     * machine (or the missing mount program), never a mount.
     */
    @Test
    void validCallsAreHandedOnToTheMachine() {
        // 1. A read of a folder never mounted: its facts, nothing mounted, nothing answering on loopback.
        Result read = run(null, List.of("sf7", "read", "nfs", "127.0.0.1", "/volume1/alia", "4", "noatime,sec=sys"));
        assertThat(read.exitCode()).as("step 1: the read answers (" + read.stderr().trim() + ")").isZero();
        assertThat(read.stdout()).as("step 1: its facts").isEqualTo("mounted no\nanswers no\n");

        // 2. An SMB mount whose password is not on stdin is refused for that, before any file or mount is made.
        List<String> smb = List.of("sf8", "mount", "smb", "127.0.0.1", "alia/films", "3.1.1",
            "uid=1000,gid=1000,file_mode=0664,dir_mode=0775,noatime", "skerit");
        Result unsigned = run(null, smb);
        assertThat(unsigned.exitCode()).as("step 2: refused").isEqualTo(REFUSED);
        assertThat(unsigned.stderr()).as("step 2: for its password, or its missing program before it")
            .containsAnyOf("no password was given for skerit", "mount.cifs is missing");

        // 3. Given its password, it goes on to the machine, which does not answer on loopback; no credentials stay.
        Result signed = run("secret-1\n", smb);
        assertThat(signed.exitCode()).as("step 3: refused by the machine, not the shape").isEqualTo(REFUSED);
        assertThat(signed.stderr()).as("step 3: " + signed.stderr().trim())
            .containsAnyOf("127.0.0.1 does not answer on port 445", "mount.cifs is missing",
                "could not be made unwritable")
            .doesNotContain("secret-1");

        // 4. An NFS mount goes on to the machine the same way.
        Result nfs = run(null, List.of("sf9", "mount", "nfs", "127.0.0.1", "/volume1/alia", "4.2",
            "nconnect=4,rsize=1048576"));
        assertThat(nfs.exitCode()).as("step 4: refused by the machine, not the shape").isEqualTo(REFUSED);
        assertThat(nfs.stderr()).as("step 4: " + nfs.stderr().trim())
            .containsAnyOf("127.0.0.1 does not answer on port 2049", "mount.nfs is missing",
                "could not be made unwritable");
    }
    /**
     * (SFCb, review 2) One folder whose change hangs never holds another: with sf1's own lock held elsewhere, a read
     * of sf1 answers (a read takes no lock), a mount of sf2 goes on to its machine, and a mount or unmount of sf1 is
     * refused once the lock's wait ran out.
     */
    @Test
    void aFolderWhoseChangeHangsHoldsNoOtherFolder() throws IOException {
        Path locks = Files.createDirectories(this.folder.resolve("locks"));
        try (RunningProcess held = Subprocess.of("flock", locks.resolve("sf1.lock").toString(), "sleep", "30")
                .start()) {
            // 1. sf1's lock is held once flock holds it: until then an unmount of sf1 still goes through.
            boolean waited = false;
            for (int attempt = 0; attempt < 50 && !waited; attempt++) {
                waited = run(null, List.of("sf1", "unmount")).stderr()
                    .contains("another change of sf1 works on this machine now");
            }
            assertThat(waited).as("step 1: sf1 is held, and its unmount waits for it in words").isTrue();
            // 2. A read of sf1 takes no lock and answers.
            Result read = run(null, List.of("sf1", "read", "nfs", "127.0.0.1", "/volume1/alia", "4", "-"));
            assertThat(read.exitCode()).as("step 2: the read answers (" + read.stderr().trim() + ")").isZero();
            assertThat(read.stdout()).as("step 2: its facts").isEqualTo("mounted no\nanswers no\n");

            // 3. A mount of sf2 is not held by sf1: it reaches its machine (or the missing mount program).
            Result other = run(null, List.of("sf2", "mount", "nfs", "127.0.0.1", "/volume1/films", "4", "-"));
            assertThat(other.stderr()).as("step 3: " + other.stderr().trim())
                .containsAnyOf("127.0.0.1 does not answer on port 2049", "mount.nfs is missing",
                    "could not be made unwritable")
                .doesNotContain("another change");

            // 4. A mount of sf1 is refused in words once its wait ran out.
            Result same = run(null, List.of("sf1", "mount", "nfs", "127.0.0.1", "/volume1/alia", "4", "-"));
            assertThat(same.exitCode()).as("step 4: refused").isEqualTo(REFUSED);
            assertThat(same.stderr()).as("step 4: by its own lock")
                .contains("another change of sf1 works on this machine now; nothing was done");
        }
    }

    /**
     * (SFCc) A machine by name at an address has a line in the helper's own block of the machine's name list: a line
     * of the machine's own giving that name another address, or another folder's that does, is refused before anything
     * is mounted; an unmount takes its folder's line away, and the block with its last, every other line kept as it was.
     */
    @Test
    void aNameAtAnAddressIsTheHelpersOwnLine() throws IOException {
        Path hosts = this.folder.resolve("hosts");
        String own = "127.0.0.1 localhost\n10.0.0.9 nas.example nas\n";
        Files.writeString(hosts, own);

        // 1. The machine's own line gives nas.example another address: refused, nothing mounted, the list as it was.
        Result foreign = run(null, List.of("sf1", "mount", "nfs", "nas.example", "/volume1/alia", "4.1",
            "sec=sys,addr=10.0.0.3"));
        assertThat(foreign.exitCode()).as("step 1: refused (" + foreign.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(foreign.stderr()).as("step 1: naming the line")
            .contains("this machine names nas.example 10.0.0.9 already, not 10.0.0.3; nothing was mounted");
        assertThat(hosts).as("step 1: the list as it was").hasContent(own);
        assertThat(this.folder.resolve("remote")).as("step 1: no mount point was made").doesNotExist();

        // 2. Another folder's line gives other.example another address: refused naming that folder.
        String begin = this.hostsBlock.get(0) + "\n";
        String end = this.hostsBlock.get(1) + "\n";
        String base = "127.0.0.1 localhost\n";
        Files.writeString(hosts, base + begin + "10.0.0.3 nas.example # sf1\n10.0.0.4 other.example # sf2\n" + end);
        Result other = run(null, List.of("sf3", "mount", "nfs", "other.example", "/volume1/films", "4.2",
            "addr=10.0.0.5"));
        assertThat(other.exitCode()).as("step 2: refused (" + other.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(other.stderr()).as("step 2: naming the folder")
            .contains("shared folder sf2 gives other.example address 10.0.0.4, not 10.0.0.5");

        // 3. sf1's unmount takes its line away and keeps sf2's; 4. sf2's takes the block with its last line.
        assertThat(run(null, List.of("sf1", "unmount")).exitCode()).as("step 3: unmounted").isZero();
        assertThat(hosts).as("step 3: sf1's line gone")
            .hasContent(base + begin + "10.0.0.4 other.example # sf2\n" + end);
        assertThat(run(null, List.of("sf2", "unmount")).exitCode()).as("step 4: unmounted").isZero();
        assertThat(hosts).as("step 4: THE ASSERTION, the list as the machine had it").hasContent(base);

        // 5. (Review 2, 3, 9) Markers are read trimmed of spaces and carriage returns; a block the helper cannot read as
        //    its own refuses the unmount's change in words, leaving the list and no file beside it; the list keeps its
        //    mode through a change.
        Files.writeString(hosts, base + this.hostsBlock.get(0) + " \r\n10.0.0.3 nas.example # sf1\r\n"
            + this.hostsBlock.get(1) + "\r\n");
        Files.setPosixFilePermissions(hosts, PosixFilePermissions.fromString("rw-r-----"));
        assertThat(run(null, List.of("sf1", "unmount")).exitCode()).as("step 5: unmounted").isZero();
        assertThat(hosts).as("step 5: the block read through its carriage returns, gone").hasContent(base);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(hosts))).as("step 5: its mode kept")
            .isEqualTo("rw-r-----");
        String broken = base + this.hostsBlock.get(0) + "\n10.0.0.3 nas.example # sf1\n";
        Files.writeString(hosts, broken);
        Result unended = run(null, List.of("sf1", "unmount"));
        assertThat(unended.exitCode()).as("step 5: refused (" + unended.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(unended.stderr()).as("step 5: in words").contains("has no end").contains("its line stays");
        assertThat(hosts).as("step 5: the list as it was").hasContent(broken);
        try (Stream<Path> beside = Files.list(this.folder)) {
            assertThat(beside.map(path -> path.getFileName().toString()))
                .as("step 5: no file left beside it").noneMatch(file -> file.startsWith("hosts.hohenheim."));
        }
    }

    /** @return per refused secret: what it is, its arm, what comes on stdin and its arguments */
    static Stream<Arguments> refusedSecrets() {
        String longKeytab = "A".repeat(RemoteFolders.KEYTAB_MAX + 1) + "\n";
        return Stream.of(
            Arguments.of("a password past 512 characters", "remote-mount", "p".repeat(513) + "\n",
                List.of("sf8", "mount", "smb", "127.0.0.1", "alia", "3", "-", "skerit"),
                "is longer than 512 characters"),
            Arguments.of("a password holding a line break", "remote-mount", "pass\nword\n",
                List.of("sf8", "mount", "smb", "127.0.0.1", "alia", "3", "-", "skerit"), "holds a line break"),
            Arguments.of("a server keytab past 64 KiB", "remote-kerberos", longKeytab,
                List.of("set", "EXAMPLE.ORG", "example.org", "kdc.example.org"), "the keytab is longer than"),
            Arguments.of("a folder keytab past 64 KiB", "remote-ticket", longKeytab,
                List.of("sf1", nologinNumber(), "archive@EXAMPLE.ORG"), "the keytab is longer than"));
    }

    /** (SFCb, review 8) A password or keytab the controller would not hand over is refused, never cut. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedSecrets")
    void aSecretPastItsBoundIsRefusedNeverCut(String shape, String arm, String input, List<String> arguments,
                                              String words) {
        Result result = run(arm, input, arguments);
        assertThat(result.exitCode()).as(shape + " is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as(shape + " says so").contains(words);
        assertThat(this.folder.resolve("remote")).as(shape + ": no mount point was made").doesNotExist();
        assertThat(this.folder.resolve("kerberos")).as(shape + ": nothing was written").doesNotExist();
    }

    /** (SFCb, review 8) Options are split with globbing off: a file of the working folder never stands in for one. */
    @Test
    void anOptionIsNeverAFileName() throws IOException {
        Path working = Files.createDirectories(this.folder.resolve("working"));
        Files.writeString(working.resolve("noatime"), "");
        Result result = runIn(working, "remote-mount", null, List.of("sf7", "read", "nfs", "127.0.0.1", "/a", "4",
            "[n]oatime"));
        assertThat(result.exitCode()).as("the pattern is refused (" + result.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(result.stderr()).as("as itself").contains("'[n]oatime' is not an option");
    }

    /**
     * (SFCb, review 5) A ticket for a number this machine's passwd gives a user who logs in is refused unless the
     * call says host-user; a number whose shell is nologin goes on.
     */
    @Test
    void aLoginUsersNumberGetsNoTicketWithoutHostUser() throws IOException {
        String login = loginNumber();
        Result refused = run("remote-ticket", "a2V5dGFi\n", List.of("sf1", login, "archive@EXAMPLE.ORG"));
        assertThat(refused.exitCode()).as("step 1: refused (" + refused.stderr().trim() + ")").isEqualTo(REFUSED);
        assertThat(refused.stderr()).as("step 1: naming the login user").contains("who logs in on this machine")
            .contains("host_user_tickets");
        Result allowed = run("remote-ticket", "a2V5dGFi\n", List.of("sf1", login, "archive@EXAMPLE.ORG", "host-user"));
        assertThat(allowed.stderr()).as("step 2: with host-user it goes on to the machine's Kerberos")
            .contains("this machine has no Kerberos settings");
        Result service = run("remote-ticket", "a2V5dGFi\n", List.of("sf1", nologinNumber(), "archive@EXAMPLE.ORG"));
        assertThat(service.stderr()).as("step 3: a nologin number goes on too")
            .contains("this machine has no Kerberos settings");
    }

    /** @return the number of a user of this machine who logs in (a shell other than nologin or false) */
    private static String loginNumber() throws IOException {
        return passwdNumber(true);
    }

    /** @return the number of a user of this machine whose shell is nologin or false, other than root */
    private static String nologinNumber() {
        try {
            return passwdNumber(false);
        } catch (IOException unread) {
            throw new IllegalStateException(unread);
        }
    }

    private static String passwdNumber(boolean logsIn) throws IOException {
        for (String line : Files.readAllLines(Path.of("/etc/passwd"))) {
            String[] fields = line.split(":", -1);
            if (fields.length < 7 || fields[2].equals("0")) {
                continue;
            }
            boolean nologin = fields[6].endsWith("/nologin") || fields[6].endsWith("/false");
            if (nologin != logsIn) {
                return fields[2];
            }
        }
        throw new IllegalStateException("this machine's passwd has no " + (logsIn ? "login" : "nologin") + " user");
    }

    private record Result(int exitCode, String stdout, String stderr) {
    }

    private Result run(String input, List<String> arguments) {
        return run("remote-mount", input, arguments);
    }

    private Result run(String arm, String input, List<String> arguments) {
        return runIn(null, arm, input, arguments);
    }

    /** @param working the folder the helper runs in, null for the test's own */
    private Result runIn(Path working, String arm, String input, List<String> arguments) {
        List<String> argv = new ArrayList<>(List.of("unshare", "--user", "--map-root-user", "--pid", "--fork",
            "--mount", "--mount-proc"));
        if (working != null) {
            argv.addAll(List.of("env", "-C", working.toString()));
        }
        argv.addAll(List.of("bash", this.helper.toString(), arm));
        argv.addAll(arguments);
        NftRunner.Result result = NftRunner.Result.of(argv, input, 20);
        return new Result(result.exitCode(), result.stdout(), result.stderr());
    }
}
