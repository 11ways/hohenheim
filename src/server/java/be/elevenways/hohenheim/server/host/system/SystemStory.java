package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.RawValues;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * An install's story taken apart: where it is and what became of each part, from the lines its machine wrote.
 *
 * @param step   the step it is in or ended in: mend, fetch, install or again; null before the first
 * @param at     the number of the first package it installs now, 0 before
 * @param total  how many packages it takes, 0 before that is known
 * @param bytes  the bytes it downloads, null before that is known
 * @param now    the packages it installs now
 * @param left   the asked packages it left out, each with why
 * @param failed the packages that would not go in, each with what the package manager said
 * @param again  the services it started again
 * @param down   the services that did not start again
 * @param waits  the programs that go on with the old files until the machine restarts
 * @param mended what it mended before or in between: lists, interrupted, missing or database
 * @param rooms  the places too full for it
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record SystemStory(@Nullable String step, int at, int total, @Nullable Long bytes, @NonNull List<String> now,
                          @NonNull List<SystemRehearsal.Left> left, @NonNull List<SystemRehearsal.Left> failed,
                          @NonNull List<String> again, @NonNull List<String> down,
                          @NonNull List<SystemState.Stale> waits, @NonNull List<String> mended,
                          @NonNull List<SystemRehearsal.Room> rooms) {

    /** @param lines the story's lines, "seconds words" each */
    public static @NonNull SystemStory of(@NonNull List<String> lines) {
        String step = null;
        int at = 0;
        int total = 0;
        Long bytes = null;
        List<String> now = List.of();
        List<SystemRehearsal.Left> left = new ArrayList<>();
        List<SystemRehearsal.Left> failed = new ArrayList<>();
        List<String> again = new ArrayList<>();
        List<String> down = new ArrayList<>();
        List<SystemState.Stale> waits = new ArrayList<>();
        List<String> mended = new ArrayList<>();
        List<SystemRehearsal.Room> rooms = new ArrayList<>();
        for (String line : lines) {
            String[] words = line.split(" ");
            if (words.length < 3) {
                continue;
            }
            switch (words[1]) {
                case "step" -> {
                    step = words[2];
                    now = List.of();
                    if (words.length > 3) {
                        total = RawValues.intOr(words[3], total);
                    }
                    if (words.length > 4) {
                        bytes = RawValues.parsedLong(words[4]);
                    }
                }
                case "at" -> {
                    at = RawValues.intOr(words[2], at);
                    now = words.length < 5 ? List.of() : List.of(words).subList(4, words.length);
                }
                case "left" -> left.add(new SystemRehearsal.Left(words[2], words.length > 3 ? words[3] : "needs",
                    rest(words, 4)));
                case "failed" -> failed.add(new SystemRehearsal.Left(words[2], "failed", rest(words, 3)));
                case "again" -> again.add(words[2]);
                case "again-failed" -> down.add(words[2]);
                case "waits" -> waits.add(new SystemState.Stale(words[2], rest(words, 3)));
                case "mended" -> mended.add(words[2]);
                case "room" -> rooms.add(new SystemRehearsal.Room(words[2],
                    RawValues.parsedLong(words.length > 3 ? words[3] : "0"),
                    RawValues.parsedLong(words.length > 4 ? words[4] : "0")));
                default -> {
                    // A line a newer helper writes: the story keeps it, this reading does not need it.
                }
            }
        }
        return new SystemStory(step, at, total, bytes, now, List.copyOf(left), List.copyOf(failed),
            List.copyOf(again), List.copyOf(down), List.copyOf(waits), List.copyOf(mended), List.copyOf(rooms));
    }

    private static @NonNull String rest(@NonNull String @NonNull [] words, int from) {
        return words.length <= from ? "" : String.join(" ", List.of(words).subList(from, words.length));
    }
}
