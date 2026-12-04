package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The one format of the journals an app's record keeps of work a restart must finish or undo (LandingJournal,
 * InstanceSnapshots' restore journal): one line per object, a word naming its kind, then its values.
 *
 * AIDEV-NOTE: values are separated by single spaces; daemon and folder names hold none, and only a line's LAST value
 * may (a host path), since a reader splits a line into exactly as many values as its kind has.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class RecordJournal {

    private RecordJournal() {
    }

    /**
     * One line of a journal.
     *
     * @param values the rest of the line, split once per value its kind has
     */
    record Line(@NonNull String kind, @NonNull String rest) {

        /** @return the line's values, at most {@code count}, the last one holding any spaces left */
        @NonNull List<String> values(int count) {
            return rest.isEmpty() ? List.of() : Arrays.asList(rest.split(" ", count));
        }

        @Override
        public @NonNull String toString() {
            return rest.isEmpty() ? kind : kind + " " + rest;
        }
    }

    /** @return the lines of {@code journal}, null or empty for none */
    static @NonNull List<Line> lines(@Nullable String journal) {
        List<Line> lines = new ArrayList<>();
        if (journal == null) {
            return lines;
        }
        for (String line : journal.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            int space = line.indexOf(' ');
            lines.add(space < 0 ? new Line(line, "") : new Line(line.substring(0, space), line.substring(space + 1)));
        }
        return lines;
    }

    /** Adds one line to the record's journal in {@code column}, kept before it returns. */
    static void append(int instanceId, @NonNull TextField column, @NonNull String kind, @NonNull String... values) {
        String journal = current(instanceId, column);
        String line = String.join(" ", kind, String.join(" ", values)).strip();
        write(instanceId, column, journal.isEmpty() ? line : journal + "\n" + line);
    }

    /** Removes the last line equal to {@code kind} and {@code values} from the record's journal in {@code column}. */
    static void withdraw(int instanceId, @NonNull TextField column, @NonNull String kind, @NonNull String... values) {
        String line = String.join(" ", kind, String.join(" ", values)).strip();
        List<String> kept = new ArrayList<>(Arrays.asList(current(instanceId, column).split("\n")));
        int last = kept.lastIndexOf(line);
        if (last >= 0) {
            kept.remove(last);
            write(instanceId, column, String.join("\n", kept));
        }
    }

    private static @NonNull String current(int instanceId, @NonNull TextField column) {
        Row row = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.ID.eq(instanceId)).first();
        return row == null ? "" : Objects.requireNonNullElse(row.get(column), "");
    }

    private static void write(int instanceId, @NonNull TextField column, @NonNull String journal) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(instanceId))
            .assign(column, journal).updateAll();
    }
}
