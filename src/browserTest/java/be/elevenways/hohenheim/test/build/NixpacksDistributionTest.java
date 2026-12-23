package be.elevenways.hohenheim.test.build;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.build.NixpacksDistribution;
import be.elevenways.hohenheim.server.util.Tar;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.test.support.StubHost;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The pinned nixpacks binary as the control plane fetches it: from GitHub's release, played by a {@link StubHost},
 * over the redirect to its asset store, kept only when it hashes to the pin, and downloaded once.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
class NixpacksDistributionTest {

    private static final String VERSION = "9.9.9";
    private static final String RELEASE = "/railwayapp/nixpacks/releases/download/v" + VERSION + "/nixpacks-v" + VERSION
        + "-x86_64-unknown-linux-musl.tar.gz";

    private final List<Runnable> restore = new ArrayList<>();

    @TempDir Path data;

    @AfterEach
    void restoreSettings() {
        this.restore.forEach(Runnable::run);
    }

    @Test
    void theReleaseIsDownloadedOnceAndKeptOnlyWhenItHashesToThePin() throws IOException {
        byte[] archive = archive("#!/bin/sh");
        this.setting(HohenheimSettings.Storage.DATA_PATH, this.data.toString());
        this.setting(HohenheimSettings.Builds.NIXPACKS_VERSION, VERSION);
        this.setting(HohenheimSettings.Builds.NIXPACKS_SHA256, SecureTokens.sha256Hex(archive));
        Path binary = this.data.resolve("nixpacks").resolve(VERSION).resolve(NixpacksDistribution.BINARY_NAME);

        try (StubHost github = StubHost.startSecure("github.com")) {
            // 1. GitHub fails, then serves another archive: each refuses the build and keeps nothing.
            github.serve(RELEASE, StubHost.Answer.status(503, Map.of()));
            assertThatThrownBy(NixpacksDistribution::ensureBinary).as("step 1: down").isInstanceOf(IOException.class)
                .hasMessage("Downloading nixpacks 9.9.9 answered HTTP 503");
            github.serve(RELEASE, StubHost.Answer.redirect("/asset"));
            github.serve("/asset", StubHost.Answer.ok("application/octet-stream", archive("#!/bin/other")));
            assertThatThrownBy(NixpacksDistribution::ensureBinary).as("step 1: another archive")
                .isInstanceOf(IOException.class).hasMessageContaining("REFUSED to install nixpacks 9.9.9");
            assertThat(binary).as("step 1: nothing kept").doesNotExist();

            // 2. The pinned archive is followed to the asset store, and its binary kept.
            github.serve("/asset", StubHost.Answer.ok("application/octet-stream", archive));
            assertThat(NixpacksDistribution.ensureBinary()).as("step 2: its folder").isEqualTo(binary.getParent());
            assertThat(binary).as("step 2: the binary").isExecutable().hasContent("#!/bin/sh");
        }

        // 3. GitHub is gone: the kept binary answers.
        assertThat(NixpacksDistribution.ensureBinary()).as("step 3: downloaded once").isEqualTo(binary.getParent());
        assertThat(Files.list(binary.getParent())).as("step 3: alone").containsExactly(binary);
    }

    private <T> void setting(@NonNull SettingDefinition<T> definition, T value) {
        T before = Zenit.SETTINGS_VALUES.getValue(definition);
        Zenit.SETTINGS_VALUES.setValue(definition, value);
        this.restore.add(() -> Zenit.SETTINGS_VALUES.setValue(definition, before));
    }

    private static byte @NonNull [] archive(@NonNull String script) throws IOException {
        byte[] body = script.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream zipped = new GZIPOutputStream(packed)) {
            Tar.Writer tar = new Tar.Writer(zipped);
            tar.addFile(NixpacksDistribution.BINARY_NAME, body.length, 0755, 0, new ByteArrayInputStream(body));
            tar.finish();
        }
        return packed.toByteArray();
    }
}
