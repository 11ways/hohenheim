package be.elevenways.hohenheim.server.host.pool;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * The ordered steps of making a pool (design 2.3 A, with its first parts built as B) and THE rule that decides, from a
 * journal and the machine, whether an interrupted making is finished or taken apart.
 *
 * AIDEV-NOTE: a pure rule, asked nothing of any machine, so DiskPoolJourneyTest asserts every boundary's decision
 * without one and the drill proves the commands. Every step is re-entrant (the helper's arms ask the machine whether
 * it is done already), so going forward always repeats the step the journal names: a cut after the step acted and
 * before the journal moved on runs it again, which changes nothing.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DiskPoolSteps {

    /** What a step does. */
    public enum Kind {

        /** Every drive wiped and cut into the pool's partitions (A2, A3). */
        CLAIM(Stage.CLAIM),

        /** One part's write journal made and its array built (B1, B2). */
        PART(Stage.PARTS),

        /** The volume group over the first part, its volume, the Btrfs filesystem and its mount (A5, A6). */
        VOLUME(Stage.VOLUME),

        /** A further built part joined to the volume and the filesystem grown over it (B3). */
        EXTEND(Stage.VOLUME),

        /** The mount point registered as a storage area of the Btrfs kind (A7). */
        REGISTER(Stage.REGISTER);

        private final Stage stage;

        Kind(@NonNull Stage stage) {
            this.stage = stage;
        }

        /** @return the stage of a making's run it belongs to */
        public @NonNull Stage stage() {
            return this.stage;
        }

        /** @return the stored token */
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }
    }

    /** The stages a making's run shows, each done with the last step it holds; the operation declares these. */
    public enum Stage {

        /** The drives erased and cut. */
        CLAIM,

        /** The first parts built. */
        PARTS,

        /** The volume, its filesystem and its mount, every built part joined. */
        VOLUME,

        /** The storage area registered. */
        REGISTER;

        /** @return the run step's id and the key of its label ({@code pool_stage_<id>}) */
        public @NonNull String id() {
            return this.name().toLowerCase(Locale.ROOT);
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
     * @param part the part it builds or joins, 0 for a step of the whole pool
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
            String kind = colon < 0 ? token : token.substring(0, colon);
            for (Kind known : Kind.values()) {
                if (known.token().equals(kind)) {
                    if (colon < 0) {
                        return new Step(known, 0);
                    }
                    String number = token.substring(colon + 1);
                    return number.matches("[1-9]\\d{0,2}") ? new Step(known, Integer.parseInt(number)) : null;
                }
            }
            return null;
        }
    }

    /** What a settle does with an interrupted operation. */
    public enum Decision {

        /** Go on from the step the journal names. */
        FINISH,

        /** Take apart everything the operation made, then forget the pool. */
        TAKE_APART
    }

    private DiskPoolSteps() {
    }

    /** @return the steps that make a pool whose first {@code built} parts are built now, in order */
    public static @NonNull List<Step> making(int built) {
        List<Step> steps = new ArrayList<>();
        steps.add(new Step(Kind.CLAIM, 0));
        for (int part = 1; part <= built; part++) {
            steps.add(new Step(Kind.PART, part));
        }
        steps.add(new Step(Kind.VOLUME, 0));
        for (int part = 2; part <= built; part++) {
            steps.add(new Step(Kind.EXTEND, part));
        }
        steps.add(new Step(Kind.REGISTER, 0));
        return List.copyOf(steps);
    }

    /** @return whether {@code step} is the last of its stage in {@code steps}: the run's stage is done with it */
    public static boolean closesStage(@NonNull List<Step> steps, @NonNull Step step) {
        int at = steps.indexOf(step);
        return at == steps.size() - 1 || steps.get(at + 1).kind().stage() != step.kind().stage();
    }

    /**
     * THE decision of a settle: an interrupted making is finished when its journal goes forward, names a step this
     * build knows and every drive of its plan is there; anything else is taken apart.
     *
     * @param phase   the journal's phase as stored
     * @param reached the journal's step as stored
     * @param planned the serials of the plan's drives
     * @param present the serials of the disks the machine holds now
     */
    public static @NonNull Decision decide(@Nullable String phase, @Nullable String reached,
                                           @NonNull Collection<String> planned, @NonNull Collection<String> present) {
        if (Phase.ofToken(phase) != Phase.FORWARD || Step.ofToken(reached) == null) {
            return Decision.TAKE_APART;
        }
        return present.containsAll(planned) ? Decision.FINISH : Decision.TAKE_APART;
    }
}
