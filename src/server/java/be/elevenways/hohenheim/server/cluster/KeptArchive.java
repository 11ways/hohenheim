package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.MicrocopyKey;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.setting.SettingsRule;
import be.elevenways.zenit.common.text.Texts;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * The recovery archive of an installation that keeps a linked server to chosen people.
 *
 * AIDEV-NOTE: the archive holds the database and the keyring, so in the clear it hands whoever reads its storage the
 * key of every linked server, the kept ones too. The passphrase stays optional (Jelle, 2026-11-27) wherever nothing is
 * kept; where something is, no archive in the clear is made, said on the dashboard as for a Borg repository whose
 * passphrase nobody was shown. What seals it and where it goes is then changed only by somebody who is shown every
 * linked server: with a passphrase of his own anybody could make an archive he can open. A change the host itself makes
 * (its settings file, a start) has no account and is not judged.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KeptArchive {

    private static final MicrocopyKey NOT_YOURS = HohenheimMicrocopy.VIOLATIONS.copy()
        .declareKey(KeptArchive.class, "setting_recovery_archive_not_yours");

    /** What decides who can open the archive. */
    private static final List<SettingDefinition<?>> SEALING = List.of(
        HohenheimSettings.Database.CONTROL_PLANE_PASSPHRASE_ON, HohenheimSettings.Database.CONTROL_PLANE_PASSPHRASE,
        HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET);

    /** Refuses a change of {@link #SEALING} by somebody a linked server is kept from. */
    static final SettingsRule SEALED_BY_WHO_SEES_ALL = SettingsRule.named("hohenheim_recovery_archive_sealed")
        .reads(SEALING.toArray(SettingDefinition<?>[]::new))
        .check(proposed -> {
            AccessContext actor = ServerSight.viewer();
            if (actor == null || SEALING.stream().allMatch(setting ->
                    Objects.equals(proposed.get(setting), Zenit.SETTINGS_VALUES.getValue(setting)))) {
                return null;
            }
            return ServerSight.hiddenNames().isEmpty() ? null
                : "the recovery archive's sealing and storage are changed by somebody who sees all it holds";
        })
        .says(NOT_YOURS.copy())
        .addTo(Zenit.SETTINGS_VALUES);

    private KeptArchive() {
    }

    /** Registers the rule, by loading this class. */
    public static void install() {
    }

    /** @return why no recovery archive is made now, null while it is sealed or nothing is kept */
    public static @Nullable Microcopy refusal() {
        boolean sealed = Boolean.TRUE.equals(Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Database.CONTROL_PLANE_PASSPHRASE_ON))
            && Texts.trimmedOrNull(Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Database.CONTROL_PLANE_PASSPHRASE)) != null;
        return sealed || !ServerSight.keepsAny() ? null
            : HohenheimMicrocopy.VIOLATIONS.of("recovery_archive_unsealed");
    }
}
