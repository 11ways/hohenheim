package be.elevenways.hohenheim.server.trap;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;

/**
 * What one guesser, all of them together and the spool may take.
 *
 * @param sessionLasts       how long a session may last
 * @param linesPerSession    lines, commands and files one session may send
 * @param lineBytes          the longest line
 * @param uploadBytes        the largest upload that is counted to its end
 * @param sessionsPerAddress open sessions of one address
 * @param sessions           open sessions of everybody
 * @param signInsPerDay      sign-ins of one address in a day
 * @param kept               how long the spool keeps what happened
 * @param spoolBytes         the most the spool holds; the oldest goes first
 * @param segmentBytes       the size at which the spool starts another file
 * @author Jelle De Loecker
 * @since  0.10.0
 */
record TrapLimits(@NonNull Duration sessionLasts, int linesPerSession, int lineBytes, int uploadBytes,
                  int sessionsPerAddress, int sessions, int signInsPerDay, @NonNull Duration kept, long spoolBytes,
                  long segmentBytes) {

    /** The limits a trap runs with. */
    static final TrapLimits DESIGNED = new TrapLimits(Duration.ofMinutes(10), 200, 64 * 1024, 1024 * 1024, 3, 50, 20,
        Duration.ofDays(30), 1024L * 1024 * 1024, 8L * 1024 * 1024);
}
