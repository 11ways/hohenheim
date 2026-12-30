package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DynamicDnsNameModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.net.Hostnames;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.network.LocalNetworks;
import be.elevenways.hohenheim.server.outside.CheckAsker;
import be.elevenways.hohenheim.server.outside.CheckFamily;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Backoff;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.context.SaveToDatasource;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.task.TaskBatch;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.net.FetchOutcome;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedFetcher;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * THE dynamic DNS client: a server keeps each of its names ({@link DynamicDnsNameModel}) pointing at its own public
 * address, at start, every interval, and sooner after a report nothing confirmed. A name reports by its way
 * ({@link DynamicDnsWays}): the dyndns2 update protocol, which another Hohenheim's {@code /nic/update}
 * ({@link DynamicDnsService}) and afraid.org's answer alike, or afraid.org's own update address called as it is.
 *
 * AIDEV-NOTE: the address is ESTABLISHED by the update address, never assumed here. Nothing in this product measures a
 * server's public address (HostModel's public addresses are declared, an interface behind a home router holds a private
 * one), so a report sends no address: the update address reads it off the connection, as it does for a router, and
 * the name's state holds the address it answered. A connection rides the family of the name's record (an A record over
 * IPv4, an AAAA over IPv6: the update address's addresses of that family alone), so each family is its own fact; an
 * answer naming no address leaves the address absent.
 *
 * AIDEV-NOTE: an answer the name's way does not recognise, a refused or unreached address, or an HTTP answer without
 * one is UNKNOWN: neither confirmed nor refused. It is tried again with a growing wait ({@link #UNANSWERED}) and says
 * "not confirmed since" until an answer comes; past {@link #NOT_CONFIRMED_AFTER} it is one attention item. A refusing
 * answer (badauth, nohost, abuse, afraid.org's unknown record...) stops that name until a person changes what it
 * names: retrying it is abuse. So does a way this server does not carry out, before anything is sent.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DynamicDnsClient {

    /** The shortest interval between two reports of a confirmed name, whatever the setting says. */
    public static final Duration FLOOR = Duration.ofMinutes(5);

    /** How long a name may go unconfirmed before it is an attention item. */
    public static final Duration NOT_CONFIRMED_AFTER = Duration.ofMinutes(30);

    /** The wait after a report that confirmed nothing, doubling from a minute up to an hour. */
    static final Backoff UNANSWERED = Backoff.exponential(Duration.ofMinutes(1), 2, Duration.ofHours(1));

    /** The least wait after an update address's own trouble (dnserr, 911), as the return codes page asks. */
    static final Duration TROUBLE_WAIT = Duration.ofMinutes(30);

    /** One connection attempt to one address of the update address. */
    private static final Duration CONNECT = Duration.ofSeconds(10);

    /** The whole report: connecting, asking and the answer. */
    private static final Duration DEADLINE = Duration.ofSeconds(20);

    /** The longest failure kept on a name: the fetch's reason, or an answer its way does not recognise. */
    private static final int FAILURE_LENGTH = 200;

    /** The longest last answer kept on a name: its column's length. */
    private static final int ANSWER_LENGTH = 255;

    private static volatile boolean installed;

    private DynamicDnsClient() {
    }

    /** Installs the rules of a name's write on its model; idempotent. */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        DynamicDnsNameModel.SCHEMA.addBeforeValidateHook(DynamicDnsClient::beforeWrite);
    }

    /**
     * Judges a name's write: an operator's alone, on a server of this machine, by a way this server carries out, a host
     * name, an https update address without credentials in it; a changed setting starts its reports afresh.
     */
    private static void beforeWrite(@NonNull SaveToDatasource context) {
        Row row = context.getRow();
        if (row == null) {
            return;
        }
        if (TenantWrites.isTenantOriginated()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("ddns_operator_only"));
        }
        Row stored = StoredRows.of(Models.get(DynamicDnsNameModel.class), row);
        String wayToken = row.afterWrite(DynamicDnsNameModel.WAY, stored);
        if (wayToken == null || wayToken.isBlank()) {
            // A name written without a way is a dyndns2 one, as the column's default says.
            wayToken = DynamicDnsWays.DYNDNS2.token();
            row.set(DynamicDnsNameModel.WAY, wayToken);
        }
        DynamicDnsReporter way = DynamicDnsWays.byToken(wayToken);
        if (way == null) {
            throw Violations.ofField(DynamicDnsNameModel.WAY.getName(), wayToken,
                HohenheimMicrocopy.VIOLATIONS.of("ddns_way_unknown").withArg("way", String.valueOf(wayToken)));
        }
        String typed = row.afterWrite(DynamicDnsNameModel.HOSTNAME, stored);
        if (typed != null) {
            String name = Hostnames.stripTrailingDots(BlastString.lower(typed.trim()));
            if (!Hostnames.isValidHostname(name)) {
                throw Violations.ofField(DynamicDnsNameModel.HOSTNAME.getName(), typed,
                    HohenheimMicrocopy.VIOLATIONS.of("ddns_hostname_invalid").withArg("name", typed));
            }
            row.set(DynamicDnsNameModel.HOSTNAME, name);
        }
        String url = row.afterWrite(DynamicDnsNameModel.UPDATE_URL, stored);
        if (url != null) {
            row.set(DynamicDnsNameModel.UPDATE_URL, url.trim());
            if (!acceptable(url.trim())) {
                // The refusal names the address shortened: one typed into it may hold its token.
                throw Violations.ofField(DynamicDnsNameModel.UPDATE_URL.getName(), null,
                    HohenheimMicrocopy.VIOLATIONS.of("ddns_update_url_invalid")
                        .withArg("url", DynamicDnsWays.shortened(url.trim())));
            }
        }
        // The column is NOT NULL (DynamicDnsNameModel.TOKEN): a way without a token stores the empty one.
        if (row.afterWrite(DynamicDnsNameModel.TOKEN, stored) == null) {
            row.set(DynamicDnsNameModel.TOKEN, "");
        }
        way.judge(row);
        Integer serverId = row.afterWrite(DynamicDnsNameModel.SERVER_ID, stored);
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        if (server == null) {
            throw Violations.ofField(DynamicDnsNameModel.SERVER_ID.getName(), serverId,
                HohenheimMicrocopy.VIOLATIONS.of("ddns_no_server"));
        }
        if (!LocalNetworks.onLocalMachine(server)) {
            throw Violations.ofField(DynamicDnsNameModel.SERVER_ID.getName(), serverId,
                HohenheimMicrocopy.VIOLATIONS.of("ddns_server_remote")
                    .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))));
        }
        boolean changed = false;
        for (var setting : DynamicDnsNameModel.SETTINGS) {
            changed |= row.changes(setting, stored);
        }
        if (stored != null && changed) {
            row.set(DynamicDnsNameModel.LAST_ANSWER, null);
            row.set(DynamicDnsNameModel.ANSWERED_AT, null);
            row.set(DynamicDnsNameModel.ADDRESS, null);
            row.set(DynamicDnsNameModel.CONFIRMED_AT, null);
            row.set(DynamicDnsNameModel.UNCONFIRMED_SINCE, null);
            row.set(DynamicDnsNameModel.FAILURE, null);
            row.set(DynamicDnsNameModel.ATTEMPTS, 0);
            row.set(DynamicDnsNameModel.NEXT_AT, null);
        }
    }

    /** @return whether an update address is an absolute https address of a host, with no credentials or fragment */
    private static boolean acceptable(@NonNull String url) {
        try {
            URI uri = new URI(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getRawUserInfo() == null
                && uri.getRawFragment() == null;
        } catch (Exception unparsed) {
            return false;
        }
    }

    /** @return the interval between two reports of a confirmed name: the setting, never below {@link #FLOOR} */
    public static @NonNull Duration interval() {
        Duration set = Duration.ofMinutes(HohenheimSettings.positiveOrDefault(
            HohenheimSettings.Dns.DYNAMIC_DNS_INTERVAL_MINUTES));
        return set.compareTo(FLOOR) < 0 ? FLOOR : set;
    }

    /**
     * Reports every name of this machine's servers that is due: never reported, its interval or its wait over, and not
     * stopped by a refusing answer. Each report is one item of the batch; its outcome is the name's state.
     */
    public static @NonNull TaskBatch keep() {
        TaskBatch batch = new TaskBatch();
        Instant now = Now.instant();
        for (Row name : onThisMachine()) {
            if (!due(name, now)) {
                continue;
            }
            report(name);
            batch.succeeded();
        }
        return batch;
    }

    /** @return every name whose server runs on this machine, its servers read in one query */
    private static @NonNull List<Row> onThisMachine() {
        List<Row> names = Models.get(DynamicDnsNameModel.class).find().all();
        Set<Integer> serverIds = new HashSet<>();
        for (Row name : names) {
            serverIds.add(name.get(DynamicDnsNameModel.SERVER_ID));
        }
        if (serverIds.isEmpty()) {
            return List.of();
        }
        Set<Integer> local = new HashSet<>();
        for (Row server : Models.get(HostModel.class).find().where(HostModel.ID.in(serverIds)).all()) {
            if (LocalNetworks.onLocalMachine(server)) {
                local.add(server.get(HostModel.ID));
            }
        }
        return names.stream().filter(name -> local.contains(name.get(DynamicDnsNameModel.SERVER_ID))).toList();
    }

    /** @return whether a name's next report is due at {@code now} */
    static boolean due(@NonNull Row name, @NonNull Instant now) {
        if (stopped(name)) {
            return false;
        }
        Instant next = name.get(DynamicDnsNameModel.NEXT_AT);
        return next == null || !now.isBefore(next);
    }

    /**
     * @return whether the name is stopped until a person changes what it names: by a refusing answer, or by a way this
     *         server does not carry out
     */
    public static boolean stopped(@NonNull Row name) {
        DynamicDnsReporter way = DynamicDnsWays.of(name);
        return way == null || way.thenOf(name.get(DynamicDnsNameModel.LAST_ANSWER)) == DynamicDnsService.Then.STOP;
    }

    /**
     * What one report established: the answer and the address it named, or why there was none.
     *
     * @param answer  the answer as its way words it, null when none it recognises came
     * @param then    what the client does after it, null with no answer
     * @param address the address the answer named, null for none
     * @param failure why no answer came, null when one did
     */
    public record Report(@Nullable String answer, DynamicDnsService.@Nullable Then then, @Nullable String address,
                         @Nullable String failure) {
    }

    /**
     * Reports one name now and writes what it established on it; a name whose settings changed meanwhile keeps the
     * fresh start that change gave it.
     *
     * @return what the report established
     */
    public static @NonNull Report report(@NonNull Row name) {
        Report report = ask(name);
        DynamicDnsNameModel names = Models.get(DynamicDnsNameModel.class);
        Row fresh = names.findById(name.get(DynamicDnsNameModel.ID));
        if (fresh != null && sameSettings(fresh, name)) {
            names.save(judged(fresh, report, Now.instant()));
        }
        Blast.log("DNS: reported", name.get(DynamicDnsNameModel.HOSTNAME), "->", report.answer() != null
            ? report.answer() : "no answer: " + report.failure());
        return report;
    }

    private static boolean sameSettings(@NonNull Row fresh, @NonNull Row reported) {
        for (var setting : DynamicDnsNameModel.SETTINGS) {
            if (!Objects.equals(fresh.get(setting), reported.get(setting))) {
                return false;
            }
        }
        return true;
    }

    /** @return the name with what the report established written on it, at {@code now} */
    static @NonNull Row judged(@NonNull Row name, @NonNull Report report, @NonNull Instant now) {
        Instant since = name.get(DynamicDnsNameModel.UNCONFIRMED_SINCE);
        Integer before = name.get(DynamicDnsNameModel.ATTEMPTS);
        int attempts = before == null ? 0 : before;
        if (report.answer() != null) {
            name.set(DynamicDnsNameModel.LAST_ANSWER, report.answer());
            name.set(DynamicDnsNameModel.ANSWERED_AT, now);
            name.set(DynamicDnsNameModel.FAILURE, null);
        } else {
            name.set(DynamicDnsNameModel.FAILURE, report.failure());
        }
        DynamicDnsService.Then then = report.then();
        if (then == DynamicDnsService.Then.CONFIRMED) {
            name.set(DynamicDnsNameModel.ADDRESS, report.address());
            name.set(DynamicDnsNameModel.CONFIRMED_AT, now);
            name.set(DynamicDnsNameModel.UNCONFIRMED_SINCE, null);
            name.set(DynamicDnsNameModel.ATTEMPTS, 0);
            name.set(DynamicDnsNameModel.NEXT_AT, now.plus(interval()));
            return name;
        }
        name.set(DynamicDnsNameModel.UNCONFIRMED_SINCE, since != null ? since : now);
        if (then == DynamicDnsService.Then.STOP) {
            name.set(DynamicDnsNameModel.ATTEMPTS, 0);
            name.set(DynamicDnsNameModel.NEXT_AT, null);
            return name;
        }
        attempts++;
        name.set(DynamicDnsNameModel.ATTEMPTS, attempts);
        name.set(DynamicDnsNameModel.NEXT_AT, now.plus(UNANSWERED.delayAfter(attempts,
            then == DynamicDnsService.Then.WAIT ? TROUBLE_WAIT : null)));
        return name;
    }

    /** @return what the update address answered this name's report, as its way reads it */
    static @NonNull Report ask(@NonNull Row name) {
        DynamicDnsReporter way = DynamicDnsWays.of(name);
        if (way == null) {
            return unanswered("no way of this server is " + name.get(DynamicDnsNameModel.WAY));
        }
        CheckFamily family = DnsRecordModel.TYPE_AAAA.equals(name.get(DynamicDnsNameModel.RECORD_TYPE))
            ? CheckFamily.IPV6 : CheckFamily.IPV4;
        FetchOutcome outcome = fetcher(family).fetch(way.request(name));
        return switch (outcome) {
            case FetchOutcome.Fetched fetched -> answered(way, fetched.status(),
                new String(fetched.body(), StandardCharsets.UTF_8), family);
            case FetchOutcome.Refused refused -> unanswered(refused.reason());
            case FetchOutcome.Redirected redirected -> unanswered("HTTP " + redirected.status()
                + ", a redirect, never followed");
            case FetchOutcome.Failed failed -> unanswered(failed.reason());
        };
    }

    /**
     * The fetcher of one report: https only, pinned to the update address's addresses of the family alone, the public
     * internet unless the host boot opens private networks to DNS peers, a redirect handed back and never followed.
     *
     * AIDEV-NOTE: built per report, never a static: the opt-in is a host-boot fact read when it is built (DnsPeerApi).
     */
    private static @NonNull PinnedFetcher fetcher(@NonNull CheckFamily family) {
        OutboundUrlGuard guard = OutboundUrlGuard.resolvingWith(
                host -> CheckAsker.ofFamily(CheckAsker.resolve(host), family),
                HohenheimSettings.Dns.PEER_ALLOW_PRIVATE_NETWORKS.policy())
            .forSchemes("https");
        return PinnedFetcher.builder(guard)
            .connectTimeout(CONNECT)
            .deadline(DEADLINE)
            .redirects(PinnedFetcher.Redirects.handBack())
            .userAgent("Hohenheim")
            .build();
    }

    /**
     * @return the answer the way recognises in the body, its address kept only when it is one of the family asked;
     *         unknown otherwise, with the status and the body's first line as why
     */
    static @NonNull Report answered(@NonNull DynamicDnsReporter way, int status, @NonNull String body,
                                    @NonNull CheckFamily family) {
        DynamicDnsReporter.Answer answer = way.read(status, body);
        if (answer == null) {
            String line = DynamicDnsWays.firstLine(body);
            return unanswered("HTTP " + status + (line.isEmpty() ? "" : ": " + line));
        }
        String said = answer.said();
        return new Report(said.length() > ANSWER_LENGTH ? said.substring(0, ANSWER_LENGTH) : said, answer.then(),
            addressOf(answer.address(), family), null);
    }

    /** @return the address an answer named in its canonical form, null for none or one of another family */
    private static @Nullable String addressOf(@Nullable String said, @NonNull CheckFamily family) {
        if (said == null || said.isBlank()) {
            return null;
        }
        byte[] parsed = IpRanges.parseLiteral(said.trim());
        if (parsed == null || (parsed.length == 16) != (family == CheckFamily.IPV6)) {
            return null;
        }
        return IpRanges.format(parsed);
    }

    private static @NonNull Report unanswered(@Nullable String why) {
        String failure = why == null || why.isBlank() ? "no answer" : why.strip();
        return new Report(null, null, null, failure.length() > FAILURE_LENGTH ? failure.substring(0, FAILURE_LENGTH)
            : failure);
    }

    /**
     * @return the name's update address as a list, the server's read and an alert show it: as its way shows it, and
     *         shortened for a way this server does not carry out
     */
    public static @NonNull String shownAddress(@NonNull Row name) {
        DynamicDnsReporter way = DynamicDnsWays.of(name);
        String url = String.valueOf((Object) name.get(DynamicDnsNameModel.UPDATE_URL));
        return way != null ? way.shownAddress(name) : DynamicDnsWays.shortened(url);
    }

    /**
     * @return what a name's state is, in words: stopped by an unknown way or a refusing answer, not confirmed since
     *         when and why, confirmed, or not yet
     */
    public static @NonNull Microcopy stateOf(@NonNull Row name) {
        DynamicDnsReporter way = DynamicDnsWays.of(name);
        if (way == null) {
            return HohenheimMicrocopy.SERVER.of("ddns_state_unknown_way")
                .withArg("way", String.valueOf((Object) name.get(DynamicDnsNameModel.WAY)));
        }
        String last = name.get(DynamicDnsNameModel.LAST_ANSWER);
        DynamicDnsService.Then then = way.thenOf(last);
        Instant since = name.get(DynamicDnsNameModel.UNCONFIRMED_SINCE);
        Instant confirmed = name.get(DynamicDnsNameModel.CONFIRMED_AT);
        String address = name.get(DynamicDnsNameModel.ADDRESS);
        if (last != null && then == DynamicDnsService.Then.STOP) {
            return HohenheimMicrocopy.SERVER.of("ddns_state_stopped").withArg("answer", last)
                .withArg("reason", way.reasonOf(last));
        }
        if (since != null) {
            Microcopy reason = last != null && name.get(DynamicDnsNameModel.FAILURE) == null ? way.reasonOf(last)
                : HohenheimMicrocopy.SERVER.of("ddns_reason_unanswered").withArg("failure",
                    Objects.requireNonNullElse(name.get(DynamicDnsNameModel.FAILURE), ""));
            Instant next = name.get(DynamicDnsNameModel.NEXT_AT);
            return HohenheimMicrocopy.SERVER.of("ddns_state_unconfirmed").withArg("since", since)
                .withArg("reason", reason).withArg("next", next != null ? next : Now.instant());
        }
        if (confirmed != null && last != null) {
            return address == null
                ? HohenheimMicrocopy.SERVER.of("ddns_state_confirmed_unnamed").withArg("at", confirmed)
                    .withArg("answer", last)
                : HohenheimMicrocopy.SERVER.of("ddns_state_confirmed").withArg("at", confirmed)
                    .withArg("answer", last).withArg("address", address);
        }
        return HohenheimMicrocopy.SERVER.of("ddns_state_waiting");
    }

    /**
     * @return the names of this machine's servers that need a person: one stopped by a refusing answer or an unknown
     *         way, or one not confirmed for longer than {@link #NOT_CONFIRMED_AFTER}
     */
    public static @NonNull List<Row> needingAttention() {
        Instant before = Now.instant().minus(NOT_CONFIRMED_AFTER);
        return onThisMachine().stream().filter(name -> {
            Instant since = name.get(DynamicDnsNameModel.UNCONFIRMED_SINCE);
            return stopped(name) || (since != null && since.isBefore(before));
        }).toList();
    }
}
