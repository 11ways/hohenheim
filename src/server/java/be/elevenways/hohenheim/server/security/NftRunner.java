package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.ServerPrograms;
import be.elevenways.hohenheim.server.host.SshMasters;
import be.elevenways.protoblast.server.process.ProcessOutcome;
import be.elevenways.protoblast.server.process.Subprocess;
import be.elevenways.protoblast.server.process.Termination;
import be.elevenways.zenit.common.orm.datasource.Row;
import java.nio.charset.StandardCharsets;
import java.io.InterruptedIOException;
import java.io.IOException;
import java.time.Duration;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * THE {@code nft} invocation seam of the application: one interface, one production
 * implementation, two policy owners on top of it ({@link NftService} for IP bans,
 * {@link WorkloadNetworkPolicy} for per-workload network policy).
 *
 * AIDEV-NOTE: stdout is CAPTURED, not discarded, because a policy that only knows the
 * exit code cannot verify anything -- {@link WorkloadNetworkPolicy} reads its chains back
 * out of the kernel and parses them, and "nft exited 0" and "the rule is in the kernel"
 * are independent facts on a host where another tool flushes tables. Stdin exists so a
 * whole ruleset can be applied through {@code nft -f -} as ONE transaction; issuing
 * flush-then-add as separate commands leaves a window in which a running workload has no
 * policy at all.
 *
 * AIDEV-NOTE: this interface says nothing about failure handling on purpose. Its two
 * consumers disagree deliberately and that disagreement is the point: NftService logs and
 * continues (a dev machine without sudo must still run), WorkloadNetworkPolicy throws and
 * refuses the deploy. Do not "unify" them.
 */
public interface NftRunner {

    /**
     * @param nftArgs argv AFTER the {@code nft} prefix
     * @param stdin   ruleset text for {@code nft -f -}, or null when the command carries
     *                everything in argv
     */
    @NonNull Result run(@NonNull List<String> nftArgs, @Nullable String stdin);

    /**
     * Which kernel this runner programs; two runners with the same answer mutate the same
     * nftables tables, which is what {@link NftChains} serializes on.
     */
    default @NonNull String kernel() {
        return "local";
    }

    /** Longer budget for the ssh lane: connection setup rides the same clock. */
    long SSH_TIMEOUT_SECONDS = 15;

    /**
     * Cap on each captured nft stream; a listed ban set is the largest thing nft prints.
     *
     * AIDEV-NOTE: generous on purpose. A policy owner PARSES the listed chains, and a
     * silently truncated listing would read as rules that are not in the kernel.
     */
    int OUTPUT_CAP_CHARS = 64 * 1024 * 1024;

    /**
     * THE runner for one inventoried host: local sudo, or the same sudo command over the
     * pinned+identified ssh lane for an SSH-mode host.
     *
     * AIDEV-NOTE: nft rules only isolate anything when they land in the kernel of the
     * host the WORKLOAD runs on. Building a policy applier around a plain {@code Sudo}
     * for a remote server applies and "verifies" the rules on the CONTROLLER's kernel
     * while the remote workload starts wide open -- that exact silent-success defect
     * shipped once, which is why this factory exists and why per-server callers must
     * never construct {@link Sudo} directly.
     */
    static @NonNull NftRunner forHost(@NonNull Row server) {
        // The ssh LANE, not the docker transport mode: an Incus host reached over https
        // is MODE local by construction (incus_url is its transport) and still runs its
        // workloads on a machine whose kernel we must be able to read.
        if (HostModel.hasSshLane(server)) {
            String kernel = "server:" + server.get(HostModel.ID);
            return new NftRunner() {
                @Override
                public @NonNull Result run(@NonNull List<String> args, @Nullable String stdin) {
                    HelperCall call = HelperCall.of(args, stdin);
                    StringBuilder legacy = new StringBuilder("sudo -n -- " + ServerPrograms.NFT.command());
                    for (String arg : args) {
                        legacy.append(' ').append(HostShell.quote(arg));
                    }
                    // ONE remote argument: ssh hands it to the remote shell as written.
                    String remote = PrivilegedHelper.snippet(call.verb(), call.minimum(), legacy.toString(),
                        call.args().toArray(String[]::new));
                    // A short call that hands a ruleset of at most SshMasters.SHARED_STDIN_MAX shares the host's ssh
                    // connection (SshMasters.shares): the helper's nft verbs answer within SSH_TIMEOUT_SECONDS or fail.
                    return Result.of(HostKeys.sshArgv(server, List.of(remote), Duration.ofSeconds(SSH_TIMEOUT_SECONDS),
                            call.stdin() == null ? 0 : call.stdin().getBytes(StandardCharsets.UTF_8).length),
                        call.stdin(), SSH_TIMEOUT_SECONDS);
                }

                @Override
                public @NonNull String kernel() {
                    return kernel;
                }
            };
        }
        return new Sudo();
    }

