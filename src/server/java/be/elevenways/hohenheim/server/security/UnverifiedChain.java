package be.elevenways.hohenheim.server.security;

import org.checkerframework.checker.nullness.qual.NonNull;

import java.io.IOException;

/**
 * nft took a policy write and the kernel does not carry it when it is read back: the write's verify failed, not the
 * write itself.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class UnverifiedChain extends IOException {

    public UnverifiedChain(@NonNull String message) {
        super(message);
    }
}
