package be.elevenways.hohenheim.test.host;

import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.system.MachineServices;
import be.elevenways.hohenheim.server.host.system.SystemStarts;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A server's shell as far as its own updates go: its helper answers what a Debian 13 with 94 updates waiting printed on
 * 2026-12-28 (resources/system), and keeps every call of it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class StandInUpdates implements HostShell {

    /** Every call of the helper, in order. */
    public final List<String> calls = new CopyOnWriteArrayList<>();
    /** What it says of its state. */
    public volatile String state;
    /** What it says of the install that runs or ran. */
    /** The start it is in, as its kernel names it. */
    public volatile String boot = "00000000-0000-0000-0000-000000000001";
    /** The restarts it was given. */
    public volatile int restarts;
    public volatile String follow = "unknown\n";
    /** What it says an install would do. */
    public volatile String rehearsal = recorded("rehearsal");
    /** Every package it says it has. */
    public volatile String installed = "";
    /** The package names the last call gave it. */
    public volatile String given = "";
    public volatile boolean answers = true;
    /** What its systemd says of its services, null while it says nothing. */
    public volatile String services;
    /** What its journal says of the end of the start before, empty for a journal that is not kept. */
    public volatile String ended = "";
    /** What its helper says of why its processor last reset. */
    public volatile String reset = "unknown\n";
    /** The starts whose end was asked for. */
    public final List<String> endsAsked = new CopyOnWriteArrayList<>();
    /** Whether it refuses to start an install. */
    public volatile boolean refuses;
    /** Whether its helper is older than every verb of the updates. */
    public volatile boolean older;

    public StandInUpdates(@NonNull String state) {
        this.state = state;
    }

    /** @return a recording of a real server's answer */
    public static @NonNull String recorded(@NonNull String name) {
        try (InputStream in = StandInUpdates.class.getResourceAsStream("/system/" + name + ".txt")) {
            return new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failed) {
            throw new IllegalStateException(failed);
        }
    }

    @Override
    public @NonNull Result run(@NonNull String script, long timeoutSeconds) {
        if (!this.answers) {
            return new Result(255, "ssh: connect to host: No route to host");
        }
        if (script.contains(MachineServices.READ)) {
            return new Result(0, this.services == null ? "" : this.services);
        }
        if (script.contains("' reset-reason")) {
            return new Result(0, this.reset);
        }
        if (script.contains("_BOOT_ID=")) {
            this.endsAsked.add(script.replaceAll("(?s).*?_BOOT_ID=([0-9a-f]{32}).*", "$1"));
            return new Result(0, this.ended);
        }
        if (script.contains(SystemStarts.ASK)) {
            return new Result(0, this.boot + "\n");
        }
        if (script.contains("server-restart")) {
            this.restarts++;
            return new Result(0, "");
        }
        for (String verb : List.of("updates-lists", "updates-read", "updates-rehearse", "updates-start",
                "updates-follow", "updates-own")) {
            int at = script.lastIndexOf(verb);
            if (at >= 0) {
                String call = script.substring(at).split("[;<}]")[0].replace("'", "").strip();
                this.calls.add(call);
                if (this.older) {
                    return new Result(1, PrivilegedHelper.TOO_OLD);
                }
                return new Result(this.refuses && verb.equals("updates-start") ? 77 : 0, switch (verb) {
                    case "updates-read" -> call.endsWith("packages") ? this.installed : this.state;
                    case "updates-follow" -> this.fromLine(call);
                    case "updates-rehearse" -> this.rehearsal;
                    case "updates-start" -> this.refuses ? "hohenheim-helper: refused: not now" : "started\n";
                    default -> "";
                });
            }
        }
        return new Result(0, "");
    }

    @Override
    public @NonNull Result runGiving(@NonNull String script, @NonNull String input, long timeoutSeconds) {
        this.given = input;
        return this.run(script, timeoutSeconds);
    }

    /** @return the story from the line the call asks for on ("updates-follow number line"), and how it stands */
    private @NonNull String fromLine(@NonNull String call) {
        String line = call.substring(call.lastIndexOf(' ') + 1);
        int heard = line.matches("\\d{1,6}") ? Integer.parseInt(line) - 1 : 0;
        StringBuilder more = new StringBuilder();
        for (String each : this.follow.split("\n")) {
            if (!each.startsWith("said ") || heard-- <= 0) {
                more.append(each).append('\n');
            }
        }
        return more.toString();
    }

    /** @return how often the helper was asked this */
    public long count(@NonNull String verb) {
        return this.calls.stream().filter(call -> call.startsWith(verb)).count();
    }
}
