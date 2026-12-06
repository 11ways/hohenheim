package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.PreflightStatus;
import be.elevenways.hohenheim.server.host.HostPreflight;
import be.elevenways.hohenheim.server.host.IncusPreflight;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.incus.IncusClients;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.setting.ContentLocales;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs the Incus preflight against THIS machine's own daemon over its unix socket ({@code --check-local-incus}), as
 * the service user, and prints each check; any check that did not pass refuses, naming each. With
 * {@code --lan-parent <interface>} it also admits that interface as a server row declaring it as its
 * {@code lan_parent} would have it admitted.
 *
 * AIDEV-NOTE: the installer calls it after initialising Incus, to prove the socket reaches the daemon as the service
 * user and that the battery a server row would run is green, before anyone enrols the row. It is
 * {@link IncusPreflight#run}, never a second battery, and never the kernel probe: that makes a container from the
 * image server, which admission runs when the operator admits the server, so the last line says so. "Passed" is said
 * only when every check it ran passed, advice included; a check whose question was not answered is said as such.
 * Nothing is stored, since no server row may exist yet (a machine is ONE runtime per row, see install-host.sh).
 *
 * AIDEV-NOTE: the installer names the bridge its {@code --lan-bridge} made or kept as {@code --lan-parent}, so the
 * bridge is proven joinable as {@code bridged} by Hohenheim's own rule ({@link IncusPreflight#run(IncusClient, String)})
 * at install time, before the operator enrols the row that names it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CheckLocalIncusCommand implements OfflineCommand {

    public static final String FLAG = "--check-local-incus";

    /** The option naming the interface to admit as the machine's {@code lan_parent}. */
    public static final String LAN_PARENT = "--lan-parent";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull String describe() {
        return "run the Incus checks against this machine's own Incus daemon over its unix socket and print each;"
            + " a refusal names each required check that failed; " + LAN_PARENT + " <interface> also admits that"
            + " interface as the server's lan_parent";
    }

    @Override
    public @NonNull Needs needs() {
        return Needs.SETTINGS;
    }

    @Override
    public void run(@NonNull OfflineCommandContext context) {
        check(context, IncusClients.local());
    }

    /** {@link #run} against {@code incus}: the daemon this machine's socket reaches, or a test's. */
    static void check(@NonNull OfflineCommandContext context, @NonNull IncusClient incus) {
        HostPreflight.Report report = IncusPreflight.run(incus, context.option(LAN_PARENT));
        List<String> unpassed = new ArrayList<>();
        for (HostPreflight.Check check : report.checks()) {
            PreflightStatus status = PreflightStatus.fromToken(check.status());
            boolean unanswered = !status.passed() && check.found() != null && check.found().finding().unanswered();
            Microcopy detail = check.found() != null ? check.found().words() : Microcopy.literal(check.detail());
            context.print(words(HohenheimMicrocopy.SERVER.of("local_incus_check")
                .withArg("check", HostPreflight.checkLabel(check.name()))
                .withArg("status", unanswered ? HohenheimMicrocopy.SERVER.of("local_incus_unanswered")
                    : status.shownFor(check.required()).label())
                .withArg("detail", detail)));
            if (!status.passed()) {
                unpassed.add(words(HostPreflight.checkLabel(check.name())));
            }
        }
        if (!report.passed() || !unpassed.isEmpty()) {
            throw new OfflineCommandException(words(HohenheimMicrocopy.SERVER.of("local_incus_refused")
                .withArg("checks", String.join(", ", unpassed))));
        }
        context.print(words(HohenheimMicrocopy.SERVER.of("local_incus_passed")));
    }

    /** @return the words in the installation's default content locale, as every offline line reads */
    private static @NonNull String words(@NonNull Microcopy copy) {
        return ContentLocales.forSender(copy, null);
    }
}
