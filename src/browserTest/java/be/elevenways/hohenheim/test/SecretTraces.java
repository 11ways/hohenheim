package be.elevenways.hohenheim.test;

import be.elevenways.protoblast.common.util.BlastLog;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.test.support.LogLines;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Where a value typed once stands afterwards: this process's log while watched, every column of every table of a
 * database, every file of a folder. It answers names and counts, never a line or a row, so a failure prints no secret.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class SecretTraces implements AutoCloseable {

    private static final Logger ROOT = Logger.getLogger("");

    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord record) {
            SecretTraces.this.lines.add(record.getMessage() + " " + Arrays.toString(record.getParameters()) + " "
                + record.getThrown());
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    private SecretTraces() {
        LogLines.captureInto(this.lines);
        ROOT.addHandler(this.handler);
    }

    /** @return a watch of everything this process logs until it is closed */
    public static @NonNull SecretTraces watch() {
        return new SecretTraces();
    }

    /** @return how many lines logged since the watch began hold the value */
    public long logged(@NonNull String value) {
        return this.lines.stream().filter(line -> line.contains(value)).count();
    }

    @Override
    public void close() {
        ROOT.removeHandler(this.handler);
        BlastLog.setLogSink(null);
    }

    /** @return the tables with a row holding the value in any column, as text or as bytes */
    public static @NonNull List<String> inDatabase(@NonNull SqlDatasource datasource, @NonNull String value) {
        List<String> found = new ArrayList<>();
        if (isSqlite(datasource)) {
            Map<String, List<String>> columns = new LinkedHashMap<>();
            for (Row column : datasource.rawQuery("SELECT m.name AS t, p.name AS c FROM sqlite_master m"
                    + " JOIN pragma_table_info(m.name) p WHERE m.type = 'table'")) {
                columns.computeIfAbsent(String.valueOf((Object) column.get("t")), table -> new ArrayList<>())
                    .add("instr(CAST(\"" + column.get("c") + "\" AS TEXT), ?) > 0");
            }
            columns.forEach((table, tests) -> {
                Object[] values = new Object[tests.size()];
                Arrays.fill(values, value);
                if (!datasource.rawQuery("SELECT 1 AS n FROM \"" + table + "\" WHERE " + String.join(" OR ", tests)
                        + " LIMIT 1", values).isEmpty()) {
                    found.add(table);
                }
            });
            return found;
        }
        // PostgreSQL writes a row out whole as text, its bytes in hexadecimal.
        String hex = HexFormat.of().formatHex(value.getBytes(StandardCharsets.UTF_8));
        for (Row table : datasource.rawQuery("SELECT table_name AS t FROM information_schema.tables"
                + " WHERE table_schema = current_schema() AND table_type = 'BASE TABLE'")) {
            String name = String.valueOf((Object) table.get("t"));
            if (!datasource.rawQuery("SELECT 1 AS n FROM \"" + name + "\" x WHERE position(? in x::text) > 0"
                    + " OR position(? in x::text) > 0 LIMIT 1", value, hex).isEmpty()) {
                found.add(name);
            }
        }
        return found;
    }

    private static boolean isSqlite(@NonNull SqlDatasource datasource) {
        return datasource.getClass().getSimpleName().toLowerCase().contains("sqlite");
    }

    /** @return the files under the folder holding the value in clear, by name */
    public static @NonNull List<String> inFiles(@NonNull Path folder, @NonNull String value) throws IOException {
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                if (new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains(value)) {
                    found.add(folder.relativize(file).toString());
                }
            }
        }
        return found;
    }
}
