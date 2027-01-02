package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.cluster.LinkRole;
import be.elevenways.hohenheim.cluster.LinkState;
import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.hohenheim.model.SshProgramModel;
import be.elevenways.hohenheim.model.SshRecorderModel;
import be.elevenways.hohenheim.model.SshSignInModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.hohenheim.server.host.HeldSetting;
import be.elevenways.hohenheim.server.host.SshRecording.Standing;
import be.elevenways.hohenheim.server.security.SshRecords;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.LongField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hands what was started here after an SSH sign-in to another server, within a second, and takes what others hand over.
 * A managed server hands it to its master; a master to the linked server its settings name.
 *
 * AIDEV-NOTE: a server kept to chosen people hands over NOTHING while its own
 * {@code security.ssh_recording_sent_while_kept} is off: it asks first ({@code op} {@code ask}, no content), and an
 * answer that does not say is taken for kept. Root on the keeper reads what is stored there, whatever its pages hide.
 *
 * AIDEV-NOTE: each hand-over says whether a model of the keeper may look at it also while this server is kept to chosen
 * people ({@code may_be_checked}); what does not say so is taken for no.
 *
 * AIDEV-NOTE: the keeper says up to which change it has, so nothing about a hand-over is stored here and a keeper that
 * was away gets the rest, however much.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SshRecordLink {

    public static final SshRecordLink INSTANCE = new SshRecordLink();

    private static final int MOST_ROWS = 300;
    private static final int LONGEST_TEXT = 4_100;
    private static final long TOGETHER_MS = 400;
    private static final Duration AGAIN = Duration.ofSeconds(20);
    private static final Duration ASK_AGAIN = Duration.ofMinutes(10);

    /** After how long without a word a copy says nothing any more; its server says something each minute. */
    static final Duration SILENT_AFTER = Duration.ofMinutes(5);

    private static final JobRunnerGroup.Member WORK =
        RuntimeJobs.GROUP.member("hh-ssh-records", JobRunnerGroup.StopMode.CANCEL);

    private static final List<Field<?, ?>> OF_SIGN_IN = List.of(SshSignInModel.ID, SshSignInModel.SEQ,
        SshSignInModel.ACCOUNT, SshSignInModel.WAY, SshSignInModel.KEY_NAME, SshSignInModel.ADDRESS, SshSignInModel.NEWS,
        SshSignInModel.TIMES, SshSignInModel.SIGNED_IN_AT, SshSignInModel.LAST_AT, SshSignInModel.ENDED_AT,
        SshSignInModel.STARTED, SshSignInModel.FILES, SshSignInModel.NOT_KEPT);
    private static final List<Field<?, ?>> OF_PROGRAM = List.of(SshProgramModel.ID, SshProgramModel.SEQ,
        SshProgramModel.SIGN_IN_ID, SshProgramModel.KIND, SshProgramModel.RAN_AS, SshProgramModel.COMMAND,
        SshProgramModel.DIGEST, SshProgramModel.TIMES, SshProgramModel.FIRST_AT, SshProgramModel.LAST_AT);

    private final AtomicBoolean asked = new AtomicBoolean();
    private @Nullable UUID keeper;
    private long have;
    private boolean kept;
    /** What the keeper was last told of whether a model there may look at the copy. */
    private boolean toldMay;
    private Instant askedAt = Instant.EPOCH;
    private volatile Instant failedAt = Instant.EPOCH;

    /** Since when the server of each copy here answers without a break, as this process saw it. */
    private final Map<UUID, Instant> answering = new HashMap<>();

    private SshRecordLink() {
    }

    /**
     * Something changed: it leaves within a second, together with what comes right after it, or once a keeper that did
     * not answer is asked again.
     */
    public void wake() {
        if (!this.asked.compareAndSet(false, true)) {
            return;
        }
        long left = Duration.between(Now.instant(), this.failedAt.plus(AGAIN)).toMillis();
        WORK.get().schedule(() -> {
            this.asked.set(false);
            this.failedAt = Instant.EPOCH;
            try {
                ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.SSH_RECORDING, this::handOver);
            } catch (RuntimeException failed) {
                this.failedAt = Now.instant();
                Blast.log("SSH RECORDS: could not be handed over, and are again later -", failed.getMessage());
            }
            if (!this.failedAt.equals(Instant.EPOCH)) {
                this.wake();
            }
        }, Math.max(TOGETHER_MS, left));
    }

    /** Tries again where the server that keeps the copy was away when the recording here was switched off. */
    public void wakeWhereOwed() {
        if (SshRecords.recorder(null).get(SshRecorderModel.KEPT_ON) != null) {
            this.wake();
        }
    }

    /** @return the linked server that keeps this one's copy: its master, else the one its settings name; null for none */
    public static @Nullable Row keeperOf() {
        Row master = LinkedServers.master();
        if (master != null) {
            return LinkedServers.confirmed(master) ? master : null;
        }
        String named = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.SSH_RECORDING_KEEPER);
        // A server kept to chosen people is no keeper: naming it would show everybody here that it exists.
        return named == null || named.isBlank() ? null : LinkedServers.all().stream()
            .filter(server -> LinkedServers.roleOf(server) == LinkRole.MANAGES && !ServerSight.kept(server)
                && named.trim().equalsIgnoreCase(server.get(LinkedServerModel.NAME))).findFirst().orElse(null);
    }

    synchronized void handOver() {
        Row own = SshRecords.recorder(null);
        Standing standing = Standing.of(own.get(SshRecorderModel.STATE));
        Row to = standing == null || standing == Standing.OFF && own.get(SshRecorderModel.KEPT_ON) == null ? null : keeperOf();
        if (to == null) {
            SshRecords.INSTANCE.keptOn(null);
            this.keeper = null;
            return;
        }
        UUID id = to.get(LinkedServerModel.ID);
        // Said with the question too: once nothing is sent any more, that is the only word that still reaches the keeper.
        boolean may = HohenheimSettings.isOn(HohenheimSettings.Security.SSH_CHECK_WHILE_KEPT)
            && HohenheimSettings.isOn(HohenheimSettings.Security.SSH_RECORDING_SENT_WHILE_KEPT);
        if (!id.equals(this.keeper) || may != this.toldMay || !Now.instant().isBefore(this.askedAt.plus(ASK_AGAIN))) {
            Map<String, Object> answer = asked(to, Map.of("op", "ask", "may_be_checked", may));
            if (answer == null) {
                return;
            }
            this.kept = !Boolean.FALSE.equals(answer.get("kept"));
            this.have = answer.get("have") instanceof Number number ? number.longValue() : 0;
            this.keeper = id;
            this.toldMay = may;
            this.askedAt = Now.instant();
        }
        List<Row> rows;
        do {
            // A server that lets its master only look does not trust whoever runs that machine, and so neither its word
            // that it is not kept.
            if ((this.kept || MasterReach.onlyLooks())
                    && !HohenheimSettings.isOn(HohenheimSettings.Security.SSH_RECORDING_SENT_WHILE_KEPT)) {
                SshRecords.INSTANCE.keptOn(null);
                return;
            }
            rows = SshRecords.INSTANCE.after(this.have, MOST_ROWS);
            long last = rows.isEmpty() ? this.have : SshRecords.seqOf(rows.getLast());
            List<Map<String, Object>> signIns = new ArrayList<>();
            List<Map<String, Object>> programs = new ArrayList<>();
            for (Row row : rows) {
                boolean signIn = row.has(SshSignInModel.ACCOUNT);
                (signIn ? signIns : programs).add(told(row, signIn ? OF_SIGN_IN : OF_PROGRAM));
            }
            Map<String, Object> answer = asked(to, Map.of("op", "rows", "standing", standing.token(), "last", last,
                "sign_ins", signIns, "programs", programs,
                "may_be_checked", may));
            if (answer == null || !(answer.get("have") instanceof Number number)) {
                this.keeper = null;
                return;
            }
            this.have = number.longValue();
            this.kept = !Boolean.FALSE.equals(answer.get("kept"));
        } while (rows.size() == MOST_ROWS);
        SshRecords.INSTANCE.keptOn(standing == Standing.OFF ? null : to.get(LinkedServerModel.NAME));
        if (SshRecords.INSTANCE.holdsBack()) {
            this.wake();
        }
    }

    private @Nullable Map<String, Object> asked(@NonNull Row to, @NonNull Map<String, Object> body) {
        LinkCalls.Answer answer = LinkCalls.recorded(to.get(LinkedServerModel.BASE_URL), to.get(LinkedServerModel.LINK_KEY), body);
        if (answer instanceof LinkCalls.Answered(int status, Map<String, Object> said) && status == 200) {
            return said;
        }
        this.failedAt = Now.instant();
        return null;
    }

    private static @NonNull Map<String, Object> told(@NonNull Row row, @NonNull List<Field<?, ?>> fields) {
        Map<String, Object> told = new LinkedHashMap<>();
        for (Field<?, ?> field : fields) {
            Object value = row.get(field);
            told.put(field.getName(), value == null || value instanceof Number ? value : value.toString());
        }
        return told;
    }

    // -- the keeper's side -------------------------------------------------------------------------------------------

    /** @return the answer to a linked server's hand-over; null for one that cannot be read, of which nothing is kept */
    static @Nullable Map<String, Object> answer(@NonNull Row server, @NonNull Map<String, Object> body) {
        UUID id = server.get(LinkedServerModel.ID);
        if ("ask".equals(body.get("op"))) {
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SSH_RECORDING, () ->
                SshRecords.INSTANCE.mayBeChecked(id, Boolean.TRUE.equals(body.get("may_be_checked"))));
            return Map.of("kept", ServerSight.kept(server), "have", SshRecords.recorder(id).get(SshRecorderModel.HAVE));
        }
        Standing standing = Standing.of(body.get("standing"));
        if (!"rows".equals(body.get("op")) || standing == null || standing == Standing.SILENT
                || !(body.get("last") instanceof Number last)
                || !(body.get("sign_ins") instanceof List<?> signIns) || !(body.get("programs") instanceof List<?> programs)
                || signIns.size() + programs.size() > MOST_ROWS) {
            return null;
        }
        try {
            List<Row> readSignIns = signIns.stream().map(each -> read(SshSignInModel.class, OF_SIGN_IN, each)).toList();
            List<Row> readPrograms = programs.stream().map(each -> read(SshProgramModel.class, OF_PROGRAM, each)).toList();
            readSignIns.forEach(row -> row.set(SshSignInModel.RECORDED, true));
            readSignIns.forEach(row -> row.set(SshSignInModel.PROCESS, 0L));
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.SSH_RECORDING, () ->
                SshRecords.INSTANCE.copy(server, readSignIns, readPrograms, last.longValue(), standing,
                    Boolean.TRUE.equals(body.get("may_be_checked"))));
        } catch (IllegalArgumentException unreadable) {
            return null;
        }
        return Map.of("kept", ServerSight.kept(server), "have", SshRecords.recorder(id).get(SshRecorderModel.HAVE));
    }

    /** @throws IllegalArgumentException where a value is not of its field's kind */
    private static @NonNull Row read(@NonNull Class<? extends Model> model, @NonNull List<Field<?, ?>> fields,
                                     @Nullable Object told) {
        if (!(told instanceof Map<?, ?> values)) {
            throw new IllegalArgumentException("a row is an object");
        }
        Row row = Models.get(model).createEmptyRow();
        for (Field<?, ?> field : fields) {
            Object value = values.get(field.getName());
            Object read = value;
            if (value == null) {
                if (field != SshSignInModel.KEY_NAME && field != SshSignInModel.ENDED_AT) {
                    throw new IllegalArgumentException(field.getName() + " is missing");
                }
            } else if (field instanceof UuidField) {
                read = UUID.fromString(String.valueOf(value));
            } else if (field instanceof DateTimeField) {
                read = HeldSetting.instant(value);
                if (read == null) {
                    throw new IllegalArgumentException(field.getName() + " is no moment");
                }
            } else if (field instanceof IntegerField || field instanceof LongField) {
                if (!(value instanceof Number number) || number.longValue() < 0) {
                    throw new IllegalArgumentException(field.getName() + " is no count");
                }
                read = field instanceof LongField ? (Object) number.longValue() : (Object) Math.toIntExact(number.longValue());
            } else if (String.valueOf(value).length() > (field == SshProgramModel.COMMAND ? LONGEST_TEXT : 255)) {
                throw new IllegalArgumentException(field.getName() + " is too long");
            }
            row.set(field.getName(), read);
        }
        return row;
    }

    /**
     * Says of each copy whose server went quiet, while the link itself answers, that it says nothing any more. The time
     * the link was down, or this process was, is no silence of the recorder.
     */
    public void lookForSilence(@NonNull Instant at) {
        for (Row recorder : Models.get(SshRecorderModel.class).find().where(SshRecorderModel.SERVER_ID.isNotNull()).all()) {
            Instant heard = recorder.get(SshRecorderModel.HEARD_AT);
            Row server = LinkedServers.all().stream().filter(each -> recorder.get(SshRecorderModel.SERVER_ID)
                .equals(each.get(LinkedServerModel.ID))).findFirst().orElse(null);
            if (server == null || heard == null || LinkState.of(server) != LinkState.REACHABLE) {
                this.answering.remove(recorder.get(SshRecorderModel.SERVER_ID));
                continue;
            }
            Instant since = this.answering.computeIfAbsent(recorder.get(SshRecorderModel.SERVER_ID), each -> at);
            Standing before = Standing.of(recorder.get(SshRecorderModel.STATE));
            Instant quiet = at.minus(SILENT_AFTER);
            if (before != Standing.OFF && before != Standing.SILENT && heard.isBefore(quiet) && since.isBefore(quiet)) {
                SshRecords.tell(recorder, server, Standing.SILENT);
                Models.get(SshRecorderModel.class).save(recorder);
            }
        }
    }
}
