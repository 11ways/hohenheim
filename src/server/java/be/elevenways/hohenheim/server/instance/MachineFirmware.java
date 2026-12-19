package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Whether a virtual machine that asks for Secure Boot runs with it, judged from the firmware variables file its
 * {@code qemu.nvram} links to on its server, read through the privileged helper's machine-firmware arm.
 *
 * AIDEV-NOTE: Incus copies the host's firmware variables file into the machine's folder at its first start and links
 * qemu.nvram to it, keeping the file's name. Only a variables file with Microsoft's keys enrolled (named {@code .ms.}
 * by every distribution's edk2 package: Debian's OVMF_VARS_4M.ms.fd as OVMF_VARS.4MB.ms.fd) boots with Secure Boot
 * on; Arch's edk2-ovmf ships OVMF_VARS.4m.fd alone, and a machine asking for Secure Boot there runs without it, the
 * firmware in setup mode (Daystrom, Incus 7.3, 2026-12-19: Confirm-SecureBootUEFI False). The judgement is by the
 * name only; a name of another shape is not known, never off.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class MachineFirmware {

    /** The read line saying whether a machine that asks for Secure Boot runs with it. */
    public static final String SECURE_BOOT_LINE = "secure boot";

    /** What the helper's arm prints before the name of the file qemu.nvram links to. */
    public static final String SAID = "firmware ";

    /** What the helper's arm prints after {@link #SAID} where no link names a plain file of the machine's folder. */
    public static final String NONE = "none";

    /** The names a firmware variables file of the machine's folder has, as Incus copies them from the host. */
    public static final Pattern VARIABLES_FILE = Pattern.compile("OVMF_VARS[A-Za-z0-9._-]*\\.fd");

    /** The part of a variables file's name that says Microsoft's keys are enrolled in it. */
    public static final String MICROSOFT_KEYS = ".ms.";

    /** How long a read waits for the server's helper before Secure Boot is said not to be established. */
    private static final long READ_TIMEOUT_SECONDS = 5;

    private MachineFirmware() {
    }

    /** What is established of a machine's Secure Boot; each says itself in its own words. */
    public enum SecureBoot {

        /** Asked for, and its variables file carries Microsoft's keys. */
        ON("secure_boot_on"),

        /** Asked for, but its variables file has no Microsoft keys, so the guest runs without it. */
        NO_MICROSOFT_KEYS("secure_boot_no_microsoft_keys"),

        /** Asked for, but nothing establishes whether it is on. */
        NOT_ESTABLISHED("secure_boot_not_established");

        private final @NonNull String key;

        SecureBoot(@NonNull String key) {
            this.key = key;
        }

        /** @return the sentence a read and the app's page say it in */
        public @NonNull Microcopy words() {
            return HohenheimMicrocopy.INSTANCE.of(this.key);
        }
    }

    /** @return what a variables file of that name establishes; null or another shape establishes nothing */
    public static @NonNull SecureBoot judged(@Nullable String variablesFile) {
        if (variablesFile == null || !VARIABLES_FILE.matcher(variablesFile).matches()) {
            return SecureBoot.NOT_ESTABLISHED;
        }
        return variablesFile.contains(MICROSOFT_KEYS) ? SecureBoot.ON : SecureBoot.NO_MICROSOFT_KEYS;
    }

    /** @return whether the app is a virtual machine that asks for Secure Boot */
    public static boolean asksSecureBoot(@NonNull Row instance) {
        return VmKind.ID.toString().equals(instance.get(InstanceModel.KIND))
            && RawValues.isOn(RawValues.map(instance.get(InstanceModel.SETTINGS)), VmKind.SECURE_BOOT);
    }

    /**
     * @return what its server establishes of a machine's Secure Boot now, null for an app that does not ask for it;
     *         one bounded helper read, whose failure says not established and is never thrown
     */
    public static @Nullable SecureBoot of(@NonNull Row instance) {
        if (!asksSecureBoot(instance)) {
            return null;
        }
        Integer serverId = RawValues.parsedInt((Object) instance.get(InstanceModel.HOST_ID));
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        if (server == null || !HostModel.isIncus(server)) {
            return SecureBoot.NOT_ESTABLISHED;
        }
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instance.get(InstanceModel.ID));
        try {
            HostShell shell = HostShell.forHost(server);
            HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell,
                PrivilegedHelper.Verb.MACHINE_FIRMWARE, handle), READ_TIMEOUT_SECONDS);
            if (!result.ok()) {
                Blast.log("MACHINE FIRMWARE: no read of", handle, "-", PrivilegedHelper.saidBy(result.text()));
                return SecureBoot.NOT_ESTABLISHED;
            }
            String said = PrivilegedHelper.saidBy(result.text());
            return said.startsWith(SAID) ? judged(said.substring(SAID.length())) : SecureBoot.NOT_ESTABLISHED;
        } catch (RuntimeException unread) {
            Blast.log("MACHINE FIRMWARE: no read of", handle, "-", unread.getMessage());
            return SecureBoot.NOT_ESTABLISHED;
        }
    }

    /** @return per key of each app that asks for Secure Boot, the read line saying what its server establishes */
    public static @NonNull Map<String, RecordReadLines.Line> readLines(@NonNull List<Row> apps,
                                                                      @NonNull AccessContext access) {
        Map<String, RecordReadLines.Line> lines = new LinkedHashMap<>();
        for (Row app : apps) {
            SecureBoot established = of(app);
            if (established != null) {
                lines.put(String.valueOf((Object) app.get(InstanceModel.ID)),
                    new RecordReadLines.Line(SECURE_BOOT_LINE, access.text(established.words())));
            }
        }
        return lines;
    }
}
