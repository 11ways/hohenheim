package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.test.live.LiveLane;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * THE gate every live class passes before it makes anything on another machine: the machine must say ITSELF that it is
 * a test server, by a marker an operator put there once, read over the very connection the class goes on to use.
 *
 * AIDEV-NOTE: on 2026-12-16 three live classes ran on starfleet.life, a production server, because this machine's
 * enrolment file named it; a test's image build got its Hohenheim killed for memory and every run read green. A file
 * on THIS machine (an enrolment, a -D property, a default in a class) is exactly what was wrong, so none of them
 * establishes anything: only the marker on the reached machine does. Unknown is refused, never allowed, and there is no
 * list of forbidden names (it would forget the next server). A refusal always FAILS the run: the classes reach this
 * only once their run declared the need ({@link LiveLane#requireRequested}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class LiveTestServer {

    /** Where an operator marks a machine as a test server, outside every folder Hohenheim itself installs or manages. */
    public static final String MARKER = "/etc/hohenheim-live-test-server";

    /** The marker's first line, word for word. */
    public static final String DECLARATION = "This machine is a test server: Hohenheim's live tests may make and remove"
        + " things here.";

    /** Every target this JVM established, with the machine name it reported, so a run names each once. */
    private static final Map<String, String> ESTABLISHED = new ConcurrentHashMap<>();

    private LiveTestServer() {
    }

    /**
     * The ssh target a plain-ssh live class reaches: the first of {@code properties} set, else the ssh lane of the
     * enrolled Incus host. Neither vouches for the machine; {@link #establish} does.
     *
     * @throws AssertionError when the run declared {@code remote-host} and no machine is named at all
     */
    public static @NonNull String target(@NonNull String... properties) {
        LiveLane.requireRequested(LiveLane.Need.REMOTE_HOST);
        for (String property : properties) {
            String named = System.getProperty(property);
            if (named != null && !named.isBlank()) {
                return named.trim();
            }
        }
        LiveIncusHost enrolled = LiveIncusHost.configured();
        if (enrolled == null) {
            throw refused("no machine", "no -D" + String.join(" or -D", properties) + " names one and no Incus host is"
                + " enrolled at " + LiveIncusHost.CONFIG);
        }
        return enrolled.trustTarget();
    }

    /**
     * {@link #target} reached over plain ssh, established a test server.
     *
     * @return the target and its shell
     */
    public static @NonNull Reached overSsh(@NonNull String... properties) {
        String target = target(properties);
        HostShell shell = HostFixtures.plainSsh(target);
        establish(LiveLane.Need.REMOTE_HOST, target, shell);
        return new Reached(target, shell);
    }

    /** A test server and the shell its class reaches it by. */
    public record Reached(@NonNull String target, @NonNull HostShell shell) {}

    /**
     * Passes when the run declared {@code need} and the machine behind {@code shell} carries the marker, root's own and
     * writable by nobody else, its first line the {@link #DECLARATION}; prints the machine once per JVM.
     *
     * @param sameMachine further addresses the class reaches this machine by (an Incus daemon's), each of which must
     *                    name the host of {@code target}: the marker vouches only for the machine it was read on
     * @throws AssertionError naming the target and what is missing, whatever the policy: never a skip
     */
    public static void establish(LiveLane.@NonNull Need need, @NonNull String target, @NonNull HostShell shell,
                                 @NonNull String... sameMachine) {
        LiveLane.requireRequested(need);
        String host = HostKeys.parseTarget(target).host();
        for (String address : sameMachine) {
            if (!host.equals(address)) {
                throw refused(target, "the class also reaches " + address + ", which the marker read over " + target
                    + " does not vouch for");
            }
        }
        if (ESTABLISHED.containsKey(target)) {
            return;
        }
        // Each fact on a line of its own tag: a shell that merges stderr (an ssh client's advisory) adds lines.
        HostShell.Result read = shell.run("m=" + MARKER + "; echo \"@@machine $(uname -n)\"; if [ -f $m ] && [ ! -L $m ];"
            + " then echo \"@@owner $(stat -c '%u %a' $m)\"; echo \"@@declares $(head -n 1 $m)\"; fi", 60);
        Map<String, String> facts = new HashMap<>();
        read.text().lines().filter(line -> line.startsWith("@@")).forEach(line -> {
            int space = line.indexOf(' ');
            facts.put(space < 0 ? line.substring(2) : line.substring(2, space), space < 0 ? ""
                : line.substring(space + 1).strip());
        });
        String machine = facts.get("machine");
        if (!read.ok() || machine == null || machine.isEmpty()) {
            throw refused(target, "its marker could not be read (exit " + read.exitCode() + "): " + read.text());
        }
        String[] owner = facts.getOrDefault("owner", "").split(" ");
        if (owner.length != 2 || !owner[1].matches("[0-7]{3,4}")) {
            throw refused(target, machine + " has no " + MARKER);
        }
        if (!"0".equals(owner[0]) || (Integer.parseInt(owner[1], 8) & 022) != 0) {
            throw refused(target, MARKER + " on " + machine + " is not root's alone (owner " + owner[0] + ", mode "
                + owner[1] + ")");
        }
        if (!DECLARATION.equals(facts.get("declares"))) {
            throw refused(target, MARKER + " on " + machine + " does not declare it a test server");
        }
        if (ESTABLISHED.putIfAbsent(target, machine) == null) {
            System.out.println("=== live host: " + target + " is " + machine + ", a test server by its own marker");
        }
    }

    /** @return the refusal of {@code target}, saying how an operator makes a test server */
    private static @NonNull AssertionError refused(@NonNull String target, @NonNull String missing) {
        return new AssertionError("live lane REFUSED " + target + ": not established as a test server, " + missing
            + ". An operator marks a test server once, on the machine itself: " + MARKER + ", owned by root, writable"
            + " by nobody else, its first line \"" + DECLARATION + "\".");
    }
}
