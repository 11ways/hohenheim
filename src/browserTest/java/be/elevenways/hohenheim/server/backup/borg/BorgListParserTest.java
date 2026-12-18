package be.elevenways.hohenheim.server.backup.borg;

import org.checkerframework.checker.nullness.qual.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * What a Borg backup's read list makes of the records its helper prints (BorgLists' parser): one row per list, a
 * found archive's above all, each either refused whole with what it names, or kept with exactly the totals of the
 * directory {@code /data/world}.
 *
 * AIDEV-NOTE: a list is refused WHOLE for one bad name, never shown without it: a directory missing a name would look
 * complete. A link is listed, never followed, so one pointing outside its folder is kept; a name below a link is not.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class BorgListParserTest {

    private static final String WHEN = "2026-12-02T04:07:00.000000";

    static Stream<Arguments> rows() {
        return Stream.of(
            row("a whole list: the directory's bytes, entries and children", records(
                    dir("data"), dir("data/world"), file("data/world/level.dat", 3), dir("data/world/region"),
                    file("data/world/region/r.0.0.mca", 4096), link("data/world/latest")),
                null, 4099L, 4L, 3),
            row("a directory listed after its children is implied first, then named once", records(
                    file("data/world/a.txt", 5), dir("data/world"), dir("data")),
                null, 5L, 1L, 1),
            row("a link pointing anywhere is listed, never followed", records(
                    dir("data"), dir("data/world"), link("data/world/escape")),
                null, 0L, 1L, 1),
            row("a time with its own offset", recordsOf("- -rw-r--r-- 1 2026-12-02T04:07:00+01:00 healthy data/world/x"),
                null, 1L, 1L, 1),
            row("a name that climbs", records(dir("data"), file("data/../etc/shadow", 1)),
                "a path that climbs", null, null, 0),
            row("an absolute name", recordsOf("- -rw-r--r-- 1 " + WHEN + " healthy /etc/passwd"),
                "an absolute path", null, null, 0),
            row("an empty part", records(file("data//world", 1)), "a path that climbs or has an empty part", null,
                null, 0),
            row("a newline in a name", records(file("data/world/a\nb", 1)), "a path with a control character",
                null, null, 0),
            row("a NUL in a name ends its record: the rest is no record of Borg's", records(
                    file("data/world/a", 1).replace("data/world/a", "data/world/a\0b")),
                "a record that is not Borg's", null, null, 0),
            row("a record cut off at its end", recordsCut(file("data/world/a", 1)), "a record cut off", null,
                null, 0),
            row("a name below a link", records(link("data/world/escape"), file("data/world/escape/passwd", 1)),
                "a path below a link", null, null, 0),
            row("a directory listed twice", records(dir("data/world"), dir("data/world")), "a directory twice",
                null, null, 0),
            row("a mode that is none", recordsOf("- -rw-r--r-X 1 " + WHEN + " healthy data/world/x"),
                "a mode that is not one", null, null, 0),
            row("a size below zero", recordsOf("- -rw-r--r-- -1 " + WHEN + " healthy data/world/x"),
                "a size below zero", null, null, 0));
    }

    /**
     * @param refused  what the refusal names, null for a list kept
     * @param bytes    the bytes below {@code /data/world}, for a list kept
     * @param entries  the entries below it
     * @param children its immediate children, listed and implied
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    void eachListIsKeptWithItsTotalsOrRefusedWhole(String name, byte[] stream, @Nullable String refused,
                                                   @Nullable Long bytes, @Nullable Long entries, int children) {
        ByteArrayOutputStream kept = new ByteArrayOutputStream();
        BorgLists.Parser parser = new BorgLists.Parser(kept, new AtomicLong());
        Throwable thrown = catchThrowable(() -> {
            parser.accept(stream, 0, stream.length);
            Map<String, BorgLists.Totals> index = parser.finish();
            BorgLists.Totals world = index.get("/data/world");
            assertThat(world).as("the directory is indexed").isNotNull();
            assertThat(world.bytes).as("its bytes").isEqualTo(bytes);
            assertThat(world.entries).as("its entries").isEqualTo(entries);
            assertThat(world.childCount + (world.implied == null ? 0 : world.implied.size())).as("its children")
                .isEqualTo(children);
        });
        if (refused == null) {
            assertThat(thrown).as("kept").isNull();
            assertThat(kept.toByteArray()).as("every record kept as it came").isEqualTo(stream);
        } else {
            assertThat(thrown).as("refused whole").isInstanceOf(BorgLists.Refused.class);
            assertThat(((BorgLists.Refused) thrown).why()).as("naming why").startsWith(refused);
        }
    }

    private static Arguments row(String name, byte[] stream, @Nullable String refused, @Nullable Long bytes,
                                 @Nullable Long entries, int children) {
        return Arguments.of(name, stream, refused, bytes, entries, children);
    }

    private static String dir(String path) {
        return "d drwxr-xr-x 0 " + WHEN + " healthy " + path;
    }

    private static String file(String path, long size) {
        return "- -rw-r--r-- " + size + " " + WHEN + " healthy " + path;
    }

    private static String link(String path) {
        return "l lrwxrwxrwx 0 " + WHEN + " healthy " + path;
    }

    /** @return the records as the helper prints them, each ended by a NUL */
    private static byte[] records(String... records) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (String record : records) {
            out.writeBytes(record.getBytes(StandardCharsets.UTF_8));
            out.write(0);
        }
        return out.toByteArray();
    }

    private static byte[] recordsOf(String record) {
        return records(record);
    }

    /** @return the records, the last one's NUL missing */
    private static byte[] recordsCut(String... records) {
        byte[] whole = records(records);
        return Arrays.copyOf(whole, whole.length - 1);
    }
}
