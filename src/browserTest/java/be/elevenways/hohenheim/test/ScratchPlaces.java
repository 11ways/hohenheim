package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.files.HostPlaces;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.nio.file.Path;
import java.util.List;

/**
 * Lets the addresses of a test serve its scratch folders, which lie anywhere on the machine beside the run's own files.
 * What HostPlaces really closes is SiteOwnFilesJourneyTest's to prove, with places of its own.
 */
public final class ScratchPlaces implements BeforeAllCallback, HostPlaces.Machine {

    @Override
    public void beforeAll(ExtensionContext context) {
        HostPlaces.MACHINE.install(this);
    }

    @Override
    public @NonNull List<String> areas() {
        return List.of("/");
    }

    @Override
    public @NonNull List<Path> own() {
        return List.of();
    }
}
