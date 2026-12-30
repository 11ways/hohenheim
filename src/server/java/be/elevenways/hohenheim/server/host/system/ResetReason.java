package be.elevenways.hohenheim.server.host.system;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.HostShell;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ServerRecords;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Why a machine's processor last reset, as the machine itself keeps it: read once per start and kept beside that
 * start's id on its server record.
 *
 * AIDEV-NOTE: AMD only, and the register is never cleared here. The kernel's own words for it (amd.c,
 * print_s5_reset_status_mmio): "some bits are never cleared by hardware so it's software's responsibility to clear
 * them". A kernel that prints the reason clears it; an older one does not, so what the register says there may be of an
 * earlier reset, which is said unless the reading of the start before did not hold it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ResetReason {

    /** The stored key of a server record's last reading. */
    static final String KEY = "reset_reason";

    /** The bits the kernel's table names (s5_reset_reason_txt in arch/x86/kernel/cpu/amd.c); any other says nothing. */
    static final List<Integer> NAMED = List.of(0, 1, 2, 4, 9, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 29,
        30, 31);

    private static final Pattern SAID = Pattern.compile("(kernel|register) 0x([0-9a-f]{8})");

    private static final int READ_SECONDS = 30;

    private ResetReason() {
    }

    /**
     * Reads why the machine's present start came about and keeps it, once per start.
     *
     * @param started  whether the machine is seen to have started just now: it is then asked whatever its helper is
     *                 known as; else only a helper known to say it is asked, so an older one costs nothing each minute
     * @param previous the start before that one, null where it is not known
     */
    static void keep(@NonNull Row server, @NonNull String boot, boolean started, @Nullable String previous) {
        Map<?, ?> kept = kept(server);
        if (kept != null && boot.equals(kept.get("boot"))
                || !started && PrivilegedHelperCheck.installed(server) < PrivilegedHelper.Verb.RESET_REASON.since()) {
            return;
        }
        HostShell shell = HostShell.forHost(server);
        HostShell.Result answer = shell.run(PrivilegedHelper.throughHelper(shell, PrivilegedHelper.Verb.RESET_REASON),
            READ_SECONDS);
        if (!answer.ok() && PrivilegedHelper.lacks(answer.text())) {
            return;
        }
        Matcher said = SAID.matcher(answer.ok() ? answer.text().strip() : "");
        long value = said.matches() ? Long.parseLong(said.group(2), 16) : 0;
        boolean cleared = said.matches() && said.group(1).equals("kernel");
        ServerRecords.change(server.get(HostModel.ID), stored -> {
            // Only a bit that was read not to be there in the very start before is known to be of this reset.
            Map<?, ?> before = kept(stored);
            boolean compares = before != null && previous != null && previous.equals(before.get("boot"))
                && before.containsKey("value");
            long fresh = cleared ? value : compares ? value & ~valueOf(before, "value") : 0;
            HostPreflight.recordKeyed(stored, Map.of(KEY, said.hasMatch()
                ? Map.of("boot", boot, "value", value, "fresh", fresh) : Map.of("boot", boot)), Now.instant());
        });
    }

    /** @return why that start of the machine came about, in words: always some, also where nothing is known */
    static @NonNull Microcopy words(@NonNull Row server, @NonNull String boot) {
        Row stored = Models.get(HostModel.class).findById(server.get(HostModel.ID));
        Map<?, ?> kept = stored == null ? null : kept(stored);
        if (kept == null || !boot.equals(kept.get("boot"))) {
            return HohenheimMicrocopy.RESET_REASON.of("not_said");
        }
        Microcopy named = words(valueOf(kept, "fresh"));
        if (named != null) {
            return HohenheimMicrocopy.RESET_REASON.of("said").withArg("reasons", named);
        }
        Microcopy older = words(valueOf(kept, "value"));
        return older == null ? HohenheimMicrocopy.RESET_REASON.of("not_said")
            : HohenheimMicrocopy.RESET_REASON.of("said_maybe_earlier").withArg("reasons", older);
    }

    private static @Nullable Map<?, ?> kept(@NonNull Row server) {
        return server.get(HostModel.CAPABILITIES) instanceof Map<?, ?> all && all.get(KEY) instanceof Map<?, ?> stored
            ? stored : null;
    }

    private static long valueOf(@NonNull Map<?, ?> kept, @NonNull String key) {
        return kept.get(key) instanceof Number number ? number.longValue() : 0;
    }

    /** @return every named reason of the value, null where it holds none */
    private static @Nullable Microcopy words(long value) {
        Microcopy all = null;
        for (int bit : NAMED) {
            if ((value >> bit & 1) == 1) {
                Microcopy one = HohenheimMicrocopy.RESET_REASON.of("bit_" + bit);
                all = all == null ? one : HohenheimMicrocopy.RESET_REASON.of("both").withArg("first", all)
                    .withArg("second", one);
            }
        }
        return all;
    }
}
