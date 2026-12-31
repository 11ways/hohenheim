package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.host.SshRecording.Standing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HexFormat;

/**
 * The kernel's audit records of SSH sign-ins as a Debian 13 wrote them, and a recorder of this process reading them.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KernelRecords {

    private final Path file;
    private final SshRecorder recorder;
    private int serial = 100;
    private Instant clock;

    /** @param folder where the recorder's files stand, the first of them made at the first write */
    public KernelRecords(Path folder, Instant from) {
        this(folder, from, new SshRecorder(folder, (session, seen) -> null));
    }

    KernelRecords(Path folder, Instant from, SshRecorder recorder) {
        this.file = folder.resolve("000000001000-000000");
        this.recorder = recorder;
        this.clock = from;
    }

    /** Says how the recording of this process stands, as its minute does. */
    public static void stands(Standing standing) {
        SshRecords.INSTANCE.stands(standing);
    }

    /** Somebody signs in by a key, as sshd's log says it and then the kernel. */
    public void signIn(long session, String account, String ip) {
        long process = 10_000 + session;
        SshRecords.INSTANCE.signedIn(new SshAuthLine.SignIn(new SshAuthLine.Connection(ip, "4000"), account,
            "SHA256:Qm3xT0bV0000000000000000000000000000000000", process), this.clock, "", null, false);
        this.write(this.login(session, process), this.sshd("USER_START", session, process, account, ip));
        this.follow();
    }

    /** Writes what the kernel said. */
    public void write(String... records) {
        try {
            Files.writeString(this.file, String.join("", records), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    /** Reads until nothing is left, and once more as long as an open record is waited for. */
    public void follow() {
        try {
            for (int quiet = 0; quiet < 4;) {
                quiet = this.recorder.readOnce() ? 0 : quiet + 1;
            }
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    private String stamp() {
        this.clock = this.clock.plusMillis(40);
        return "msg=audit(" + this.clock.getEpochSecond() + "." + String.format("%03d", this.clock.toEpochMilli() % 1000) + ":" + ++this.serial + "): ";
    }

    public String login(long session, long process) {
        return "type=LOGIN " + this.stamp() + "pid=" + process + " uid=0 subj=unconfined old-auid=4294967295 auid=0 tty=(none) "
            + "old-ses=4294967295 ses=" + session + " res=1\n";
    }

    public String sshd(String type, long session, long process, String account, String ip) {
        return "type=" + type + " " + this.stamp() + "pid=" + process + " uid=0 auid=0 ses=" + session + " subj=unconfined "
            + "msg='op=PAM:session_open grantors=pam_selinux,pam_env acct=\"" + account + "\" exe=\"/usr/lib/openssh/sshd-session\" "
            + "hostname=" + ip + " addr=" + ip + " terminal=ssh res=success'\n";
    }

    public String cron(long session, long process) {
        return "type=USER_START " + this.stamp() + "pid=" + process + " uid=0 auid=0 ses=" + session + " subj=unconfined "
            + "msg='op=PAM:session_open grantors=pam_env acct=\"root\" exe=\"/usr/sbin/cron\" hostname=? addr=? terminal=cron res=success'\n";
    }

    private String call(String stamp, long session, String key) {
        return "type=SYSCALL " + stamp + "arch=c000003e syscall=59 success=yes exit=0 a0=5594 a1=5594 a2=5594 a3=0 items=3 "
            + "ppid=17995 pid=21999 auid=0 uid=0 gid=0 euid=0 suid=0 fsuid=0 egid=0 sgid=0 fsgid=0 tty=(none) ses=" + session
            + " comm=\"x\" exe=\"/usr/bin/x\" subj=unconfined key=\"" + key + "\"\n";
    }

    public String run(long session, String... arguments) {
        String stamp = this.stamp();
        StringBuilder said = new StringBuilder("type=EXECVE " + stamp + "argc=" + arguments.length);
        for (int i = 0; i < arguments.length; i++) {
            // The kernel writes a word with a space or a quote in it as the digits of its bytes.
            boolean plain = arguments[i].chars().allMatch(each -> each > 0x20 && each < 0x7f && each != '"');
            said.append(" a").append(i).append('=').append(plain ? "\"" + arguments[i] + "\"" : HexFormat.of()
                .withUpperCase().formatHex(arguments[i].getBytes(StandardCharsets.UTF_8)));
        }
        return this.call(stamp, session, "hohenheim-run") + said + "\ntype=EOE " + stamp + "\n";
    }

    public String changed(long session, String from, String name, String key) {
        String stamp = this.stamp();
        return this.call(stamp, session, key) + "type=CWD " + stamp + "cwd=\"" + from + "\"\n"
            + "type=PATH " + stamp + "item=0 name=\"/etc\" inode=74 dev=08:02 mode=040755 nametype=PARENT cap_fp=0\n"
            + "type=PATH " + stamp + "item=1 name=\"" + name + "\" inode=75 dev=08:02 mode=0100644 nametype=CREATE cap_fp=0\n"
            + "type=EOE " + stamp + "\n";
    }
}
