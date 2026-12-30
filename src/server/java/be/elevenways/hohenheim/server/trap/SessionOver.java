package be.elevenways.hohenheim.server.trap;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;

/**
 * A session reached a limit: thrown through whatever the pretend server was doing for it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class SessionOver extends IOException {

    private static final long serialVersionUID = 1L;

    private final TrapEvent.End why;

    SessionOver(TrapEvent.@NonNull End why) {
        super("the session is over");
        this.why = why;
    }

    TrapEvent.@NonNull End why() {
        return this.why;
    }
}
