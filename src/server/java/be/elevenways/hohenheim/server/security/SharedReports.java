package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.spamservice.client.ReportedVerdicts;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.security.SecurityEvent;
import be.elevenways.zenit.server.security.SecurityEventDisclosure;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What this installation tells of itself when it shares security events: everybody who may open the spam service reads
 * it. {@link HohenheimSettings.Security#REPORTS_NAME_THIS_SERVER} decides whether that names the server and its sites;
 * off, only what {@link #NAMELESS_DETAILS} lists leaves beside an event's type, address, count and times, and nothing
 * about an address of people of the house but that somebody signed in from it ({@link #VOUCH_DETAIL}), or the other
 * servers would ban them.
 *
 * AIDEV-NOTE: a list of what may leave, never of what must stay: a detail a reporter adds later stays home by itself.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SharedReports implements SecurityEventDisclosure {

    public static final SharedReports INSTANCE = new SharedReports();

    /** The detail of a probe that says which kind of request it was, a declared signal's id. */
    public static final String SIGNAL_DETAIL = "signal";

    /** The detail of a ban that says which event type earned it. */
    static final String EVIDENCE_DETAIL = ReportedVerdicts.EVIDENCE_DETAIL;

    /** The detail of a sign-in that says only that this server vouches for the address ({@link KnownPeople}). */
    static final String VOUCH_DETAIL = "vouched";

    /** The details that name no site, path, server or person. */
    private static final Set<String> NAMELESS_DETAILS = Set.of(SIGNAL_DETAIL, EVIDENCE_DETAIL);

    /** What a client in the spam service is called while reports name nobody. */
    static final String NAMELESS_CLIENT = "Hohenheim installation";

    /** The longest client name a spam service takes. */
    private static final int CLIENT_NAME_MAX = 200;

    private SharedReports() {
    }

    /** @return whether reports say which server and site they come from */
    static boolean named() {
        return HohenheimSettings.isOn(HohenheimSettings.Security.REPORTS_NAME_THIS_SERVER);
    }

    /** @return the name of this installation's own client in the spam service */
    public static @NonNull String clientName() {
        if (!named()) {
            return NAMELESS_CLIENT;
        }
        String name = LinkedServers.ownName();
        return name.length() > CLIENT_NAME_MAX ? name.substring(0, CLIENT_NAME_MAX) : name;
    }

    /**
     * @return whether nothing may be said of an address: reports name nobody and it is this installation's own, or
     *         somebody signed in from it lately
     */
    static boolean keepsHome(@NonNull String ip) {
        return !named() && (ProtectedVisitors.protects(ip) || KnownPeople.INSTANCE.knows(ip));
    }

    @Override
    public boolean leaves(@NonNull SecurityEvent event) {
        return ProtectedVisitors.isReported(event) && (named() || IpLiterals.isLiteral(event.remoteIp())
            && (isVouch(event) || !SecurityEventClassification.isPositive(event.type())
                && !keepsHome(event.remoteIp())));
    }

    private static boolean isVouch(@NonNull SecurityEvent event) {
        return SecurityEventTypes.AUTH_LOGIN_SUCCEEDED.equals(event.type()) && event.detail() != null
            && event.detail().containsKey(VOUCH_DETAIL);
    }

    @Override
    public @Nullable Map<String, String> detailOf(@NonNull SecurityEvent event) {
        Map<String, String> detail = event.detail();
        if (detail == null || named()) {
            return detail;
        }
        Map<String, String> told = detail.entrySet().stream()
            .filter(entry -> NAMELESS_DETAILS.contains(entry.getKey()))
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
        return told.isEmpty() ? null : told;
    }
}
