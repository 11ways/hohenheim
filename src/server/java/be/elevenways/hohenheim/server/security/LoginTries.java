package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.traffic.StoppedVisitors;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.hohenheim.server.host.SshPasswords;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.spamservice.client.FailedLogins;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.security.SecurityEvents;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The logins that failed at this server's own SSH and, for a name nobody has or as a whole connection, at Hohenheim's
 * own SSH port, by address, and the ban or the pause they earn at the very try that earns it ({@link FailedLogins}).
 * Each try is told to the spam service too, which adds up every server's ({@link SharedVerdicts}).
 *
 * AIDEV-NOTE: nothing is stored of a try. sshd's journal holds its own, which {@link SshAuthWatcher} reads back at each
 * start, and those of the last {@link FailedLogins#DAYS} days count; a name nobody has at SFTP earned a pause, whose
 * ban is stored ({@link #boot}). A connection there that failed under a name that exists is forgotten with a restart,
 * by this server alone. What is read of before the start only counts: no address is banned before it tries again, so a
 * restart bans nobody by itself.
 *
 * AIDEV-NOTE: nobody is judged before it is known who signed in here lately; an address that tried meanwhile is judged
 * then ({@link #signInsKnown()}).
 *
 * @author Jelle De Loecker
 * @since  0.13.0
 */
final class LoginTries {

    static final LoginTries INSTANCE = new LoginTries(BanService.INSTANCE,
        () -> SshAuthWatcher.INSTANCE.knowsThePast(), SshPasswords::refusedHereSince);

    private static final Duration COUNTED = Duration.ofDays(FailedLogins.DAYS);

    /** Past what sshd leaves a connection to sign in: a port seen again later is another connection. */
    private static final long CONNECTION_AGE_MS = Duration.ofMinutes(10).toMillis();

    /** The tries remembered of one address: past those that ban, whoever is spared has more. */
    private static final int KEPT = 16;

    /** The addresses remembered at once, some twenty times what failed in a week. */
    private static final int MOST_ADDRESSES = 50_000;

    /** One connection that asked to sign in. */
    private static final class Try {

        private final long at;

        /** The client's port, null where no journal line can speak of this try again. */
        private final @Nullable String port;

        /** Whether only a stored ban tells of it: where the journal holds the try behind that ban, that one counts. */
        private final boolean ofABan;

        /** Whether something of it was refused: a refused key alone may be followed by the right one. */
        private boolean failed;

        /** Whether it signed in after all, so it is no failed login, whatever is read of it later. */
        private boolean gotIn;
        private boolean unknownName;

        /** Whether a password was refused: nobody's who may sign in, where and while none is accepted. */
        private boolean password;

        /** Whether sshd broke it off after as many refusals as it allows. */
        private boolean usedUp;

        private Try(long at, @Nullable String port, boolean ofABan) {
            this.at = at;
            this.port = port;
            this.ofABan = ofABan;
        }

        private boolean counts() {
            return this.failed && !this.gotIn;
        }

        /** @param refusedSince since when this server accepts no password, null while it may */
        private boolean isNobodys(@Nullable Instant refusedSince) {
            return this.unknownName
                || this.password && refusedSince != null && this.at >= refusedSince.toEpochMilli();
        }

        /** One the journal tells nothing of: at Hohenheim's own SSH port. */
        private static @NonNull Try failedAtOurPort(long at, boolean unknownName, boolean ofABan) {
            Try one = new Try(at, null, ofABan);
            one.failed = true;
            one.unknownName = unknownName;
            return one;
        }
    }

    private final BanService bans;
    private final BooleanSupplier signInsKnown;
    private final Supplier<@Nullable Instant> passwordsRefusedSince;

    /** By address (IPv6: its /64), the address first seen longest ago first; guarded by this object's monitor. */
    private final Map<String, List<Try>> tries = new LinkedHashMap<>();

    /** Who tried before it was known who signed in here, by the same key; guarded by this object's monitor. */
    private final Map<String, String> waiting = new LinkedHashMap<>();

    /**
     * @param signInsKnown          whether it is known who signed in at this server's SSH before it started watching
     * @param passwordsRefusedSince since when this server's own SSH accepts no password at all, null while it may
     */
    LoginTries(@NonNull BanService bans, @NonNull BooleanSupplier signInsKnown,
               @NonNull Supplier<@Nullable Instant> passwordsRefusedSince) {
        this.bans = bans;
        this.signInsKnown = signInsKnown;
        this.passwordsRefusedSince = passwordsRefusedSince;
    }

    /** Remembers the names nobody has that were tried before the start and closed SSH for their address. */
    void boot() {
        Instant oldest = Now.instant().minus(COUNTED);
        for (Row ban : Models.get(BanModel.class).find().noCache()
                .where(BanModel.EVENT_TYPE.eq(BanScope.SSH_UNKNOWN_NAME)).where(BanModel.LIFTED_AT.isNull())
                .where(BanModel.CREATED_AT.gt(oldest)).all()) {
            String actor = BanService.normalizeBanTarget(ban.get(BanModel.IP));
            if (actor != null) {
                synchronized (this) {
                    this.add(actor, Try.failedAtOurPort(ban.get(BanModel.CREATED_AT).toEpochMilli(), true, true));
                }
            }
        }
    }

    /**
     * Notes a line sshd wrote of a login that did not work.
     *
     * @param live whether it was written just now, so it may ban; false for one read back at the start
     */
    void failed(SshAuthLine.@NonNull Signal line, @NonNull Instant at, boolean live) {
        if (SecurityEventTypes.SSH_PROTOCOL_ABUSE.equals(line.eventType())) {
            return;   // no SSH at all, so no login
        }
        // An agent offers every key it holds, so of a name that exists one refused key says nothing yet.
        boolean failed = line.unknownName() || !SecurityEventTypes.SSH_PUBLICKEY_FAILED.equals(line.eventType());
        this.note(line.connection(), at, live, true, one -> {
            one.failed |= failed;
            one.unknownName |= line.unknownName();
            one.password |= SecurityEventTypes.SSH_PASSWORD_FAILED.equals(line.eventType());
            one.usedUp |= SecurityEventTypes.SSH_MAX_ATTEMPTS.equals(line.eventType());
        });
    }

    /** Notes that a connection left before it signed in: a failed login where a key of it was refused. */
    void left(SshAuthLine.@NonNull Connection connection, @NonNull Instant at, boolean live) {
        this.note(connection, at, live, false, one -> one.failed = true);
    }

    /** Notes that a connection signed in after all: what failed on it before was no failed login. */
    void gotIn(SshAuthLine.@NonNull Connection connection, @NonNull Instant at) {
        // Kept, not taken away: the journal of before the start may still tell of what failed on it.
        this.note(connection, at, false, true, one -> one.gotIn = true);
    }

    /**
     * Notes a connection to Hohenheim's own SSH port that failed; told once of a connection.
     *
     * @param unknownName whether it asked for an account nobody has
     */
    void failedOverSftp(@NonNull String ip, boolean unknownName) {
        String actor = isJudged(ip) ? ProtectedVisitors.keyOf(ip) : null;
        if (actor != null) {
            synchronized (this) {
                this.add(actor, Try.failedAtOurPort(Now.millis(), unknownName, false));
            }
            SecurityEvents.report(unknownName ? BanScope.SSH_UNKNOWN_NAME : BanScope.SSH_SERVER_LOGIN_FAILED, ip, null);
            StoppedVisitors.atSsh(ip, unknownName);
            this.judge(actor, ip, this.refusedSince());
        }
    }

    /** Judges who tried while it was not known yet who signed in here before. */
    void signInsKnown() {
        Map<String, String> tried;
        synchronized (this) {
            tried = new LinkedHashMap<>(this.waiting);
            this.waiting.clear();
        }
        Instant refusedSince = tried.isEmpty() ? null : this.refusedSince();
        tried.forEach((actor, ip) -> this.judge(actor, ip, refusedSince));
    }

    /** @return since when this server accepts no password; null, so one weighs as a wrong one, where that cannot be read */
    private @Nullable Instant refusedSince() {
        try {
            return this.passwordsRefusedSince.get();
        } catch (RuntimeException unread) {
            Blast.log("SSH WATCH: could not read whether this server accepts passwords -", unread);
            return null;
        }
    }

    /** @return whether an address can earn anything here: not one of this installation's own nor a verified crawler */
    private static boolean isJudged(@NonNull String ip) {
        return IpLiterals.isLiteral(ip) && !ProtectedVisitors.protects(ip)
            && !VisitorFacts.INSTANCE.isVerifiedAgent(ip);
    }

    private interface Change {
        void on(@NonNull Try one);
    }

    /** @param begins whether a connection nothing was noted of yet is a try from here on */
    private void note(SshAuthLine.@NonNull Connection connection, @NonNull Instant at, boolean live, boolean begins,
                      @NonNull Change change) {
        String ip = connection.ip();
        String actor = isJudged(ip) ? ProtectedVisitors.keyOf(ip) : null;
        if (actor == null) {
            return;
        }
        boolean told;
        boolean earnsMore;
        Try tried;
        synchronized (this) {
            Try one = this.find(actor, connection.port(), at.toEpochMilli());
            if (one == null) {
                if (!begins) {
                    return;
                }
                one = new Try(at.toEpochMilli(), connection.port(), false);
                this.add(actor, one);
            }
            boolean countedBefore = one.counts();
            boolean usedUpBefore = one.usedUp;
            change.on(one);
            told = one.counts() && !countedBefore;
            earnsMore = told || one.usedUp && !usedUpBefore;
            tried = one;
            if (!live && one.unknownName) {
                long moment = one.at;
                this.tries.get(actor).removeIf(other -> other.ofABan
                    && Math.abs(other.at - moment) <= CONNECTION_AGE_MS);
            }
        }
        if (!live || !earnsMore) {
            return;
        }
        Instant refusedSince = this.refusedSince();
        if (told) {
            String type;
            synchronized (this) {
                type = tried.unknownName ? BanScope.SSH_UNKNOWN_NAME
                    : tried.isNobodys(refusedSince) ? BanScope.SSH_PASSWORD_TRIED : BanScope.SSH_SERVER_LOGIN_FAILED;
            }
            SecurityEvents.report(type, ip, null);
            StoppedVisitors.atSsh(ip, BanScope.SSH_UNKNOWN_NAME.equals(type));
        }
        this.judge(actor, ip, refusedSince);
    }

    private @Nullable Try find(@NonNull String actor, @NonNull String port, long at) {
        return this.tries.getOrDefault(actor, List.of()).stream()
            .filter(one -> port.equals(one.port) && Math.abs(at - one.at) <= CONNECTION_AGE_MS).findFirst().orElse(null);
    }

    private void add(@NonNull String actor, @NonNull Try one) {
        List<Try> known = this.tries.computeIfAbsent(actor, key -> new ArrayList<>());
        long oldest = Now.millis() - COUNTED.toMillis();
        known.removeIf(other -> other.at <= oldest);
        if (known.size() >= KEPT) {
            // Connections that failed nothing yet go first, or many of them would push out what counts.
            known.remove(known.stream().min(Comparator.comparing(Try::counts)
                .thenComparingLong(other -> other.at)).orElseThrow());
        }
        known.add(one);
        if (this.tries.size() > MOST_ADDRESSES) {
            this.tries.remove(this.tries.keySet().iterator().next());
        }
    }

    /** Has the address banned or paused where its tries earned that; whoever is known is spared at the ban itself. */
    private void judge(@NonNull String actor, @NonNull String ip, @Nullable Instant refusedSince) {
        if (!HohenheimRoles.enabled(HohenheimRoles.Role.FIREWALL)) {
            return;
        }
        long total = 0;
        long unknownNames = 0;
        long nobodys = 0;
        long usedUp = 0;
        Try newest = null;
        synchronized (this) {
            if (!this.signInsKnown.getAsBoolean()) {
                if (this.waiting.size() < MOST_ADDRESSES) {
                    this.waiting.put(actor, ip);
                }
                return;
            }
            long oldest = Now.millis() - COUNTED.toMillis();
            for (Try one : this.tries.getOrDefault(actor, List.of())) {
                if (one.counts() && one.at > oldest) {
                    total++;
                    unknownNames += one.unknownName ? 1 : 0;
                    nobodys += one.isNobodys(refusedSince) ? 1 : 0;
                    usedUp += one.usedUp ? 1 : 0;
                    newest = newest == null || one.at >= newest.at ? one : newest;
                }
            }
        }
        FailedLogins.Earned earned = usedUp > 0 ? FailedLogins.Earned.A_BAN
            : FailedLogins.earnedBy(total, nobodys);
        switch (earned) {
            case NOTHING -> { }
            case A_PAUSE -> {
                // A try for a name that exists adds to the count; it does not close SSH again over the older one.
                if (newest.unknownName) {
                    this.ban(ip, BanScope.SSH_UNKNOWN_NAME, nobodys, false);
                } else if (newest.isNobodys(refusedSince)) {
                    this.ban(ip, BanScope.SSH_PASSWORD_TRIED, nobodys, false);
                }
            }
            case A_BAN -> {
                if (usedUp > 0) {
                    this.ban(ip, SecurityEventTypes.SSH_MAX_ATTEMPTS, usedUp, true);
                } else if (unknownNames == total) {
                    this.ban(ip, BanScope.SSH_UNKNOWN_NAME, unknownNames, true);
                } else if (unknownNames == 0 && nobodys == total) {
                    this.ban(ip, BanScope.SSH_PASSWORD_TRIED, nobodys, true);
                } else {
                    this.ban(ip, BanScope.SSH_SERVER_LOGIN_FAILED, total, true);
                }
            }
        }
    }

    private void ban(@NonNull String ip, @NonNull String type, long count, boolean whole) {
        this.bans.loginBan(ip, type, whole, HohenheimViolations.textOf(HohenheimSecurity.causeOf(type, (int) count)));
    }
}
