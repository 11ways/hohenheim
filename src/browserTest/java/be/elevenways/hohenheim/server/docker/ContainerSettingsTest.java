package be.elevenways.hohenheim.server.docker;

import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The one reading of the image, tag and command settings both container kinds share. */
class ContainerSettingsTest {

    @Test
    void imageTagAndCommandReadTheSameForEveryContainerKind() {
        // 1. A tag joins a bare image; an image that already names one keeps it.
        assertThat(ContainerSettings.imageReference(Map.of("image", "nginx", "tag", "1.27")))
            .as("step 1: image plus tag").isEqualTo("nginx:1.27");
        assertThat(ContainerSettings.imageReference(Map.of("image", "nginx:1.25", "tag", "1.27")))
            .as("step 1: an explicit tag in the image wins").isEqualTo("nginx:1.25");
        assertThat(ContainerSettings.imageReference(Map.of("image", " nginx ")))
            .as("step 1: no tag, trimmed").isEqualTo("nginx");

        // 2. The command splits on whitespace outside quotes, the quotes dropped; none set means the image's own
        //    command, and a quote never closed is refused naming the setting.
        assertThat(ContainerSettings.commandLine(Map.of("command", "node  server.js --port 80")))
            .as("step 2: split on runs of whitespace")
            .isEqualTo(List.of("node", "server.js", "--port", "80"));
        assertThat(ContainerSettings.commandLine(Map.of("command", "sh -c \"echo 'hi there'\" ''")))
            .as("step 2: a quoted argument stays whole, an empty one stays")
            .isEqualTo(List.of("sh", "-c", "echo 'hi there'", ""));
        assertThat(ContainerSettings.commandLine(Map.of("command", "  ")))
            .as("step 2: a blank command is none").isNull();
        assertThat(ContainerSettings.commandLine(Map.of())).as("step 2: an absent command is none").isNull();
        assertThatThrownBy(() -> ContainerSettings.commandLine(Map.of("command", "sh -c 'echo")))
            .as("step 2: an unbalanced quote").isInstanceOf(Violations.class);
    }
}
