package be.elevenways.hohenheim.server.host.pool;

import be.elevenways.hohenheim.model.DiskPoolJournalModel;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The shapes of the operations on a disk pool: a {@link Work} (making, replacing a drive, taking apart) is an ordered
 * list of {@link Step}s, each of a {@link Kind}, journalled before it acts; and THE rule that decides, from a journal
 * and the machine, what a settle does with an operation a restart or a power cut interrupted.
 *
 * AIDEV-NOTE: the kinds of work and of step GROW with every operation a pool learns (adding, growing are next), so each
 * is an interface with a registry ({@link DiskPoolKinds#REGISTRY}, {@link DiskPoolWorks#REGISTRY}), its stored token
 * the path of its id; {@link Phase} and {@link Decision} are closed. A token this build does not know fails closed:
 * a making is taken apart (it holds no data yet), any other work is held for a person, never guessed at.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolSteps {

    /** What one step does: its run stage, what it is about to change, and its act, which asks the machine first. */
    public interface Kind {

        /** @return its id; the stored token is its path */
        @NonNull Identifier id();

        /** @return the id of the run stage it belongs to ({@code pool_stage_<id>} is its label) */
        @NonNull String stage();

        /** @return what the step is about to change, in the helper's names, for the journal */
        @NonNull String about(@NonNull DiskPoolRun run, int part);

        /**
         * Does the step, or finds it done: every act is re-entrant, so a step repeated after a cut changes nothing.
         *
         * @return what it did, in words
         * @throws DiskPoolRun.NotYet when the kernel still works on it and the run does not wait (a settle)
         */
        @NonNull Microcopy act(@NonNull DiskPoolRun run, int part);

        /** @return the stored token: its id's path */
        default @NonNull String token() {
            return this.id().getPath();
        }
    }

    /** What an operation does: its stages, its steps in order and how a settle judges it when it was interrupted. */
    public interface Work {

        /** @return its id; the stored token is its path */
        @NonNull Identifier id();

        /** @return the ids of its run's stages, in order */
        @NonNull List<String> stages();

        /** @return its steps, in the order they run */
        @NonNull List<Step> steps(@NonNull DiskPoolRun run);

        /**
         * @param reached the step its journal names, null for one this build does not know
         * @param present the serials of the disks the machine holds now
         * @return what a settle does with it while it goes forward
         */
        @NonNull Decision decide(@Nullable Step reached, @NonNull Map<?, ?> plan, @NonNull Collection<String> present);

        /** @return whether a failure while its server answers takes the pool apart (only while it holds no data) */
        boolean undoneOnFailure();

        /** @return what it says once every step is done */
        @NonNull Microcopy finished(@NonNull DiskPoolRun run);

        /**
         * Tidies what dropping this work where it stood would leave (a settle decided {@link Decision#DROP}), before its
         * journal goes.
         *
         * @return what the settle says
         */
        default @NonNull Microcopy dropped(@NonNull DiskPoolRun run) {
            return DiskPoolRun.words("pool_settled_dropped").withArg("name", run.name())
                .withArg("step", run.journal().get(DiskPoolJournalModel.STEP));
        }

        /** @return the stored token: its id's path */
        default @NonNull String token() {
            return this.id().getPath();
        }
    }

    /** Whether an operation goes forward or takes back what it did. */
    public enum Phase {

        FORWARD,

        UNDO;

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the phase a stored token names, null for one this build does not know */
        public static @Nullable Phase ofToken(@Nullable String token) {
            for (Phase phase : values()) {
                if (phase.token().equals(token)) {
                    return phase;
                }
            }
            return null;
        }
    }

    /**
     * One step.
     *
     * @param kind what it does
     * @param part the part it works on, 0 for a step of the whole pool
     */
    public record Step(@NonNull Kind kind, int part) {

        /** @return the stored token: the kind's, then the part's number after a colon where it has one */
        public @NonNull String token() {
            return this.part == 0 ? this.kind.token() : this.kind.token() + ":" + this.part;
        }

        /** @return the step a stored token names, null for one this build does not know */
        public static @Nullable Step ofToken(@Nullable String token) {
            if (token == null) {
                return null;
            }
            int colon = token.indexOf(':');
            Kind kind = DiskPoolKinds.ofToken(colon < 0 ? token : token.substring(0, colon));
            if (kind == null) {
                return null;
            }
            if (colon < 0) {
                return new Step(kind, 0);
            }
            String number = token.substring(colon + 1);
            return number.matches("[1-9]\\d{0,2}") ? new Step(kind, Integer.parseInt(number)) : null;
        }
    }

    /** What a settle does with an interrupted operation. */
    public enum Decision {

        /** Go on from the step the journal names. */
        FINISH,

        /** Take apart everything the operation made, then forget the pool. */
        TAKE_APART,

        /** End the operation where it stands, touching nothing: what it did is the pool's now. */
        DROP,

        /** Touch nothing and keep the journal: a person must look (a work or step this build does not know). */
        HOLD
    }

    private DiskPoolSteps() {
    }

    /** @return whether {@code step} is the last of its stage in {@code steps}: the run's stage is done with it */
    public static boolean closesStage(@NonNull List<Step> steps, @NonNull Step step) {
        int at = steps.indexOf(step);
        return at == steps.size() - 1 || !steps.get(at + 1).kind().stage().equals(step.kind().stage());
    }

    /**
     * THE decision of a settle: a journal taking back goes on taking back; one going forward is judged by its work;
     * a work this build does not know is held.
     *
     * @param phase     the journal's phase as stored
     * @param operation the journal's work as stored
     * @param reached   the journal's step as stored
     * @param plan      the journal's plan
     * @param present   the serials of the disks the machine holds now
     */
    public static @NonNull Decision decide(@Nullable String phase, @Nullable String operation,
                                           @Nullable String reached, @NonNull Map<?, ?> plan,
                                           @NonNull Collection<String> present) {
        Phase known = Phase.ofToken(phase);
        if (known == Phase.UNDO) {
            return Decision.TAKE_APART;
        }
        Work work = DiskPoolWorks.ofToken(operation);
        if (known == null || work == null) {
            return Decision.HOLD;
        }
        return work.decide(Step.ofToken(reached), plan, present);
    }
}
