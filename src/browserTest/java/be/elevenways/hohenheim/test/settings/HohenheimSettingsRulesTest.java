package be.elevenways.hohenheim.test.settings;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.zenit.common.Zenit;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A setting's refusal is a zenit SettingsRule judged against the proposed state, never a
 * throwing coercer and never a silent substitution by the reader: the reclaim age must be at
 * least an hour, the public port window must be an unprivileged range inside 65535 --
 * which PortPublications used to "fix" by quietly using 30000 instead -- and a sandbox's file
 * limit is bounded.
 */
class HohenheimSettingsRulesTest {

    @Test
    void refusalsAreRulesJudgedOnTheProposedStateAndNamedByTheirCopy() {
        Integer previousAge = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Stacks.RECLAIM_MIN_AGE_HOURS);
        Integer previousFirst = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Instances.PUBLIC_PORT_FIRST);
        Integer previousCount = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Instances.PUBLIC_PORT_COUNT);
        try {
            // 1. The coercer only converts: a numeric string is a number, garbage is not one.
            Zenit.SETTINGS_VALUES.loadFromMap(
                Map.of("hohenheim", Map.of("stacks", Map.of("reclaim_min_age_hours", "12"))));
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Stacks.RECLAIM_MIN_AGE_HOURS))
                .as("step 1: a numeric string converts").isEqualTo(12);

            // 2. The "at least 1" refusal is the RULE's, raised before anything is stored.
            assertThatThrownBy(() -> Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Stacks.RECLAIM_MIN_AGE_HOURS, 0))
                .as("step 2: zero hours is refused by the rule")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reclaim_min_age_hours");
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Stacks.RECLAIM_MIN_AGE_HOURS))
                .as("step 2: and the value in force is unchanged").isEqualTo(12);
            assertThat(HohenheimSettings.Stacks.RECLAIM_MIN_AGE_AT_LEAST_ONE.copy())
                .as("step 2: the rule carries the copy an editor shows").isNotNull();

            // 3. A privileged first port is REFUSED, where the reader used to swap in 30000.
            assertThatThrownBy(() -> Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Instances.PUBLIC_PORT_FIRST, 1024))
                .as("step 3: a window starting at 1024 is refused")
                .isInstanceOf(IllegalArgumentException.class);

            // 4. The two keys are judged TOGETHER: a first port that fits alone but runs the
            //    window past 65535 with the standing count is refused too.
            assertThatThrownBy(() -> Zenit.SETTINGS_VALUES.setValue(
                    HohenheimSettings.Instances.PUBLIC_PORT_FIRST, 65000))
                .as("step 4: 65000 + 2000 ports ends beyond 65535")
                .isInstanceOf(IllegalArgumentException.class);

            // 5. A real unprivileged window is accepted.
            assertThatCode(() -> Zenit.SETTINGS_VALUES.loadFromMap(Map.of("hohenheim", Map.of("instances",
                    Map.of("public_port_first", 40000, "public_port_count", 500)))))
                .as("step 5: 40000-40499 is a valid window").doesNotThrowAnyException();
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Instances.PUBLIC_PORT_FIRST))
                .isEqualTo(40000);

            // 6. The nixpacks pin is a numeric release, never a path, a tag or a shell fragment.
            String version = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Builds.NIXPACKS_VERSION);
            for (String invalid : List.of("latest", "1.41", "../other", "1.41.0;id")) {
                assertThatThrownBy(() -> Zenit.SETTINGS_VALUES.setValue(
                        HohenheimSettings.Builds.NIXPACKS_VERSION, invalid))
                    .as("step 6: nixpacks pin %s is refused by its rule", invalid)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(HohenheimSettings.Builds.NIXPACKS_RELEASE_VERSION.getName());
            }
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Builds.NIXPACKS_VERSION))
                .as("step 6: and the pin in force is unchanged").isEqualTo(version);

            // 7. The ending of names on networks of one's own is DNS labels, short enough to leave room for a member's
            //    and a network's label before it; anything else is refused by its rule, and the ending stays.
            String ending = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.NAME_ENDING);
            String tooLong = "a".repeat(HohenheimSettings.Networks.LONGEST_NAME_ENDING + 1);
            for (String invalid : List.of(".lab.example", "under_score.example", "spaced name", "-bad.example",
                    "a..b", tooLong)) {
                assertThatThrownBy(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.NAME_ENDING,
                        invalid))
                    .as("step 7: name ending %s is refused by its rule", invalid)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(HohenheimSettings.Networks.NAME_ENDING_LABELS.getName());
            }
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Networks.NAME_ENDING))
                .as("step 7: and the ending in force is unchanged").isEqualTo(ending);
            assertThatCode(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.NAME_ENDING,
                    "vpn.11ways.be")).as("step 7: DNS labels are an ending").doesNotThrowAnyException();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Networks.NAME_ENDING, ending);

            // 8. A sandbox's file limit is bounded on write: each of an app's requests in flight holds its file in
            //    memory, so past 16 MB, or under 1 KB, it is refused by its rule and the limit in force stays.
            Integer fileKb = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.FILE_KB);
            for (int invalid : List.of(0, HohenheimSettings.Sandboxes.MAX_FILE_KB + 1)) {
                assertThatThrownBy(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.FILE_KB, invalid))
                    .as("step 8: a file limit of %s KB is refused by its rule", invalid)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(HohenheimSettings.Sandboxes.FILE_KB_IN_RANGE.getName());
            }
            assertThat(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Sandboxes.FILE_KB))
                .as("step 8: and the limit in force is unchanged").isEqualTo(fileKb);
            assertThatCode(() -> Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.FILE_KB,
                    HohenheimSettings.Sandboxes.MAX_FILE_KB)).as("step 8: 16 MB is a limit").doesNotThrowAnyException();
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Sandboxes.FILE_KB, fileKb);
        } finally {
            // The group's keys live under "hohenheim" in the framework tree since 2026-09-26.
            Zenit.SETTINGS_VALUES.loadFromMap(Map.of("hohenheim", Map.of(
                "stacks", Map.of("reclaim_min_age_hours", previousAge),
                "instances", Map.of("public_port_first", previousFirst, "public_port_count", previousCount))));
        }
    }
}
