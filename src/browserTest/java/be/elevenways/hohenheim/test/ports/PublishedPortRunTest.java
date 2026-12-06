package be.elevenways.hohenheim.test.ports;

import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * A published-port entry spelled as a run, {@code first-last}, read as one entry with the same numbers outside and
 * inside, written back as it is read, and refused in words where it moves its numbers, runs backwards or passes the
 * ceiling; and an app's entries refused where two reach one port inside it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class PublishedPortRunTest {

    /** Spellings that read as a run: its first and last port, protocol, loopback and stored spelling. */
    static Stream<Arguments> runs() {
        return Stream.of(
            Arguments.of("10000-10019/udp", 10000, 10019, "udp", false, "10000-10019:10000-10019/udp"),
            Arguments.of("6000-6009", 6000, 6009, "tcp", false, "6000-6009:6000-6009/tcp"),
            Arguments.of("6000-6009:6000-6009/tcp", 6000, 6009, "tcp", false, "6000-6009:6000-6009/tcp"),
            Arguments.of("127.0.0.1:7000-7001:7000-7001/udp", 7000, 7001, "udp", true,
                "127.0.0.1:7000-7001:7000-7001/udp"),
            Arguments.of("1-256/udp", 1, 256, "udp", false, "1-256:1-256/udp"),
            Arguments.of("10000:10000-10009/udp", 10000, 10009, "udp", false, "10000-10009:10000-10009/udp"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("runs")
    void aRunReadsAsOneEntryWithTheSameNumbersOnBothSides(String spelled, int first, int last, String protocol,
                                                          boolean loopback, String stored) {
        PublishedPort run = PublishedPort.parse("game", spelled);
        assertThat(List.of(run.hostPort(), run.containerPort(), run.lastPort(), run.protocol(), run.loopback(),
                run.spec(), run.isRun()))
            .as("the run as read and written back")
            .containsExactly(first, first, last, protocol, loopback, stored, true);
        assertThat(PublishedPort.parse("game", run.spec())).as("its stored spelling reads back as itself")
            .isEqualTo(run);
        assertThat(run.withHostPort(40000)).as("a run never moves to a picked port").isEqualTo(run);
    }

    /** A run of one port, with and without its host part, and the one-port spelling it reads as. */
    static Stream<Arguments> singles() {
        return Stream.of(
            Arguments.of("5-5/tcp", "5/tcp"),
            Arguments.of("8080:5-5/udp", "8080:5/udp"),
            Arguments.of("8080-8080:5-5", "8080:5"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("singles")
    void aRunOfOnePortIsThatPort(String spelled, String single) {
        PublishedPort read = PublishedPort.parse("game", spelled);
        assertThat(read).as("read as the one port").isEqualTo(PublishedPort.parse("game", single));
        assertThat(read.isRun()).as("no run").isFalse();
    }

    /** Spellings refused, with the violation key and the arguments it names. */
    static Stream<Arguments> refusals() {
        return Stream.of(
            Arguments.of("20000-20009:10000-10009/udp", "port_run_moved", Map.of("name", "game")),
            Arguments.of("20000:10000-10009/udp", "port_run_moved", Map.of("name", "game")),
            Arguments.of("8080-8081:5-5/tcp", "port_run_moved", Map.of("name", "game")),
            Arguments.of("10000-10256/udp", "port_run_too_long", Map.of("count", 257, "ceiling", 256)),
            Arguments.of("10009-10000/udp", "port_spec_invalid", Map.of("name", "game")),
            Arguments.of("10000-70000/udp", "port_spec_invalid", Map.of("name", "game")),
            Arguments.of("10000-10009/sctp", "port_spec_invalid", Map.of("name", "game")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusals")
    void aRunIsRefusedInWords(String spelled, String key, Map<String, Object> args) {
        Violations refused = catchThrowableOfType(Violations.class, () -> PublishedPort.parse("game", spelled));
        assertThat((Object) refused).as("refused").isNotNull();
        assertThat(refused.all().getFirst().message().key()).as("by its key").isEqualTo(key);
        assertThat(refused.all().getFirst().message().args().asMap()).as("naming what it is about")
            .containsAllEntriesOf(args);
    }

    /**
     * An app's entries, and the overlap refused (its two names and the first port inside they share), or null where
     * they stand apart.
     */
    static Stream<Arguments> apart() {
        return Stream.of(
            Arguments.of(List.of("10000-10009/udp", "10005/udp"), Map.of("name", "a", "other", "b", "port", 10005,
                "protocol", "UDP")),
            Arguments.of(List.of("8080:80/tcp", "127.0.0.1:9090:80/tcp"), Map.of("name", "a", "other", "b",
                "port", 80, "protocol", "TCP")),
            Arguments.of(List.of("10000-10009/udp", "10009-10019/udp"), Map.of("port", 10009)),
            Arguments.of(List.of("25565/tcp", "25565/udp"), null),
            Arguments.of(List.of("10000-10009/udp", "10010-10019/udp"), null),
            Arguments.of(List.of("8080:{{PORT}}/tcp", "9090:{{PORT}}/tcp"), null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("apart")
    void twoEntriesReachingOnePortInsideAreRefused(List<String> spellings, Map<String, Object> refusal) {
        List<PublishedPort> ports = new ArrayList<>();
        for (int index = 0; index < spellings.size(); index++) {
            ports.add(PublishedPort.parse(String.valueOf((char) ('a' + index)), spellings.get(index)));
        }
        Violations refused = catchThrowableOfType(Violations.class, () -> PublishedPort.requireApart(ports));
        if (refusal == null) {
            assertThat((Object) refused).as("they stand apart").isNull();
            return;
        }
        assertThat((Object) refused).as("refused").isNotNull();
        assertThat(refused.all().getFirst().message().key()).as("by its key").isEqualTo("port_container_overlap");
        assertThat(refused.all().getFirst().message().args().asMap()).as("naming both and the port")
            .containsAllEntriesOf(refusal);
    }
}