    /**
     * One nft invocation as the privileged helper takes it: a ruleset on stdin for
     * {@code nft-apply}, or the listed object for {@code nft-list}.
     *
     * AIDEV-NOTE: an argv command ({@code add element inet t s { ... }}) becomes ONE stdin
     * line joined by spaces, which is exactly what nft itself does with its argv before it
     * parses it, so the command means the same; the helper then judges every command in one
     * grammar instead of two.
     *
     * @param stdin the ruleset {@code nft -f -} reads, only with that argv
     */
    record HelperCall(PrivilegedHelper.@NonNull Verb verb, @NonNull List<String> args,
                      @Nullable String stdin) {

        static @NonNull HelperCall of(@NonNull List<String> nftArgs, @Nullable String stdin) {
            if (nftArgs.equals(List.of("-f", "-"))) {
                return new HelperCall(PrivilegedHelper.Verb.NFT_APPLY, List.of(),
                    stdin == null ? "" : stdin);
            }
            if (stdin != null) {
                throw new IllegalArgumentException("stdin is read only by 'nft -f -', not by "
                    + String.join(" ", nftArgs));
            }
            if (!nftArgs.isEmpty() && nftArgs.getFirst().equals("list")) {
                return new HelperCall(PrivilegedHelper.Verb.NFT_LIST,
                    List.copyOf(nftArgs.subList(1, nftArgs.size())), null);
            }
            return new HelperCall(PrivilegedHelper.Verb.NFT_APPLY, List.of(),
                String.join(" ", nftArgs) + '\n');
        }

        /**
         * @return the helper version the call needs: {@link PrivilegedHelper#BRIDGE_TABLES} for one naming a bridge
         *         table of Hohenheim's own (Incus's bridge table was listed before), else the verb's own
         */
        int minimum() {
            boolean bridge;
            if (this.verb == PrivilegedHelper.Verb.NFT_LIST) {
                bridge = this.args.size() >= 3 && "bridge".equals(this.args.get(1))
                    && !"incus".equals(this.args.get(2));
            } else {
                bridge = false;
                for (String line : Objects.requireNonNullElse(this.stdin, "").split("\n")) {
                    String[] words = line.trim().split("\\s+");
                    bridge |= words.length >= 3 && "bridge".equals(words[2]);
                }
            }
            return bridge ? Math.max(this.verb.since(), PrivilegedHelper.BRIDGE_TABLES) : this.verb.since();
        }
    }

    record Result(int exitCode, @NonNull String stdout, @NonNull String stderr) {

        /**
         * Run {@code argv} through a {@link Subprocess} and answer in this seam's shape: a
         * timeout, a start failure or an interruption is exit -1 with the reason as stderr.
         */
        public static @NonNull Result of(@NonNull List<String> argv, @Nullable String stdin,
                                         long timeoutSeconds) {
            Subprocess nft = Subprocess.of(argv)
                .collectStdout(OUTPUT_CAP_CHARS)
                .stderrLimit(OUTPUT_CAP_CHARS)
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .stopGrace(Duration.ZERO);
            if (stdin != null) {
                nft.stdin(stdin.getBytes(StandardCharsets.UTF_8));
            }
            ProcessOutcome run;
            try {
                run = nft.runChecked();
            } catch (InterruptedIOException interrupted) {
                return new Result(-1, "", "interrupted");
            } catch (IOException notRun) {
                return new Result(-1, "", String.valueOf(notRun.getMessage()));
            }
            String stdout = run.stdout().text();
            String stderr = run.stderr().text();
            if (run.termination() == Termination.TIMED_OUT) {
                // A shared call's master is judged: one that answers nothing is ended (SshMasters.timedOut).
                SshMasters.timedOut(argv);
                return new Result(-1, stdout, "timed out after " + timeoutSeconds + "s"
                    + (stderr.isBlank() ? "" : ": " + stderr.trim()));
            }
            return new Result(run.exitCode(), stdout, stderr);
        }

        public boolean ok() {
            return exitCode == 0;
        }

        /** The failure text a thrown contract reports: stderr, or stdout when nft was quiet. */
        public @NonNull String failureText() {
            String text = stderr.trim();
            return text.isEmpty() ? stdout.trim() : text;
        }
    }

    /**
     * Executes nft as root through the privileged helper's nft verbs, or through the legacy
     * {@code sudo -n -- nft <args>} grant on a host whose helper does not answer them yet. This
     * is the ONE root-command seam of nftables; site processes keep going through SystemUsers
     * (which refuses root by design and must stay that way).
     */
    final class Sudo implements NftRunner {

        private static final long COMMAND_TIMEOUT_SECONDS = 10;

        @Override
        public @NonNull Result run(@NonNull List<String> nftArgs, @Nullable String stdin) {
            HelperCall call = HelperCall.of(nftArgs, stdin);
            return switch (PrivilegedHelper.localLane(call.verb(), call.minimum())) {
                case HELPER -> Result.of(PrivilegedHelper.argv(call.verb(), call.args().toArray(String[]::new)),
                    call.stdin(), COMMAND_TIMEOUT_SECONDS);
                // Refused in words before anything runs, as the ssh lane's snippet refuses it: the installer revoked
                // the legacy grant when it installed the helper.
                case TOO_OLD -> new Result(1, "", PrivilegedHelper.TOO_OLD);
                case LEGACY -> {
                    List<String> argv = new ArrayList<>(List.of("/usr/bin/sudo", "-n", "--",
                        ServerPrograms.NFT.command()));
                    argv.addAll(nftArgs);
                    yield Result.of(argv, stdin, COMMAND_TIMEOUT_SECONDS);
                }
            };
        }
    }
}
