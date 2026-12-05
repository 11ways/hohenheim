package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * THE home of what a server does to leave a card given whole to a virtual machine alone from its first moment: the
 * kernel setting that keeps cards apart and the list of cards set aside, both through its privileged helper
 * ({@link PrivilegedHelper.Verb#DEVICE_START}, {@link PrivilegedHelper.Verb#DEVICE_ASIDE}).
 *
 * AIDEV-NOTE: there is no prepare step and no stored flag: giving a card whole is the one act, and what waits for the
 * server's restart is read back by its heartbeat as a fact ({@link HostDevices.Reading#waits}). Each call refuses in
 * words before anything is written: a missing program by the one refusal of {@link ServerPrograms}, an older helper
 * by its guard, and whatever the helper's own check of the machine refuses (a card the machine needs for itself).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CardsApart {

    /** How long one helper call may take: a rebuild of every initramfs of the machine (32 s for one, measured). */
    private static final long HELPER_SECONDS = 600;

    private CardsApart() {
    }

    /**
     * Leaves these cards alone from the server's next start on, after writing the kernel setting that keeps cards
     * apart where that is asked; a card no driver of the server holds goes to vfio-pci at once.
     *
     * @param cards   each PCI address with its {@code <vendor>:<device>}, every function of every card given together
     * @param setting whether the kernel setting is written first (the server cannot keep cards apart without it)
     * @throws DomainRefusal {@code host_program_missing} for a program the helper runs that is missing, else
     *                       {@code device_refused} in the helper's words
     */
    public static void setAside(@NonNull Row server, @NonNull Map<String, String> cards, boolean setting) {
        HostShell shell = HostShell.forHost(server);
        String name = ServerPrograms.nameOf(server);
        List<ServerProgram> needed = new ArrayList<>(List.of(ServerPrograms.UPDATE_INITRAMFS,
            ServerPrograms.LSINITRAMFS, ServerPrograms.MODPROBE));
        if (setting) {
            needed.add(ServerPrograms.UPDATE_GRUB);
        }
        Map<String, Boolean> present = ServerProgramCheck.ask(shell, needed);
        for (ServerProgram program : needed) {
            if (Boolean.FALSE.equals(present.get(program.command()))) {
                throw ServerPrograms.refusal(program, name, HohenheimMicrocopy.HOST_PROGRAM.of(
                    program == ServerPrograms.UPDATE_GRUB ? "consequence_kernel_setting" : "consequence_cards_apart")
                    .withArg("server", name));
            }
        }
        if (setting) {
            run(shell, name, PrivilegedHelper.Verb.DEVICE_START);
        }
        for (Map.Entry<String, String> card : cards.entrySet()) {
            run(shell, name, PrivilegedHelper.Verb.DEVICE_ASIDE, "add", card.getKey(), card.getValue());
        }
    }

    /**
     * Takes every card set aside that no given row holds any more off the list, then reads the server again: its own
     * driver takes each again at the server's next start.
     *
     * @param held the PCI addresses the server's given rows still hold whole
     * @throws DomainRefusal {@code device_refused} in the helper's words
     */
    public static void release(@NonNull Row server, HostDevices.@NonNull Reading reading, @NonNull Set<String> held) {
        HostShell shell = HostShell.forHost(server);
        String name = ServerPrograms.nameOf(server);
        boolean released = false;
        for (Map.Entry<String, String> card : reading.prepared().aside().entrySet()) {
            if (!held.contains(card.getKey())) {
                run(shell, name, PrivilegedHelper.Verb.DEVICE_ASIDE, "remove", card.getKey(), card.getValue());
                released = true;
            }
        }
        if (released) {
            HostDevices.observe(server);
        }
    }

    /** Runs one verb through the server's helper; refused in its words, the last line it said, when it did not. */
    private static void run(@NonNull HostShell shell, @NonNull String server, PrivilegedHelper.@NonNull Verb verb,
                            @NonNull String... args) {
        HostShell.Result result = shell.run(PrivilegedHelper.throughHelper(shell, verb, args), HELPER_SECONDS);
        if (!result.ok()) {
            throw new DomainRefusal(HohenheimRefusalReason.DEVICE_REFUSED, "helper " + verb.token() + " refused on "
                + server + ": " + result.text(), refusedWords(server, result.text()));
        }
    }

    /** @return the helper's refusal as an operator reads it: its last line, without the helper's own prefix */
    private static @NonNull Microcopy refusedWords(@NonNull String server, @NonNull String said) {
        String last = "";
        for (String line : said.split("\n")) {
            if (!line.isBlank()) {
                last = line.trim();
            }
        }
        String prefix = "hohenheim-helper: refused: ";
        return HohenheimMicrocopy.VIOLATIONS.of("device_prepare_refused").withArg("server", server)
            .withArg("said", last.startsWith(prefix) ? last.substring(prefix.length()) : last);
    }
}
