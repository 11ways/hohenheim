package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.dns.DynamicDnsWay;
import be.elevenways.hohenheim.model.DynamicDnsNameModel;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.net.FetchRequest;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The ways a dynamic DNS name reports that this server carries out ({@link DynamicDnsReporter}): the dyndns2 update
 * protocol, and afraid.org's own update address.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class DynamicDnsWays {

    public static final DynamicDnsReporter DYNDNS2 = register(new Dyndns2());

    public static final DynamicDnsReporter AFRAID_UPDATE_ADDRESS = register(new AfraidUpdateAddress());

    private DynamicDnsWays() {
    }

    private static @NonNull DynamicDnsReporter register(@NonNull DynamicDnsReporter way) {
        DynamicDnsWay.REGISTRY.add(way.typeId(), DynamicDnsWays.class, way);
        return way;
    }

    /** @return the way a stored value names, null for none or one this server does not carry out (fail closed) */
    public static @Nullable DynamicDnsReporter byToken(@Nullable String token) {
        Identifier id = token == null ? null : Identifier.tryParse(token);
        return id != null && DynamicDnsWay.REGISTRY.get(id) instanceof DynamicDnsReporter way ? way : null;
    }

    /** @return the way a name reports by, null for one this server does not carry out */
    public static @Nullable DynamicDnsReporter of(@NonNull Row name) {
        return byToken(name.get(DynamicDnsNameModel.WAY));
    }

    /** @return the first line of an answer that holds anything, trimmed; empty for none */
    static @NonNull String firstLine(@NonNull String body) {
        for (String each : body.split("\\R")) {
            if (!each.isBlank()) {
                return each.trim();
            }
        }
        return "";
    }

    /** The characters of an address after its host that are shown, once it has more than three times as many. */
    private static final int SHOWN_TAIL = 4;

    /**
     * @return an update address as a list, a read, an alert or a refusal may show one that may hold its token: its
     *         scheme and host, and the last characters of the rest
     */
    public static @NonNull String shortened(@NonNull String url) {
        try {
            URI uri = new URI(url);
            String rest = Objects.requireNonNullElse(uri.getRawPath(), "")
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
            while (rest.endsWith("/")) {
                rest = rest.substring(0, rest.length() - 1);
            }
            String tail = rest.length() > SHOWN_TAIL * 3 ? rest.substring(rest.length() - SHOWN_TAIL) : "";
            return uri.getScheme() + "://" + uri.getHost() + "/..." + tail;
        } catch (Exception unparsed) {
            return "...";
        }
    }

    /**
     * The dyndns2 update protocol (Dyn's update API, as another Hohenheim's /nic/update and afraid.org's answer it):
     * the name as {@code hostname}, a username and the token as Basic credentials, no address.
     */
    static final class Dyndns2 implements DynamicDnsReporter {

        /** The Basic username sent where none is set: Hohenheim's own update address reads the token alone. */
        private static final String NO_USERNAME = "hohenheim";

        @Override public @NonNull Identifier typeId() { return DynamicDnsWay.DYNDNS2; }

        @Override public @NonNull String getDisplayName() { return "dyndns2"; }

        @Override
        public @NonNull List<Field<?, ?>> settings() {
            return List.of(DynamicDnsNameModel.UPDATE_URL, DynamicDnsNameModel.USERNAME, DynamicDnsNameModel.TOKEN);
        }

        @Override
        public void judge(@NonNull Row name) {
            String username = name.get(DynamicDnsNameModel.USERNAME);
            if (username != null && username.isBlank()) {
                name.set(DynamicDnsNameModel.USERNAME, null);
            } else if (username != null && username.contains(":")) {
                throw Violations.ofField(DynamicDnsNameModel.USERNAME.getName(), username,
                    HohenheimMicrocopy.VIOLATIONS.of("ddns_username_invalid"));
            }
        }

        @Override
        public @NonNull FetchRequest request(@NonNull Row name) {
            String url = name.get(DynamicDnsNameModel.UPDATE_URL);
            String username = name.get(DynamicDnsNameModel.USERNAME);
            String token = Objects.requireNonNullElse(name.get(DynamicDnsNameModel.TOKEN), "");
            String query = (url.contains("?") ? "&" : "?") + "hostname="
                + URLEncoder.encode(String.valueOf((Object) name.get(DynamicDnsNameModel.HOSTNAME)),
                    StandardCharsets.UTF_8);
            String basic = Base64.getEncoder().encodeToString(((username == null ? NO_USERNAME : username) + ":"
                + token).getBytes(StandardCharsets.UTF_8));
            return FetchRequest.get(url + query).withHeader("Authorization", "Basic " + basic);
        }

        /** The answer of the body's first line whatever the status (badauth may come as 401); a confirming one 2xx. */
        @Override
        public @Nullable Answer read(int status, @NonNull String body) {
            DynamicDnsService.UpdateResult result = DynamicDnsService.UpdateResult.parse(firstLine(body));
            if (result == null) {
                return null;
            }
            DynamicDnsService.Then then = result.status().then();
            if (then == DynamicDnsService.Then.CONFIRMED && (status < 200 || status >= 300)) {
                return null;
            }
            return new Answer(result.status().word(), then, result.ip());
        }

        @Override
        public DynamicDnsService.@Nullable Then thenOf(@Nullable String said) {
            DynamicDnsService.Status status = DynamicDnsService.Status.forWord(said);
            return status == null ? null : status.then();
        }

        @Override
        public @NonNull Microcopy reasonOf(@NonNull String said) {
            DynamicDnsService.Status answer = DynamicDnsService.Status.forWord(said);
            if (answer == null) {
                return HohenheimMicrocopy.SERVER.of("ddns_reason_unrecognised").withArg("answer", said);
            }
            return HohenheimMicrocopy.SERVER.of(switch (answer) {
                case GOOD, NOCHG -> "ddns_reason_confirmed";
                case BADAUTH, DONATOR -> "ddns_reason_credentials";
                case NOHOST, NOTFQDN, NUMHOST, NOTPRIMARY -> "ddns_reason_name";
                case ABUSE -> "ddns_reason_abuse";
                case BADAGENT -> "ddns_reason_agent";
                case DNSERR, SERVER_TROUBLE -> "ddns_reason_trouble";
            }).withArg("answer", answer.word());
        }

        /**
         * A dyndns2 update address ({@code /nic/update}, no query) holds no credential: shown as set; any other is
         * shortened, since it may hold a token typed into the wrong way.
         */
        @Override
        public @NonNull String shownAddress(@NonNull Row name) {
            String url = String.valueOf((Object) name.get(DynamicDnsNameModel.UPDATE_URL));
            try {
                URI uri = new URI(url);
                if (uri.getRawQuery() == null && Objects.requireNonNullElse(uri.getRawPath(), "").endsWith(
                        "/nic/update")) {
                    return url;
                }
            } catch (Exception unparsed) {
                // shortened below
            }
            return shortened(url);
        }
    }

    /**
     * afraid.org's own update address ({@code https://freedns.afraid.org/dynamic/update.php?<token>}, or
     * {@code https://sync.afraid.org/u/<token>/}): called as it is with GET, no credentials, no address; the service
     * reads the address off the connection.
     *
     * AIDEV-NOTE: afraid.org documents no answer codes, so only its known words are read. Confirming (2xx only):
     * "Updated loeckout.be to 1.2.3.4 in 0.1 seconds" and "Updated 1 host(s) ... to 1.2.3.4 ..." (ddclient and
     * qdm12/ddns-updater read the same prefix), "ERROR: Address 1.2.3.4 has not changed." and "No IP change detected
     * for loeckout.be with IP 1.2.3.4, skipping update". Refusing, as afraid.org answered a made-up token from archdev
     * on 2026-12-16 (HTTP 200): "ERROR: Invalid update URL (2)" and "Couldn't find any matching DNS records via
     * randomkey method!"; and "ERROR: Unable to locate this record". Every other answer (another ERROR, a 404 page)
     * is unknown: retried, never success, never a stop. The address holds the token, so it is shown as its host and
     * the last characters of the rest.
     */
    static final class AfraidUpdateAddress implements DynamicDnsReporter {

        private static final Pattern UPDATED = Pattern.compile("(?i)^updated\\s(?:.*?\\bto\\s+(\\S+))?");

        private static final Pattern NOT_CHANGED = Pattern.compile("(?i)^ERROR: Address (\\S+) has not changed");

        private static final Pattern NO_CHANGE =
            Pattern.compile("(?i)^No IP change detected for \\S+ with IP ([^,\\s]+)");

        private static final List<String> REFUSALS = List.of("error: invalid update url",
            "error: unable to locate this record", "couldn't find any matching dns records");

        @Override public @NonNull Identifier typeId() { return DynamicDnsWay.AFRAID_UPDATE_ADDRESS; }

        @Override public @NonNull String getDisplayName() { return "afraid.org update address"; }

        @Override
        public @NonNull List<Field<?, ?>> settings() {
            return List.of(DynamicDnsNameModel.UPDATE_URL);
        }

        /** Its address holds its own token: a dyndns2 username and token left from another way are cleared. */
        @Override
        public void judge(@NonNull Row name) {
            name.set(DynamicDnsNameModel.USERNAME, null);
            name.set(DynamicDnsNameModel.TOKEN, "");
        }

        @Override
        public @NonNull FetchRequest request(@NonNull Row name) {
            return FetchRequest.get(String.valueOf((Object) name.get(DynamicDnsNameModel.UPDATE_URL)));
        }

        @Override
        public @Nullable Answer read(int status, @NonNull String body) {
            String line = firstLine(body);
            String lower = line.toLowerCase(Locale.ROOT);
            for (String refusal : REFUSALS) {
                if (lower.startsWith(refusal)) {
                    return new Answer(line, DynamicDnsService.Then.STOP, null);
                }
            }
            if (status < 200 || status >= 300) {
                return null;
            }
            for (Pattern confirming : List.of(UPDATED, NOT_CHANGED, NO_CHANGE)) {
                Matcher matcher = confirming.matcher(line);
                if (matcher.find()) {
                    return new Answer(line, DynamicDnsService.Then.CONFIRMED, matcher.group(1));
                }
            }
            return null;
        }

        @Override
        public DynamicDnsService.@Nullable Then thenOf(@Nullable String said) {
            Answer answer = said == null ? null : this.read(200, said);
            return answer == null ? null : answer.then();
        }

        @Override
        public @NonNull Microcopy reasonOf(@NonNull String said) {
            DynamicDnsService.Then then = this.thenOf(said);
            if (then == DynamicDnsService.Then.CONFIRMED) {
                return HohenheimMicrocopy.SERVER.of("ddns_reason_confirmed").withArg("answer", said);
            }
            return HohenheimMicrocopy.SERVER.of(then == DynamicDnsService.Then.STOP ? "ddns_reason_no_record"
                : "ddns_reason_unrecognised").withArg("answer", said);
        }

        @Override
        public @NonNull String shownAddress(@NonNull Row name) {
            return shortened(String.valueOf((Object) name.get(DynamicDnsNameModel.UPDATE_URL)));
        }
    }
}
