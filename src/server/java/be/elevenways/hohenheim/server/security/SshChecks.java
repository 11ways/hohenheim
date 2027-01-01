package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.SshFound;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SshCheckModel;
import be.elevenways.hohenheim.model.SshProgramModel;
import be.elevenways.hohenheim.model.SshRecorderModel;
import be.elevenways.hohenheim.model.SshSignInModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.platform.PlatformSeam;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.protoblast.common.value.Money;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.ai.common.AiSettings;
import be.elevenways.zenit.ai.common.model.InferenceMoney;
import be.elevenways.zenit.ai.server.decision.DecisionLane;
import be.elevenways.zenit.ai.server.decision.DecisionQuestion;
import be.elevenways.zenit.ai.server.usage.AiUsage;
import be.elevenways.zenit.ai.server.usage.CostBound;
import be.elevenways.zenit.ai.server.usage.SpendCeilings;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.setting.SettingsRule;
import be.elevenways.zenit.common.time.OfficeZone;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The look a model takes afterwards at what was started after an SSH sign-in, a whole stretch of work at a time: what was
 * started in one sign-in since the last look, closed by a quiet minute, the sign-out, {@link #LONGEST} or
 * {@link #MOST_LINES}. It stands in nobody's way: nothing waits for it and nothing is done on its word.
 *
 * AIDEV-NOTE: it says what it has established alone. No answer in time, a failing model, one that does not say how sure it
 * is, a day's budget used up: each leaves a sign-in "not checked yet" or "could not be checked", never fine. What was
 * started before the check was on is never said to be fine either (it has no {@link SshProgramModel#FOUND}).
 *
 * AIDEV-NOTE: it tells nobody while {@link HohenheimSettings.Security#SSH_CHECK_TELLS} is off, as it is at first, and
 * nothing but a person switches that on.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public final class SshChecks implements SpendCeilings {

    public static final SshChecks INSTANCE = new SshChecks();

    /** The lane the questions go through; the catalog's in production (HohenheimAi), a test's own in a test. */
    public static final PlatformSeam<DecisionLane> LANE = PlatformSeam.withDefault(DecisionLane.class,
        DecisionLane.unavailable("SSH sign-ins", "no model is wired here"));

    /** How long the looks are silent before a person is asked to judge them. */
    public static final Duration SILENT_FOR = Duration.ofDays(14);

    static final int MOST_LINES = 40;
    private static final int MOST_TEXT = 24_000;
    private static final int MOST_BEFORE = 10;
    private static final Duration QUIET = Duration.ofMinutes(1);
    private static final Duration LONGEST = Duration.ofMinutes(5);
    private static final Duration GIVEN_UP_AFTER = Duration.ofHours(48);
    private static final List<Duration> AGAIN = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15),
        Duration.ofHours(1));
    private static final int FAILURES_IN_A_ROW = 3;
    private static final Duration REST = Duration.ofMinutes(10);
    private static final int MOST_WAITING = 500;

    private static final Identifier SPENT_ON = HohenheimIds.id("ssh_check");
    private static final Identifier DAY = HohenheimIds.id("ssh_check_day");
    private static final UUID ALL_LOOKS = Uuids.v5(new UUID(0, 0), SPENT_ON.toString());

    /** What the looks are charged to on the ledger of the models. */
    public static final AiUsage.Subject SUBJECT = new AiUsage.Subject(SPENT_ON, ALL_LOOKS);

    /** The budget is an amount in the currency of the prices: under any other, or none, no cap could be kept. */
    public static final SettingsRule BUDGET_IS_MONEY = SettingsRule.named("hohenheim_ssh_check_budget")
        .reads(HohenheimSettings.Security.SSH_CHECK_BUDGET)
        .check(proposed -> budgetOf(proposed.get(HohenheimSettings.Security.SSH_CHECK_BUDGET)) != null ? null
            : "security.ssh_check_budget is an amount of zero or more in " + InferenceMoney.CATALOG_CURRENCY)
        .says(AiSettings.BUDGET_CURRENCY.copy().withArg("currency", InferenceMoney.CATALOG_CURRENCY))
        .addTo(Zenit.SETTINGS_VALUES);

    private static final JobRunnerGroup.Member WORK =
        RuntimeJobs.GROUP.member("hh-ssh-checks", JobRunnerGroup.StopMode.CANCEL);

    /** Why what waits is not looked at now. */
    public enum Trouble {
        NO_MODEL, UNPRICED, COST_UNKNOWN, BUDGET, FAILING;

        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }
    }

    /** What the looks came to since the first of them. */
    public record Tally(@NonNull Instant since, @NonNull Map<SshFound, Long> found, long saidFine) {
    }

    /** How often a sign-in's look got no answer, and from when on it is asked again. */
    private record Failed(int times, @NonNull Instant again) {
    }

    private final AtomicBoolean running = new AtomicBoolean();
    private final Map<UUID, Failed> failed = new HashMap<>();
    private int failuresInARow;
    private Instant restsUntil = Instant.EPOCH;
    private volatile @Nullable Trouble trouble;

    private SshChecks() {
    }

    // -- who is judged, and for how much -----------------------------------------------------------------------------

    public static boolean on() {
        return HohenheimSettings.isOn(HohenheimSettings.Security.SSH_CHECK);
    }

    /**
     * @param server a linked server whose copy is kept here, null for this one
     * @return whether a model of this installation may look at what was started there: here, and on a server managed from
     *         here, which while it is kept to chosen people must have said so itself
     */
    public static boolean judges(@Nullable Row server) {
        return on() && (server == null || LinkedServers.roleOf(server) == LinkRole.MANAGES && (!ServerSight.kept(server)
            || Boolean.TRUE.equals(SshRecords.recorder(server.get(LinkedServerModel.ID)).get(SshRecorderModel.MAY_BE_CHECKED))));
    }

    private static @Nullable Money budgetOf(@Nullable String text) {
        Money budget = text == null || text.isBlank() ? null : AiSettings.budgetOf(text);
        return budget != null && budget.currency().equals(InferenceMoney.CATALOG_CURRENCY) ? budget : null;
    }

    /** @return the most the looks may cost in a day; nothing where the setting holds no amount */
    public static @NonNull Money budget() {
        Money set = budgetOf(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.SSH_CHECK_BUDGET));
        return set != null ? set : Money.parseFine("0 " + InferenceMoney.CATALOG_CURRENCY);
    }

    private static SpendCeilings.@NonNull Ceiling ceiling(@NonNull Instant at) {
        LocalDate day = LocalDate.ofInstant(at, OfficeZone.office());
        return new SpendCeilings.Ceiling(new AiUsage.Subject(DAY, Uuids.v5(ALL_LOOKS, day.toString())), budget());
    }

    @Override
    public @NonNull List<Ceiling> ceilingsOf(@NonNull PrincipalRef payer,
                                             AiUsage.@Nullable Subject subject, @NonNull Instant at) {
        return subject != null && subject.kind().equals(SPENT_ON) ? List.of(ceiling(at)) : List.of();
    }

    /** @return what the looks cost today, null where a call's cost could not be told */
    public static @Nullable Money spentToday() {
        return AiUsage.underCeiling(ceiling(Now.instant()));
    }

    /** @return why what waits is not looked at, null while nothing is in the way */
    public @Nullable Trouble trouble() {
        return on() ? this.trouble : null;
    }

    /** @return what the looks came to, null while there was none */
    public static @Nullable Tally tally() {
        SshCheckModel model = Models.get(SshCheckModel.class);
        Row first = model.find().orderBy(SshCheckModel.CHECKED_AT, SortOrder.ASC).first();
        if (first == null) {
            return null;
        }
        Map<SshFound, Long> found = new EnumMap<>(SshFound.class);
        for (SshFound each : SshFound.values()) {
            found.put(each, model.find().where(SshCheckModel.FOUND.eq(each.token())).count());
        }
        return new Tally(first.get(SshCheckModel.CHECKED_AT), found,
            model.find().where(SshCheckModel.SAID_FINE_AT.isNotNull()).count());
    }

    // -- the looks ---------------------------------------------------------------------------------------------------

    /** The minute's work: looks at every stretch that closed, beside everything else. */
    void wake(@NonNull Instant at) {
        if (!this.running.compareAndSet(false, true)) {
            return;
        }
        try {
            WORK.get().fireAndForget(() -> {
                try {
                    ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.SSH_CHECKS, () -> this.look(at));
                } catch (RuntimeException unlooked) {
                    Blast.log("SSH CHECKS: could not look at what was started -", unlooked.getMessage());
                } finally {
                    this.running.set(false);
                }
            });
        } catch (RuntimeException stopped) {
            this.running.set(false);
        }
    }

    /** Looks at every stretch that closed by now, what is new or changed a watched file first and then the oldest. */
    synchronized void look(@NonNull Instant at) {
        SshSignInModel model = Models.get(SshSignInModel.class);
        List<Row> waiting = new ArrayList<>(model.find().noCache().where(SshSignInModel.UNCHECKED_SINCE.isNotNull())
            .orderBy(SshSignInModel.UNCHECKED_SINCE, SortOrder.ASC).limit(MOST_WAITING).all());
        this.failed.keySet().retainAll(waiting.stream().map(row -> row.get(SshSignInModel.ID)).toList());
        waiting.sort(Comparator.comparing((Row row) -> row.get(SshSignInModel.NEWS).isEmpty() && row.get(SshSignInModel.FILES) == 0)
            .thenComparing(row -> row.get(SshSignInModel.UNCHECKED_SINCE)));
        if (waiting.isEmpty()) {
            this.trouble = null;
        }
        for (Row signIn : waiting) {
            try {
                this.lookThrough(signIn, at);
            } catch (RuntimeException unlooked) {
                // One that cannot be looked at keeps nobody else's waiting.
                Blast.log("SSH CHECKS: a sign-in could not be looked at -", unlooked.getMessage());
            }
        }
    }

    /**
     * Looks at each stretch of a sign-in that closed.
     *
     * AIDEV-NOTE: whether its server lets it be judged is asked before each stretch: that may be taken back meanwhile.
     */
    private void lookThrough(@NonNull Row signIn, @NonNull Instant at) {
        Row now = signIn;
        while (now != null && now.get(SshSignInModel.UNCHECKED_SINCE) != null && !Thread.currentThread().isInterrupted()) {
            UUID on = now.get(SshSignInModel.SERVER_ID);
            Row server = on == null ? null : LinkedServers.byId(on);
            if (on != null && server == null || !judges(server)) {
                this.letGo(now);
                return;
            }
            if (!this.lookAt(now, server, at)) {
                return;
            }
            now = signInOf(now.get(SshSignInModel.ID));
        }
    }

    /** What may not be looked at, any more, waits for nothing. */
    private void letGo(@NonNull Row signIn) {
        SshRecords.INSTANCE.changing(() -> {
            Row now = signInOf(signIn.get(SshSignInModel.ID));
            if (now != null) {
                if (now.get(SshSignInModel.UNCHECKED_SINCE) != null && !unchecked(now).isEmpty()) {
                    leftUnseen(now);
                }
                now.set(SshSignInModel.UNCHECKED_SINCE, null);
                Models.get(SshSignInModel.class).save(now);
            }
            return null;
        });
    }

    /** Something of a sign-in is not looked at: what was found fine of it until then no longer says anything of it all. */
    static void leftUnseen(@NonNull Row signIn) {
        SshFound found = SshFound.of(signIn.get(SshSignInModel.FOUND));
        if (found != null && found.good()) {
            signIn.set(SshSignInModel.FOUND, SshFound.UNKNOWN.token());
            signIn.set(SshSignInModel.FOUND_KIND, "unseen");
            signIn.set(SshSignInModel.FOUND_SURE, null);
        }
    }

    private static @Nullable Row signInOf(@NonNull UUID id) {
        return Models.get(SshSignInModel.class).find().noCache().where(SshSignInModel.ID.eq(id)).first();
    }

    /** @return the lines nobody looked at yet, in their order, at most one more than a stretch holds */
    private static @NonNull List<Row> unchecked(@NonNull Row signIn) {
        return Models.get(SshProgramModel.class).find().noCache().where(SshProgramModel.SIGN_IN_ID.eq(signIn.get(SshSignInModel.ID)))
            .and(SshProgramModel.FOUND.isNull()).and(SshProgramModel.FIRST_AT.gte(signIn.get(SshSignInModel.UNCHECKED_SINCE)))
            .orderBy(SshProgramModel.FIRST_AT, SortOrder.ASC).orderBy(SshProgramModel.SEQ, SortOrder.ASC)
            .limit(MOST_LINES + 1).all();
    }

    /** @return whether a stretch was settled, so that the next one of the same sign-in may have closed too */
    private boolean lookAt(@NonNull Row signIn, @Nullable Row server, @NonNull Instant at) {
        List<Row> lines = unchecked(signIn);
        if (lines.isEmpty()) {
            this.letGo(signIn);
            return false;
        }
        int fits = 0;
        int text = 0;
        while (fits < Math.min(lines.size(), MOST_LINES)
                && (fits == 0 || text + lines.get(fits).get(SshProgramModel.COMMAND).length() <= MOST_TEXT)) {
            text += lines.get(fits++).get(SshProgramModel.COMMAND).length();
        }
        boolean full = fits < lines.size();
        Instant first = lines.getFirst().get(SshProgramModel.FIRST_AT);
        if (!full && signIn.get(SshSignInModel.ENDED_AT) == null && signIn.get(SshSignInModel.LAST_AT).isAfter(at.minus(QUIET))
                && first.isAfter(at.minus(LONGEST))) {
            return false;
        }
        lines = List.copyOf(lines.subList(0, fits));
        Map<UUID, String> same = new HashMap<>();
        lines.forEach(line -> same.put(line.get(SshProgramModel.ID), sameOf(signIn, line)));
        Set<String> usual = usualOf(same.values());
        List<Row> sent = lines.stream().filter(line -> !usual.contains(same.get(line.get(SshProgramModel.ID)))).toList();
        if (sent.isEmpty()) {
            this.settle(signIn, server, lines, sent, same, new SshQuestions.Judged(SshFound.USUAL, null, null, null, Set.of()), null, at);
            return true;
        }
        SshQuestions.Judged late = new SshQuestions.Judged(SshFound.UNKNOWN, null, null, "late", Set.of());
        Failed before = this.failed.get(signIn.get(SshSignInModel.ID));
        if (this.restsUntil.isAfter(at) || before != null && before.again().isAfter(at)) {
            return this.givenUp(first, at) && this.settle(signIn, server, lines, sent, same, late, null, at);
        }
        DecisionLane lane = LANE.require();
        Map<String, DecisionQuestion> questions = SshQuestions.of(sent.size());
        String state = SshQuestions.state(signIn, earlier(signIn, first), sent, lines.size() - sent.size());
        Trouble inTheWay = !lane.isConfigured() ? Trouble.NO_MODEL : tooDear(lane.costOf(state, questions), at);
        if (inTheWay != null) {
            this.trouble = inTheWay;
            return this.givenUp(first, at) && this.settle(signIn, server, lines, sent, same, late, null, at);
        }
        DecisionLane.Outcome outcome = lane.consult(AccessContext.system(ExecutionIdentity.system(HohenheimSystemPurposes.SSH_CHECKS)),
            SUBJECT, state, questions, null);
        if (outcome instanceof DecisionLane.Outcome.Answered(var answer, var ignored)) {
            try {
                SshQuestions.Judged judged = SshQuestions.judged(answer, sent);
                this.failed.remove(signIn.get(SshSignInModel.ID));
                this.failuresInARow = 0;
                this.trouble = null;
                return this.settle(signIn, server, lines, sent, same, judged, answer.servedModel(), at);
            } catch (IllegalArgumentException unasked) {
                Blast.log("SSH CHECKS: the answer is none to what was asked -", unasked.getMessage());
            }
        }
        int times = before == null ? 1 : before.times() + 1;
        this.failed.put(signIn.get(SshSignInModel.ID), new Failed(times, at.plus(AGAIN.get(Math.min(times, AGAIN.size()) - 1))));
        if (++this.failuresInARow >= FAILURES_IN_A_ROW) {
            this.failuresInARow = 0;
            this.restsUntil = at.plus(REST);
            this.trouble = Trouble.FAILING;
        }
        return this.givenUp(first, at) && this.settle(signIn, server, lines, sent, same, late, null, at);
    }

    private boolean givenUp(@NonNull Instant first, @NonNull Instant at) {
        return first.isBefore(at.minus(GIVEN_UP_AFTER));
    }

    /** @return what of the cost is in the way, null for nothing; no cap can be kept over a cost nobody can tell */
    private static @Nullable Trouble tooDear(@NonNull CostBound cost, @NonNull Instant at) {
        return switch (cost) {
            case CostBound.OnPlan ignored -> null;
            case CostBound.Unbounded ignored -> Trouble.UNPRICED;
            case CostBound.Priced(Money amount) -> {
                Money spent = AiUsage.underCeiling(ceiling(at));
                yield !amount.currency().equals(InferenceMoney.CATALOG_CURRENCY) ? Trouble.UNPRICED
                    : spent == null ? Trouble.COST_UNKNOWN : spent.plus(amount).compareTo(budget()) > 0 ? Trouble.BUDGET : null;
            }
        };
    }

    private static @NonNull List<Row> earlier(@NonNull Row signIn, @NonNull Instant first) {
        List<Row> before = new ArrayList<>(Models.get(SshProgramModel.class).find().noCache()
            .where(SshProgramModel.SIGN_IN_ID.eq(signIn.get(SshSignInModel.ID))).and(SshProgramModel.FOUND.isNotNull())
            .and(SshProgramModel.FIRST_AT.lte(first)).orderBy(SshProgramModel.FIRST_AT, SortOrder.DESC)
            .orderBy(SshProgramModel.SEQ, SortOrder.DESC).limit(MOST_BEFORE).all());
        return before.reversed().stream().filter(line -> line.get(SshProgramModel.COMMAND).length() <= MOST_TEXT / MOST_BEFORE).toList();
    }

    /**
     * AIDEV-NOTE: only a whole line of a known key is ever the same as another: what was cut at recording, a watched file
     * and a sign-in by anything but a key are judged each time.
     */
    private static @Nullable String sameOf(@NonNull Row signIn, @NonNull Row line) {
        String way = signIn.get(SshSignInModel.WAY);
        String command = line.get(SshProgramModel.COMMAND);
        if (!way.startsWith("SHA256:") || !SshRecords.Kind.PROGRAM.token().equals(line.get(SshProgramModel.KIND))
                || command.contains("\u2026")) {
            return null;
        }
        return DigestAlgorithm.SHA_256.hex(String.join("\n", String.valueOf((Object) signIn.get(SshSignInModel.SERVER_ID)), way,
            signIn.get(SshSignInModel.ACCOUNT), line.get(SshProgramModel.RAN_AS), command).getBytes(StandardCharsets.UTF_8));
    }

    private static @NonNull Set<String> usualOf(@NonNull Collection<@Nullable String> same) {
        List<String> asked = same.stream().filter(Objects::nonNull).distinct().toList();
        Set<String> usual = new HashSet<>();
        if (!asked.isEmpty()) {
            Models.get(SshProgramModel.class).find().noCache().where(SshProgramModel.SAME.in(asked))
                .and(SshProgramModel.FOUND.in(List.of(SshFound.FINE.token(), SshFound.USUAL.token()))).all()
                .forEach(line -> usual.add(line.get(SshProgramModel.SAME)));
        }
        return usual;
    }

    /** Keeps what a look came to, on the look, its lines and its sign-in, and tells of it where that is asked for. */
    private boolean settle(@NonNull Row signIn, @Nullable Row server, @NonNull List<Row> lines, @NonNull List<Row> sent,
                           @NonNull Map<UUID, @Nullable String> same, SshQuestions.@NonNull Judged judged,
                           @Nullable String servedModel, @NonNull Instant at) {
        Set<UUID> pointed = new HashSet<>();
        judged.points().forEach(place -> pointed.add(sent.get(place).get(SshProgramModel.ID)));
        Set<UUID> asked = new HashSet<>();
        sent.forEach(line -> asked.add(line.get(SshProgramModel.ID)));
        Row told = SshRecords.INSTANCE.changing(() -> {
            SshProgramModel programs = Models.get(SshProgramModel.class);
            List<Row> now = programs.find().noCache().where(SshProgramModel.ID.in(lines.stream()
                .map(line -> line.get(SshProgramModel.ID)).toList())).all();
            // A key of one command may have moved its lines into the row of its day meanwhile.
            Row of = now.isEmpty() ? null : signInOf(now.getFirst().get(SshProgramModel.SIGN_IN_ID));
            if (of == null) {
                return null;
            }
            for (Row line : now) {
                UUID id = line.get(SshProgramModel.ID);
                line.set(SshProgramModel.FOUND, (asked.contains(id) ? judged.found() : SshFound.USUAL).token());
                line.set(SshProgramModel.POINTS, pointed.contains(id));
                line.set(SshProgramModel.SAME, same.get(id));
                programs.save(line);
            }
            Row check = Models.get(SshCheckModel.class).createEmptyRow();
            check.set(SshCheckModel.SERVER_ID, of.get(SshSignInModel.SERVER_ID));
            check.set(SshCheckModel.SIGN_IN_ID, of.get(SshSignInModel.ID));
            check.set(SshCheckModel.FIRST_AT, lines.getFirst().get(SshProgramModel.FIRST_AT));
            check.set(SshCheckModel.LAST_AT, lines.getLast().get(SshProgramModel.FIRST_AT));
            check.set(SshCheckModel.SENT, "late".equals(judged.why()) ? 0 : sent.size());
            check.set(SshCheckModel.USUAL, lines.size() - sent.size());
            check.set(SshCheckModel.FOUND, judged.found().token());
            check.set(SshCheckModel.KIND, judged.kind() == null ? null : judged.kind().id().getPath());
            check.set(SshCheckModel.SURE, judged.sure());
            check.set(SshCheckModel.WHY, judged.why());
            check.set(SshCheckModel.MODEL, servedModel);
            check.set(SshCheckModel.CHECKED_AT, at);
            Models.get(SshCheckModel.class).save(check);
            return this.onSignIn(of, judged, at);
        });
        if (told != null) {
            tell(told, server, judged);
        }
        return true;
    }

    /** @return the sign-in where its administrators are to be told of it now, null for not */
    private @Nullable Row onSignIn(@NonNull Row signIn, SshQuestions.@NonNull Judged judged, @NonNull Instant at) {
        SshFound before = SshFound.of(signIn.get(SshSignInModel.FOUND));
        if (judged.found().good() && signIn.get(SshSignInModel.NOT_KEPT) > 0) {
            judged = new SshQuestions.Judged(SshFound.UNKNOWN, null, null, "unseen", Set.of());
        } else if (before == null && signIn.get(SshSignInModel.SAID_FINE_AT) == null && judged.found().good()
                && Models.get(SshProgramModel.class).find().where(SshProgramModel.SIGN_IN_ID.eq(signIn.get(SshSignInModel.ID)))
                    .and(SshProgramModel.FOUND.isNull()).and(SshProgramModel.FIRST_AT.lt(signIn.get(SshSignInModel.UNCHECKED_SINCE)))
                    .first() != null) {
            judged = new SshQuestions.Judged(SshFound.UNKNOWN, null, null, "before", Set.of());
        }
        if (!judged.found().good()) {
            // What a person called fine was what was found until then.
            before = signIn.get(SshSignInModel.SAID_FINE_AT) == null ? before : null;
            signIn.set(SshSignInModel.SAID_FINE_AT, null);
            signIn.set(SshSignInModel.SAID_FINE_BY, null);
        }
        if (before == null || judged.found().compareTo(before) > 0) {
            signIn.set(SshSignInModel.FOUND, judged.found().token());
            signIn.set(SshSignInModel.FOUND_KIND, judged.kind() == null ? judged.why() : judged.kind().id().getPath());
            signIn.set(SshSignInModel.FOUND_SURE, judged.sure());
        }
        List<Row> left = unchecked(signIn);
        signIn.set(SshSignInModel.UNCHECKED_SINCE, left.isEmpty() ? null : left.getFirst().get(SshProgramModel.FIRST_AT));
        boolean tells = judged.found() == SshFound.ALARM && signIn.get(SshSignInModel.FOUND_TOLD_AT) == null
            && HohenheimSettings.isOn(HohenheimSettings.Security.SSH_CHECK_TELLS);
        if (tells) {
            signIn.set(SshSignInModel.FOUND_TOLD_AT, at);
        }
        Models.get(SshSignInModel.class).save(signIn);
        return tells ? signIn : null;
    }

    // -- people ------------------------------------------------------------------------------------------------------

    /**
     * A person says that what was found in a sign-in is fine: what was started in it is usual for its key there from now
     * on. What the model found stays readable beside it.
     */
    public static void saidFine(@NonNull UUID signIn, @NonNull String who) {
        Instant at = Now.instant();
        SshRecords.INSTANCE.changing(() -> {
            Row now = signInOf(signIn);
            if (now == null) {
                return null;
            }
            now.set(SshSignInModel.SAID_FINE_AT, at);
            now.set(SshSignInModel.SAID_FINE_BY, who.substring(0, Math.min(who.length(), 255)));
            Models.get(SshSignInModel.class).save(now);
            SshProgramModel programs = Models.get(SshProgramModel.class);
            for (Row line : programs.find().noCache().where(SshProgramModel.SIGN_IN_ID.eq(signIn))
                    .and(SshProgramModel.FOUND.in(List.of(SshFound.UNKNOWN.token(), SshFound.LOOK.token(), SshFound.ALARM.token()))).all()) {
                line.set(SshProgramModel.FOUND, SshFound.FINE.token());
                programs.save(line);
            }
            SshCheckModel checks = Models.get(SshCheckModel.class);
            for (Row check : checks.find().noCache().where(SshCheckModel.SIGN_IN_ID.eq(signIn)).and(SshCheckModel.SAID_FINE_AT.isNull())
                    .and(Criteria.or(SshCheckModel.FOUND.eq(SshFound.LOOK.token()), SshCheckModel.FOUND.eq(SshFound.ALARM.token()))).all()) {
                check.set(SshCheckModel.SAID_FINE_AT, at);
                checks.save(check);
            }
            return null;
        });
    }

    /** @return what was found in a sign-in, as a sentence in the reader's words; null for nothing to say */
    public static @Nullable Microcopy reason(@NonNull Row signIn) {
        String kind = signIn.get(SshSignInModel.FOUND_KIND);
        SshWorkKinds.Kind known = SshWorkKinds.of(kind);
        SshFound found = SshFound.of(signIn.get(SshSignInModel.FOUND));
        return found == null || found.good() ? null : known != null ? known.words()
            : HohenheimMicrocopy.SSH_SIGN_IN.of(kind == null ? "why_unsure" : "why_" + kind);
    }

    /** @return the page of a sign-in with what was started in it */
    public static @NonNull String urlOf(@NonNull UUID signIn) {
        return CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.SSH_SIGN_INS, signIn,
            HohenheimSlugs.SSH_PROGRAMS).toUrl();
    }

    private static void tell(@NonNull Row signIn, @Nullable Row server, SshQuestions.@NonNull Judged judged) {
        SshWorkKinds.Kind kind = Objects.requireNonNull(judged.kind(), "an alarm has its kind");
        Microcopy title = HohenheimMicrocopy.ALERT.of("ssh_check_alarm")
            .withArg("server", server == null ? LinkedServers.ownName() : server.get(LinkedServerModel.NAME))
            .withArg("account", signIn.get(SshSignInModel.ACCOUNT)).withArg("what", kind.shortly());
        Microcopy message = Microcopy.sentences(List.of(kind.words(),
            HohenheimMicrocopy.SSH_SIGN_IN.of("check_sure").withArg("sure", judged.sure()),
            HohenheimMicrocopy.SSH_SIGN_IN.of("check_started").withArg("count", signIn.get(SshSignInModel.STARTED))
                .withArg("at", signIn.get(SshSignInModel.SIGNED_IN_AT))));
        String about = Alerts.about(SshSignInModel.MODEL_ID, signIn.get(SshSignInModel.ID));
        if (server == null) {
            Alerts.trySend(NotificationEvents.SSH_CHECK_ALARM, about, title, message, urlOf(signIn.get(SshSignInModel.ID)));
        } else {
            Alerts.trySendOf(List.of(server), NotificationEvents.LINKED_SERVER_SSH_CHECK_ALARM, about, title, message, urlOf(signIn.get(SshSignInModel.ID)));
        }
    }

    /** A test's clean start. */
    synchronized void forgetThisRun() {
        this.failed.clear();
        this.failuresInARow = 0;
        this.restsUntil = Instant.EPOCH;
        this.trouble = null;
    }
}
