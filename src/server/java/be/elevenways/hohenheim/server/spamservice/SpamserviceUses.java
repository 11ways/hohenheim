package be.elevenways.hohenheim.server.spamservice;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * What Hohenheim uses its spam service for (board FO138, "Hohenheim uses it for"), each with the last time it answered
 * that use ({@link SpamserviceConnection#answered}) where Hohenheim learns it.
 *
 * AIDEV-NOTE: reporting events is told to the spam service by zenit's security event sink, which batches in the
 * background and tells Hohenheim nothing back; a connect or a reporter Hohenheim ensured is no event reported, so that
 * use carries no time rather than a false one (coordinator ruling: never a connect time as "last reported").
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public enum SpamserviceUses {

    /** Whether a visitor's IP address gets blocked. */
    REPUTATION("reputation_lookups", true),

    /** Failed sign-ins and blocked requests are told to it. */
    REPORTING("reporting_events", false),

    /** Clients, samples, security events, spam words and reputation, under Access. */
    ADMIN_PAGES("admin_pages", true);

    private final String key;
    private final boolean learnsLastTime;

    SpamserviceUses(@NonNull String key, boolean learnsLastTime) {
        this.key = key;
        this.learnsLastTime = learnsLastTime;
    }

    /** @return whether Hohenheim learns when the service last answered this use, so the screen can say a time */
    public boolean learnsLastTime() {
        return this.learnsLastTime;
    }

    /** @return the use's name, as the screen's list and the state read say it */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.SPAMSERVICE.of("use_" + this.key);
    }

    /** @return what the use is, the muted line under its name */
    public @NonNull Microcopy hint() {
        return HohenheimMicrocopy.SPAMSERVICE.of("use_" + this.key + "_hint");
    }
}
