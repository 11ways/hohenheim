package be.elevenways.hohenheim.server.security;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/** What an nft call asks of the kernel, one command per ban however many one line carried. */
final class NftCommands {

    private NftCommands() {
    }

    /** @return the call's commands: its arguments, or each line of the ruleset it reads, one per element of a line */
    static @NonNull List<String> of(@NonNull List<String> args, @Nullable String stdin) {
        if (stdin == null) {
            return List.of(String.join(" ", args));
        }
        List<String> commands = new ArrayList<>();
        for (String line : stdin.lines().toList()) {
            int open = line.indexOf('{');
            for (String element : line.substring(open + 1, line.lastIndexOf('}')).split(",")) {
                commands.add(line.substring(0, open) + "{ " + element.trim() + " }");
            }
        }
        return commands;
    }
}
