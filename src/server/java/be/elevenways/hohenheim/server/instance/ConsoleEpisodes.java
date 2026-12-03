package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceLogModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.peer.CarriedReads;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The console episodes an app's runtime kept (InstanceConsoleLogs writes them), as one read served where the app lives
 * (CarriedReads): its Console tab reads them through it on this server and on a master managing it alike, newest
 * first, with one episode's text when the page selects it.
 *
 * AIDEV-NOTE: the same gate as the live console (the console operation's own offer): the episodes are the same output.
 * They are redacted at ingest and still the workload's stdout verbatim, so a page draws their text as text.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ConsoleEpisodes {

    /** The read: an app's kept console episodes; {@link #SELECTED} asks one episode's text. */
    public static final Identifier READ = HohenheimIds.id("instance_console_episodes");

    /** What a page asks to read one episode's text by: its id, or {@link #NEWEST}. */
    public static final String SELECTED = "episode";

    /** The {@link #SELECTED} value naming the newest episode, whatever its id. */
    public static final String NEWEST = "newest";

    /** A row's facts, by name. */
    public static final String ID = "id";
    public static final String HANDLE = "handle";
    public static final String LINE_COUNT = "lineCount";
    public static final String CREATED_AT = "createdAt";
    public static final String TEXT = "text";

    /** How many episodes a page lists. */
    public static final int LISTED = 50;

    private ConsoleEpisodes() {
    }

    /** Declares the read; called at the MODULES boot stage. */
    public static void init() {
        CarriedReads.declare(READ, InstanceModel.class, ConsoleEpisodes::read);
    }

    /** @return the last {@code lines} lines of an episode's text; null when it holds none */
    public static @Nullable String lastLines(@Nullable String text, int lines) {
        if (text == null || text.isBlank()) {
            return null;
        }
        List<String> all = text.strip().lines().toList();
        return String.join("\n", all.subList(Math.max(0, all.size() - lines), all.size()));
    }

    /**
     * @throws DomainRefusal {@code PERMISSION_DENIED} when the console operation is not offered to the reader on the app
     */
    private static CarriedReads.@NonNull Page read(@NonNull Row instance, @NonNull Map<String, String> asked,
                                                   @Nullable String after, int limit, @NonNull AccessContext person) {
        if (!InstanceOperationHandlers.offered(InstanceOperations.CONSOLE_COMMAND, person, instance)) {
            throw new DomainRefusal(ZenitRefusalReason.PERMISSION_DENIED, "Not permitted");
        }
        // An application runs nothing itself: its stored episodes are its serving release's.
        Integer runtimeId = ApplicationReleases.runtimeRowOf(instance).get(InstanceModel.ID);
        List<Map<String, Object>> rows = new ArrayList<>();
        if (runtimeId == null) {
            return new CarriedReads.Page(rows, null);
        }
        InstanceLogModel logs = Models.get(InstanceLogModel.class);
        String asking = asked.get(SELECTED);
        if (asking != null) {
            Integer selected = RawValues.parsedInt(asking);
            List<Row> newest = NEWEST.equals(asking) ? logs.findByInstanceId(runtimeId, 1) : List.of();
            Row log = selected != null ? logs.findById(selected) : newest.isEmpty() ? null : newest.getFirst();
            // Ownership guard: an episode of another app is no episode of this one.
            if (log != null && runtimeId.equals(log.get(InstanceLogModel.INSTANCE_ID))) {
                Map<String, Object> row = rowOf(log);
                String text = log.get(InstanceLogModel.LOG_TEXT);
                row.put(TEXT, text == null ? "" : text);
                rows.add(row);
            }
            return new CarriedReads.Page(rows, null);
        }
        for (Row log : logs.findByInstanceId(runtimeId, Math.min(limit, LISTED))) {
            rows.add(rowOf(log));
        }
        return new CarriedReads.Page(rows, null);
    }

    private static @NonNull Map<String, Object> rowOf(@NonNull Row log) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put(ID, log.get(InstanceLogModel.ID));
        row.put(HANDLE, String.valueOf((Object) log.get(InstanceLogModel.HANDLE)));
        row.put(LINE_COUNT, log.get(InstanceLogModel.LINE_COUNT));
        // The ISO instant; the page words it in its viewer's zone.
        row.put(CREATED_AT, String.valueOf((Object) log.get(InstanceLogModel.CREATED_AT)));
        return row;
    }
}
