package be.elevenways.hohenheim.server.security;

/**
 * Lets a fake or a journey of another package reset the process's one reputation policy.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ReputationLookups {

    private ReputationLookups() {
    }

    /** Clears whom it asked about within the last minute and has the next visitor read its settings anew. */
    public static void forget() {
        ReputationBanPolicy.INSTANCE.resetForTests();
    }
}
