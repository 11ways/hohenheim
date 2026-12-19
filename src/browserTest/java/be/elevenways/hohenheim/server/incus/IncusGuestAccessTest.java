package be.elevenways.hohenheim.server.incus;

import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.ResourceLimits;
import be.elevenways.hohenheim.server.runtime.ConsoleStream;
import be.elevenways.hohenheim.server.runtime.Egress;
import be.elevenways.hohenheim.server.runtime.GuestUnreachable;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusWorkloadType;
import be.elevenways.hohenheim.server.runtime.InstanceSpec;
import be.elevenways.hohenheim.server.runtime.PtySupport;
import be.elevenways.hohenheim.server.util.Http11;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_CLOSE;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_OPENDIR;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_READ;
import static org.apache.sshd.sftp.common.SftpConstants.SSH_FXP_READDIR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * The shell and file lanes of an Incus guest against an in-memory daemon ({@link FakeGuestDaemon}), for what a real
 * daemon cannot be made to do on demand: a folder that never ends, an sftp server that answers no bytes, refuses its
 * own close or never answers a room question, and a virtual machine whose agent fails the shell only after it was
 * believed started.
 * {@code IncusGuestAccessLiveTest} is the same lanes on a real daemon.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class IncusGuestAccessTest {

    private static final String HANDLE = "hohenheim-instance-7";

    /**
     * A tree read of a guest's "/" is walked as it is read and bounded as the Docker lane's tar is: a folder that
     * never ends is refused once the tree outgrows its bound as a tar stream, having listed only what was read.
     */
    @Test
    void aTreeReadOfAnEndlessFolderIsRefusedAtItsBoundNeverListedWhole() {
        FakeGuestDaemon daemon = new FakeGuestDaemon();
        IncusInstanceRuntime runtime = new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN,
            IncusWorkloadType.CONTAINER);
        int bound = 1_000;
        AtomicInteger read = new AtomicInteger();

        // 1. A bound of 1000 tar entries of an empty file: the root folder and 999 files fit, the 1000th file does not.
        Throwable refused = catchThrowable(() -> runtime.readTree(HANDLE, FakeGuestDaemon.ENDLESS,
            bound * Tar.entryBytes(0), tree -> {
                while (tree.next() != null) {
                    read.incrementAndGet();
                }
                return null;
            }));
        assertThat(refused).as("step 1: the refusal the file service words as files_too_large")
            .isInstanceOf(Http11.BodyCapExceededException.class);
        assertThat(read.get()).as("step 1: the entries handed to the reader before it").isEqualTo(bound);

        // 2. The folder was listed only as far as the reader read it: ten answers of a hundred, never the next.
        assertThat(daemon.sftpRequests(SSH_FXP_READDIR)).as("step 2: the listing asked")
            .isEqualTo(bound / FakeGuestDaemon.BATCH);

        // 3. Its directory handle was closed with the walk.
        assertThat(daemon.sftpRequests(SSH_FXP_CLOSE)).as("step 3: every opened folder closed")
            .isEqualTo(daemon.sftpRequests(SSH_FXP_OPENDIR)).isEqualTo(1);
    }

    /**
     * A session's failures are the ones its caller reads: a refused listing is not hidden by the refused close after
     * it, and a server answering a READ with no bytes forever is a refusal at the request deadline, never a spin.
     */
    @Test
    void anSftpSessionThrowsTheFailureThatHappenedAndEndsAnEmptyReadAtItsDeadline() throws Exception {
        FakeGuestDaemon daemon = new FakeGuestDaemon();
        try (IncusSftp sftp = IncusSftp.open(new IncusClient(daemon), HANDLE, 300)) {
            // 1. The listing is refused, then its close is too: the listing's refusal is thrown, the close's on it.
            Throwable listed = catchThrowable(() -> sftp.list(FakeGuestDaemon.LOCKED, 10));
            assertThat(listed).as("step 1: the listing's refusal").isInstanceOf(IncusSftp.Refused.class)
                .hasMessageContaining("permission denied");
            assertThat(listed.getSuppressed()).as("step 1: the close's refusal, suppressed onto it").hasSize(1);
            assertThat(listed.getSuppressed()[0]).hasMessageContaining("the handle would not close");

            // 2. A file whose every READ answers no bytes ends in a refusal at the deadline, after asking again.
            try (InputStream in = sftp.openRead("/etc/hostname")) {
                Throwable empty = catchThrowable(in::read);
                assertThat(empty).as("step 2: the empty answers' refusal").isInstanceOf(IOException.class)
                    .hasMessageContaining("with no bytes for 300ms");
            }
            assertThat(daemon.sftpRequests(SSH_FXP_READ)).as("step 2: asked again, not once").isGreaterThan(1);
        }
    }

    /**
     * A virtual machine whose agent fails the shell's exec only after the start settled: the shell opened, its
     * terminal ends, and the session's end names the guest's own refusal; a failure that merely mentions an agent
     * stays the plain failure it is.
     */
    @Test
    void aShellWhoseAgentFailsAfterTheSettleEndsInTheGuestsRefusal() throws Exception {
        FakeGuestDaemon daemon = new FakeGuestDaemon();
        IncusInstanceRuntime runtime = new IncusInstanceRuntime(new IncusClient(daemon), Egress.OPEN,
            IncusWorkloadType.VIRTUAL_MACHINE);
        InstanceSpec spec = InstanceSpec.builder(HANDLE, "none", ResourceLimits.none(), ContainerHardening.STRICT,
            Map.of()).build();

        // 1. The shell opens and, at the settle, its operation still runs: it is believed started.
        PtySupport.PtySession shell = runtime.openPty(spec, List.of("/bin/sh"), 80, 24);
        assertThat(shell.failedToStart()).as("step 1: started at the settle").isFalse();

        // 2. The agent then fails the operation, and the daemon closes the terminal: the stream ends.
        daemon.fail(daemon.newestOperation(), "VM agent isn't currently running");
        assertThat(shell.stream().next()).as("step 2: the terminal ended").isNull();
        assertThat(shell.stream().termination()).as("step 2: in order").isEqualTo(ConsoleStream.Termination.ENDED);

        // 3. The session's end is the guest's refusal, in the words every lane into a guest says it in.
        Throwable failure = shell.failure();
        assertThat(failure).as("step 3: the agent's refusal").isInstanceOfSatisfying(GuestUnreachable.class,
            unreachable -> assertThat(unreachable.reason()).isEqualTo(GuestUnreachable.Reason.AGENT_SILENT));
        assertThat(keyOf(GuestUnreachable.refusalOf(failure))).as("step 3: what the person reads")
            .isEqualTo("guest_agent_silent");
        shell.close();

        // 4. A shell failing in words that merely mention an agent is the plain failure, never the guest's refusal.
        PtySupport.PtySession other = runtime.openPty(spec, List.of("/bin/sh"), 80, 24);
        daemon.fail(daemon.newestOperation(), "exec: the build agent of the image crashed");
        assertThat(other.stream().next()).as("step 4: the terminal ended").isNull();
        Throwable plain = other.failure();
        assertThat(plain).as("step 4: a plain failure").isNotInstanceOf(GuestUnreachable.class)
            .hasMessageContaining("the build agent of the image crashed");
        assertThat((Object) GuestUnreachable.refusalOf(plain)).as("step 4: no guest refusal to read").isNull();
        other.close();
    }

    /**
     * A room question the guest never answers is an unread room, never a failure: it is asked on a session of its
     * own, so only that session is closed at its bound, and a write's session goes on to land its file whole.
     */
    @Test
    void aRoomQuestionNeverAnsweredIsAnUnreadRoomAndLeavesTheWritesSessionWhole() throws Exception {
        FakeGuestDaemon daemon = new FakeGuestDaemon();
        IncusClient incus = new IncusClient(daemon);

        // 1. An answered room question reads the guest's free room.
        assertThat(IncusSftp.roomAt(incus, HANDLE, "/srv", 300)).as("step 1: the room read")
            .isEqualTo(FakeGuestDaemon.ROOM_BYTES);

        daemon.roomSilent = true;
        try (IncusSftp write = IncusSftp.open(incus, HANDLE, 300)) {
            // 2. Left unanswered, the question ends at its bound as the unread room.
            assertThat(IncusSftp.roomAt(incus, HANDLE, "/srv", 300)).as("step 2: the room unread").isNull();

            // 3. Each question had a session of its own beside the write's: three sessions in all.
            assertThat(daemon.requests.stream().filter(request -> request.startsWith("UPGRADE ")).count())
                .as("step 3: the sessions opened").isEqualTo(3);

            // 4. The write's session still writes its part whole and renames it over the target.
            byte[] body = new byte[3 * IncusSftp.CHUNK + 7];
            for (int i = 0; i < body.length; i++) {
                body[i] = (byte) i;
            }
            assertThat(write.write("/srv/.a.part", new ByteArrayInputStream(body), null))
                .as("step 4: the bytes written").isEqualTo(body.length);
            assertThat(write.lstat("/srv/.a.part").size()).as("step 4: the part's length").isEqualTo(body.length);
            write.posixRename("/srv/.a.part", "/srv/a");
            assertThat(daemon.files).as("step 4: the file landed whole, the part gone").containsOnlyKeys("/srv/a");
            assertThat(daemon.files.get("/srv/a")).as("step 4: its bytes").isEqualTo(body);
        }
    }

    private static String keyOf(Violations violations) {
        return violations == null || violations.all().isEmpty() ? "" : violations.all().getFirst().message().key();
    }
}
