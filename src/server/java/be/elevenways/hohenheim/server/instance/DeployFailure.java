package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.database.EngineConnections;
import be.elevenways.hohenheim.server.docker.ContainerHardening;
import be.elevenways.hohenheim.server.docker.DockerClient;
import be.elevenways.hohenheim.server.docker.OwnerLabels;
import be.elevenways.hohenheim.server.host.IncusStores;
import be.elevenways.hohenheim.server.incus.IncusLanParent;
import be.elevenways.hohenheim.server.runtime.DockerInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.hohenheim.server.runtime.IncusMachineImport;
import be.elevenways.hohenheim.server.runtime.NetworkSubnets;
import be.elevenways.hohenheim.server.security.IsolationUnenforceable;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.async.AsyncFailures;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.RefusalReports;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationCall;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Why a deploy of a workload failed, in words a person can act on: THE vocabulary every deploy surface answers a
 * failure with (its run, the panel, history, the API), as the reason of {@code instance_deploy_failed}, never the
 * failure's own text.
 *
 * AIDEV-NOTE: a member is recognised by the TYPE Hohenheim raised the failure as wherever Hohenheim raises it (the
 * hardening policy, an image the daemon will not give, a host range with no free network block, a host that cannot
 * enforce isolation, a daemon that never answered), and by the daemon's own words only where Docker answers nothing
 * but text (a taken port, its own address pools, a host out of memory). Anything else is {@link #UNKNOWN}, which
 * says so and where the server log has it: an exception's message is diagnostics, never copy. Found 2026-11-25 on
 * Starfleet, where a hardening refusal left the run reading only "This did not finish because of an error".
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public enum DeployFailure {

    /** A capability the workload itself declares is not on the allow-list; before HARDENING_REFUSED, which it is too. */
    CAPABILITY_REFUSED("deploy_failed_capability", failure -> failure instanceof ContainerHardening.CapabilityRefused),

    /** The container safety rules refused the container's settings: a Hohenheim defect, never the app's. */
    HARDENING_REFUSED("deploy_failed_hardening", failure -> failure instanceof ContainerHardening.Refused),

    /** The daemon answered that the image cannot be had: no such repository or tag, no access, a failed pull. */
    IMAGE_UNAVAILABLE("deploy_failed_image", failure -> failure instanceof DockerClient.ImageUnavailableException),

    /** The host cannot enforce the workload's own network policy. */
    ISOLATION_UNENFORCEABLE("deploy_failed_isolation", failure -> failure instanceof IsolationUnenforceable),

    /** A port the workload publishes is bound on its host by something else. */
    PORT_TAKEN("deploy_failed_port_taken", daemonSaid("port is already allocated", "address already in use")),

    /** The host has no free private network for the workload. */
    NETWORKS_EXHAUSTED("deploy_failed_networks", daemonSaid("all predefined address pools have been fully subnetted",
        "could not find an available, non-overlapping").or(failure -> failure instanceof
            NetworkSubnets.NoFreeNetworkException)),

    /** The host could not give the workload the memory it starts with. */
    HOST_OUT_OF_MEMORY("deploy_failed_memory", daemonSaid("cannot allocate memory")),

    /** The host's daemon never answered. */
    DAEMON_UNREACHABLE("deploy_failed_unreachable", failure -> failure instanceof SocketException
        || failure instanceof SocketTimeoutException || failure instanceof UnknownHostException),

    /**
     * The container stopped as it started because the kernel killed it for lack of memory, whatever exit code its
     * entrypoint made of that; read from the daemon's own state, for every kind of workload ({@link #reasonOf}).
     */
    KILLED_FOR_MEMORY("deploy_failed_killed_for_memory", failure -> failure instanceof
        DockerClient.ContainerExitedException exited && exited.killedForMemory()),

    /** The container stopped as it started: its exit code and its last lines say why ({@link #reasonOf}). */
    EXITED("deploy_failed_exited", failure -> failure instanceof DockerClient.ContainerExitedException),

    /**
     * The daemon could not start a virtual machine because its emulator exited. Its last lines say why, but are the
     * host's own: only its stored detail carries them ({@link #hostLinesOf}), which an operator alone reads; a device
     * of the machine's definition they name is said by its name ({@link #reasonOf}).
     */
    MACHINE_DID_NOT_START("deploy_failed_machine_start",
        failure -> failure instanceof IncusInstanceRuntime.MachineDidNotStart),

    /** The daemon published the container elsewhere than the host port Hohenheim holds for it, so it was stopped. */
    PUBLICATION_MISMATCH("deploy_failed_publication",
        failure -> failure instanceof PortPublications.PublicationMismatch),

    /** The daemon ran out of room in its pool while it made an imported machine; nothing of it stayed. */
    IMPORT_NO_ROOM("deploy_failed_import_room", failure -> failure instanceof IncusMachineImport.NoRoom),

    /** The daemon took an imported machine's file and could not make the machine from it; nothing of it stayed. */
    IMPORT_UNPACK_FAILED("deploy_failed_import", failure -> failure instanceof IncusMachineImport.UnpackFailed),

    /** The daemon's images store filled up while it took an imported machine's file in; nothing of it stayed. */
    IMPORT_STORE_FULL("deploy_failed_import_store", failure -> failure instanceof IncusMachineImport.StoreFull),

    /**
     * A container's root disk was given a size on a btrfs pool, and the pool did not count what it holds in time: the
     * words name the command an operator runs on the server (IncusRootDiskCount).
     */
    ROOT_DISK_UNCOUNTED("deploy_failed_root_disk_uncounted", failure -> false),

    /** Something Hohenheim did not make holds the container name the workload needs; it was left as it is. */
    NAME_HELD("deploy_failed_name_held", failure -> failure instanceof OwnerLabels.NotOurs),

    /** The Docker data disk has not the room the copy of what its old container held into its kept volumes takes. */
    VOLUME_CARRY_ROOM("deploy_failed_volume_carry_room",
        failure -> failure instanceof DockerInstanceRuntime.CarryFailed carry && carry.room()),

    /** What its old container held where its image keeps a volume was copied, and the copy does not hold it. */
    VOLUME_CARRY_DIFFERS("deploy_failed_volume_carry_differs",
        failure -> failure instanceof DockerInstanceRuntime.CarryFailed carry
            && AsyncFailures.first(carry, Tar.CopyDiffers.class) != null),

    /** What its old container held where its image keeps a volume could not be carried into that volume. */
    VOLUME_CARRY_FAILED("deploy_failed_volume_carry",
        failure -> failure instanceof DockerInstanceRuntime.CarryFailed),

    /** A service of a stack depends on a service the stack does not hold or holds switched off. */
    DEPENDENCY_UNKNOWN("deploy_failed_dependency_unknown", failure -> false),

    /** A service of a stack waits for another to be healthy, and that one declares no health check. */
    DEPENDENCY_UNCHECKED("deploy_failed_dependency_unchecked", failure -> false),

    /** A service of a stack waited for another, which became unhealthy. */
    DEPENDENCY_UNHEALTHY("deploy_failed_dependency_unhealthy", failure -> false),

    /** A service of a stack waited for another longer than its wait allows. */
    DEPENDENCY_TIMED_OUT("deploy_failed_dependency_timeout", failure -> false),

    /** Hohenheim stopped while a service of a stack waited for another. */
    DEPENDENCY_WAIT_ENDED("deploy_failed_dependency_wait_ended", failure -> false),

    /** Hohenheim restarted before the deploy finished. */
    INTERRUPTED("deploy_failed_interrupted", failure -> false),

    /** A rollback found no successful deployment to go back to. */
    NOTHING_TO_ROLL_BACK("deploy_failed_no_rollback", failure -> false),

    /** A computer's system lacks the tools that give it its folders' groups; it was stopped again. */
    GUEST_GROUP_TOOLS("deploy_failed_guest_group_tools", failure -> false),

    /** A computer holds a folder's group number under a group of its own; it was stopped again. */
    GUEST_GROUP_TAKEN("deploy_failed_guest_group_taken", failure -> false),

    /** A computer's folders' groups could not be written inside it; it was stopped again. */
    GUEST_GROUP_FAILED("deploy_failed_guest_group_failed", failure -> false),

    /**
     * A guest recreated from the build its record keeps to, which its server no longer holds and could not fetch: the
     * words name the image, the build and the server, and how to take the image's current build.
     */
    PINNED_BUILD_GONE("deploy_failed_pinned_build", failure -> false),

    /** A container publishing ports has a network of one's own as its connection, which nothing outside reaches. */
    OWN_NETWORK_PORTS("deploy_failed_own_network_ports", failure -> false),

    /** A network of one's own the workload is on could not be set up on its server: the words name it and say why. */
    NETWORK_UNWRITTEN("deploy_failed_network", failure -> false),

    /** The interface the server's local network is declared on cannot be joined: the words say which and why. */
    LOCAL_NETWORK_UNUSABLE("deploy_failed_local_network", failure -> failure instanceof IncusLanParent.Unusable),

    /** The daemon found no device file the container is given on its server (a device row's, or a way out's tunnel). */
    DEVICE_MISSING("deploy_failed_device_missing", daemonSaid("error gathering device information")),

    /** A system container's catalog image is not one the image server offers. */
    CATALOG_IMAGE_MISSING("deploy_failed_catalog_image", failure -> false),

    /** The own spam service's keyring lies in the container it has and could not be copied to its data folder. */
    SPAM_SERVICE_KEY_UNMOVED("deploy_failed_spam_key_unmoved", failure -> false),

    /** The own spam service's database was written with a key that neither its folder nor its container holds. */
    SPAM_SERVICE_KEY_LOST("deploy_failed_spam_key_lost", failure -> false),

    /** Nothing above: said to be unknown, with where the server log has it. */
    UNKNOWN("deploy_failed_unknown", failure -> false);

    /**
     * A failure Hohenheim raises already knowing its member, with the words that member's sentence names.
     *
     * AIDEV-NOTE: the members a predicate cannot recognise (a stack's own orchestration, a restart) are said only by
     * one of these; its message is diagnostics for the log, never copy.
     */
    public static final class Named extends IOException {

        private final @NonNull DeployFailure kind;
        private final @NonNull Map<String, ?> words;

        /**
         * @param diagnostic what the log says of it
         * @param words      the arguments of the member's sentence, by name
         */
        public Named(@NonNull DeployFailure kind, @NonNull String diagnostic, @NonNull Map<String, ?> words) {
            this(kind, diagnostic, words, null);
        }

        /** @param cause the failure this one says in words, kept for the log and for who asks what caused it */
        public Named(@NonNull DeployFailure kind, @NonNull String diagnostic, @NonNull Map<String, ?> words,
                     @Nullable Throwable cause) {
            super(diagnostic, cause);
            this.kind = kind;
            this.words = Map.copyOf(words);
        }

        public @NonNull DeployFailure kind() {
            return this.kind;
        }
    }

    /** How deep a cause chain is walked; a deeper one is cut, never looped. */
    private static final int CAUSE_DEPTH = 8;

    private final @NonNull String key;
    private final @NonNull Predicate<Throwable> recognises;

    DeployFailure(@NonNull String key, @NonNull Predicate<Throwable> recognises) {
        this.key = key;
        this.recognises = recognises;
    }

    /** @return the first member recognising the failure or one of its causes, else {@link #UNKNOWN} */
    public static @NonNull DeployFailure of(@NonNull Throwable failure) {
        return of(chainOf(failure));
    }

    private static @NonNull DeployFailure of(@NonNull List<Throwable> chain) {
        for (Throwable link : chain) {
            if (link instanceof Named named) {
                return named.kind;
            }
        }
        for (DeployFailure member : values()) {
            if (chain.stream().anyMatch(member.recognises)) {
                return member;
            }
        }
        return UNKNOWN;
    }

    /** @return the failure and its causes, cut at {@link #CAUSE_DEPTH} and never looped */
    private static @NonNull List<Throwable> chainOf(@NonNull Throwable failure) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable link = failure; link != null && chain.size() < CAUSE_DEPTH && !chain.contains(link);
                link = link.getCause()) {
            chain.add(link);
        }
        return chain;
    }

    /**
     * Why a deploy failed, in words: its member's, filled with what the failure itself tells (an exited container's
     * exit code and last lines). THE reason every sentence about a failed deploy names; it never carries the host's
     * own lines ({@link #hostLinesOf}), since its reader may be the workload's customer.
     *
     * @return the words, unresolved
     */
    public static @NonNull Microcopy reasonOf(@NonNull Throwable failure) {
        List<Throwable> chain = chainOf(failure);
        Microcopy words = HohenheimMicrocopy.VIOLATIONS.of(of(chain).key);
        for (Throwable link : chain) {
            if (link instanceof Named named) {
                return named.kind.said(named.words);
            }
            if (link instanceof DockerClient.ContainerExitedException exited) {
                return words.withArg("exit", exited.exitCode()).withArg("lines", exited.lastLines());
            }
            if (link instanceof IncusInstanceRuntime.MachineDidNotStart machine && machine.device() != null) {
                // The device its emulator named is the app's own, said to whoever reads the refusal; its lines are not.
                return HohenheimMicrocopy.VIOLATIONS.of("deploy_failed_machine_start_device")
                    .withArg("device", machine.device());
            }
            if (link instanceof ContainerHardening.CapabilityRefused refused) {
                return words.withArg("capability", refused.capability())
                    .withArg("capabilities", String.join(", ", ContainerHardening.DECLARABLE.keySet()));
            }
            if (link instanceof DockerInstanceRuntime.CarryFailed carry) {
                if (carry.room()) {
                    return words.withArg("path", carry.path()).withArg("needed", carry.needed())
                        .withArg("available", carry.available());
                }
                Tar.CopyDiffers differs = AsyncFailures.first(carry, Tar.CopyDiffers.class);
                Microcopy carried = words.withArg("path", carry.path());
                return differs == null ? carried : carried.withArg("how", differs.difference().words());
            }
            if (link instanceof IncusLanParent.Unusable unusable) {
                return words.withArg("reason", unusable.found().words());
            }
            if (link instanceof IncusMachineImport.StoreFull full) {
                return words.withArg("store", full.store()).withArg("argument",
                    IncusStores.Kind.IMAGES.argument()).withArg("left", HohenheimMicrocopy.VIOLATIONS.of(
                    full.noneLeft() ? "import_store_left_none" : "import_store_left_unchecked"));
            }
        }
        return words;
    }

    /**
     * The host's own lines a failure carries (a virtual machine's emulator's last log lines), kept only in the stored
     * detail of the workload's failure, which an operator alone reads (WorkloadErrors).
     *
     * @return the lines, null when it carries none
     */
    public static @Nullable String hostLinesOf(@NonNull Throwable failure) {
        for (Throwable link : chainOf(failure)) {
            if (link instanceof IncusInstanceRuntime.MachineDidNotStart machine) {
                return machine.lastLines();
            }
        }
        return null;
    }

    /**
     * Why a deploy failed as a record keeps it (a managed database's, its server's): the words of a refusal in its
     * chain, else {@link #reasonOf}, else, for a failure nothing here recognises, its own text as a literal.
     *
     * AIDEV-NOTE: the last branch keeps what such a record always kept (a readiness timeout of an engine that runs, a
     * logical command's exit), since a stored reason has no run whose code the server log could be named under.
     *
     * @return the words, unresolved
     */
    public static @NonNull Microcopy storedReason(@NonNull Throwable failure) {
        List<Throwable> chain = chainOf(failure);
        Microcopy refused = refusalIn(chain);
        if (refused != null) {
            return refused;
        }
        return of(chain) == UNKNOWN ? Microcopy.literal(HohenheimViolations.reasonOf(failure)) : reasonOf(failure);
    }

    /**
     * Why a deploy failed as words a record keeps and says at read time in its reader's language (a stack deployment's):
     * the words of a refusal in its chain, else {@link #reasonOf}.
     *
     * @return the words, unresolved
     */
    public static @NonNull Microcopy storedWords(@NonNull Throwable failure) {
        Microcopy refused = refusalIn(chainOf(failure));
        return refused != null ? refused : reasonOf(failure);
    }

    /** @return the words of the first refusal in the chain, null for none */
    private static @Nullable Microcopy refusalIn(@NonNull List<Throwable> chain) {
        for (Throwable link : chain) {
            Microcopy refused = link instanceof Violations ? StoredRefusalWords.wordsOf(link) : null;
            if (refused != null) {
                return refused;
            }
        }
        return null;
    }

    /**
     * @param arguments the arguments by name, each a text or words of their own
     * @return this member's words with them, for a failure that never was a throwable
     */
    public @NonNull Microcopy said(@NonNull Map<String, ?> arguments) {
        Microcopy words = HohenheimMicrocopy.VIOLATIONS.of(this.key);
        for (Map.Entry<String, ?> word : arguments.entrySet()) {
            words = word.getValue() instanceof Microcopy nested ? words.withArg(word.getKey(), nested)
                : words.withArg(word.getKey(), String.valueOf(word.getValue()));
        }
        return words;
    }

    /**
     * @return {@code instance_deploy_failed} for the instance, its reason the failure's words; a container that ended
     *         as its database server had no free connection for it says that before its last lines
     */
    private static @NonNull Microcopy words(@NonNull Row instance, @NonNull Throwable failure) {
        Microcopy reason = reasonOf(failure);
        int instanceId = instance.get(InstanceModel.ID);
        String lines = exitedLines(failure);
        boolean refused = lines != null && EngineConnections.refusedWords(instanceId, lines) != null;
        return failed(instance.get(InstanceModel.NAME),
            refused ? InstanceConsoles.withLastLines(reason, instanceId, lines) : reason);
    }

    /** @return the last lines of the container that ended as it started, null when the failure is no such end */
    private static @Nullable String exitedLines(@NonNull Throwable failure) {
        for (Throwable link : chainOf(failure)) {
            if (link instanceof Named named && named.kind == EXITED) {
                return String.valueOf((Object) named.words.get("lines"));
            }
            if (link instanceof DockerClient.ContainerExitedException exited) {
                return exited.lastLines();
            }
        }
        return null;
    }

    /**
     * The refusal a deploy of {@code instance} that failed with {@code failure} answers on every surface: its words,
     * the failure kept as its cause for the run it ends ({@link #inRun}) and logged redacted, never shown.
     *
     * @return the form-level refusal in this failure's words
     */
    public static @NonNull Violations refusal(@NonNull Row instance, @NonNull Throwable failure) {
        DeployFailure kind = of(failure);
        int instanceId = instance.get(InstanceModel.ID);
        Object name = instance.get(InstanceModel.NAME);
        Blast.log("INSTANCE: deploy of", name, "(#" + instanceId + ") failed,", kind, "-",
            ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, instanceId, failure));
        Violations refused = Violations.ofForm(words(instance, failure));
        refused.initCause(failure);
        return refused;
    }

    /**
     * Runs a deploy of {@code app} inside the background run {@code call} ends, which then reads the deploy's own
     * words: a refusal's words become the run's, and a failure nobody recognised names the run, under whose code the
     * server log notes it.
     *
     * @throws DomainRefusal in the words the deploy was refused or failed with
     */
    public static void inRun(@NonNull OperationCall<?, ?> call, @NonNull Row app, @NonNull Runnable deploy) {
        try {
            deploy.run();
        } catch (Violations refused) {
            Throwable cause = refused.getCause();
            if (cause == null) throw HohenheimViolations.runRefusal("deploy", refused);
            DeployFailure kind = of(cause);
            if (kind == MACHINE_DID_NOT_START && !refused.all().isEmpty()) {
                // A machine that did not start leaves its run's deploy step undone in the refusal's words, so the
                // run's step log says why (RUN513, lambik 2026-12-09, showed the outcome alone); never its host lines.
                // Best effort: a step log that cannot be written never replaces the refusal.
                try {
                    call.reportStepUndone(refused.all().getFirst().message());
                } catch (RuntimeException unreported) {
                    Blast.log("INSTANCE: the undone deploy step of", app.get(InstanceModel.NAME),
                        "could not be reported -", unreported.getMessage());
                }
            }
            throw kind.reportInRun(call, app, cause, refused);
        } catch (DomainRefusal refused) {
            throw refused;
        } catch (RuntimeException failure) {
            throw of(failure).reportInRun(call, app, failure, null);
        }
    }

    /**
     * A recognised explanation alone does not establish what a daemon did: such a member, and a failure nobody
     * recognised, end the run as an unknown outcome in its words, never as a refusal.
     *
     * AIDEV-NOTE: zenit ends a run REFUSED for every refusal but an OUTCOME_UNKNOWN one (OperationRuns). Until zenit
     * 31b3fa2b8 (2026-12-13) its command layer turned a refusal that was no final report into that outcome itself
     * (RefusalReports.interrupted), which these members relied on; they say it themselves now.
     */
    private @NonNull DomainRefusal reportInRun(@NonNull OperationCall<?, ?> call, @NonNull Row app,
                                                @NonNull Throwable failure, @Nullable Violations refused) {
        if (this == UNKNOWN) return unknownInRun(call, app, failure);
        DomainRefusal report = HohenheimViolations.runRefusal("deploy",
            refused == null ? refusal(app, failure) : refused);
        return switch (this) {
            case CAPABILITY_REFUSED, HARDENING_REFUSED, IMAGE_UNAVAILABLE, ISOLATION_UNENFORCEABLE, PORT_TAKEN,
                 NETWORKS_EXHAUSTED, HOST_OUT_OF_MEMORY, KILLED_FOR_MEMORY, EXITED, MACHINE_DID_NOT_START,
                 PUBLICATION_MISMATCH, IMPORT_NO_ROOM, IMPORT_UNPACK_FAILED, IMPORT_STORE_FULL, NAME_HELD,
                 VOLUME_CARRY_ROOM, VOLUME_CARRY_DIFFERS, DEPENDENCY_UNKNOWN, DEPENDENCY_UNCHECKED,
                 DEPENDENCY_UNHEALTHY, NOTHING_TO_ROLL_BACK, GUEST_GROUP_TOOLS, GUEST_GROUP_TAKEN,
                 PINNED_BUILD_GONE, OWN_NETWORK_PORTS, NETWORK_UNWRITTEN, DEVICE_MISSING, CATALOG_IMAGE_MISSING,
                 LOCAL_NETWORK_UNUSABLE, SPAM_SERVICE_KEY_UNMOVED,
                 SPAM_SERVICE_KEY_LOST -> report.asFinalReport();
            case DAEMON_UNREACHABLE, ROOT_DISK_UNCOUNTED, VOLUME_CARRY_FAILED, DEPENDENCY_TIMED_OUT,
                 DEPENDENCY_WAIT_ENDED, INTERRUPTED, GUEST_GROUP_FAILED, UNKNOWN -> outcomeUnknown(report);
        };
    }

    /** @return the run's refusal of a failure nobody recognised, naming the run the log notes it under */
    private static @NonNull DomainRefusal unknownInRun(@NonNull OperationCall<?, ?> call, @NonNull Row app,
                                                       @NonNull Throwable failure) {
        int appId = app.get(InstanceModel.ID);
        String run = runCode(call);
        Blast.log("INSTANCE: run", run, "deployed", app.get(InstanceModel.NAME), "(#" + appId + ") and failed -",
            ConsoleRedaction.reasonOf(InstanceModel.MODEL_ID, appId, failure));
        Microcopy reason = run == null ? HohenheimMicrocopy.VIOLATIONS.of(UNKNOWN.key)
            : HohenheimMicrocopy.VIOLATIONS.of("deploy_failed_unknown_run").withArg("run", run);
        return outcomeUnknown(HohenheimViolations.runRefusal("deploy", Violations.ofForm(failed(
            app.get(InstanceModel.NAME), reason))));
    }

    /** @return the refusal said as an outcome nobody established, its words kept beside zenit's own for that */
    private static @NonNull DomainRefusal outcomeUnknown(@NonNull DomainRefusal report) {
        return RefusalReports.interrupted("deploy", report);
    }

    /** @return {@code instance_deploy_failed} naming the app and the reason */
    private static @NonNull Microcopy failed(@NonNull Object name, @NonNull Microcopy reason) {
        return HohenheimMicrocopy.VIOLATIONS.of("instance_deploy_failed").withArg("name", String.valueOf(name))
            .withArg("reason", reason);
    }

    /** @return the code of the run {@code call} is, as its caller reads it; null where none is readable */
    private static @Nullable String runCode(@NonNull OperationCall<?, ?> call) {
        OperationRun run = OperationRuns.ofInvocation(call.invocationId(), call.subjectAccess());
        return run == null ? null : codeOf(run, call.subjectAccess());
    }

    /** @return the run's code as {@code reader} reads it; null where it reads none */
    static @Nullable String codeOf(@NonNull OperationRun run, @NonNull AccessContext reader) {
        return RecordCodes.code(OperationRunModel.MODEL_ID, String.valueOf(run.id()), reader);
    }

    /** @return a recogniser of a refusal the daemon answered whose words hold one of these phrases */
    private static @NonNull Predicate<Throwable> daemonSaid(@NonNull String @NonNull ... phrases) {
        return failure -> {
            if (!(failure instanceof DockerClient.ApiException) || failure.getMessage() == null) {
                return false;
            }
            String said = BlastString.lower(failure.getMessage());
            for (String phrase : phrases) {
                if (said.contains(phrase)) {
                    return true;
                }
            }
            return false;
        };
    }
}
