package be.elevenways.hohenheim.server.cli;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.host.HostAdmission;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.setting.ContentLocales;
import be.elevenways.zenit.common.validation.Violation;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.cli.OfflineCommand;
import be.elevenways.zenit.server.cli.OfflineCommandContext;
import be.elevenways.zenit.server.cli.OfflineCommandException;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.stream.Collectors;

/**
 * Runs the host page's Check and admit on THIS machine's own host ({@code --check-local-host}): every preflight check,
 * then admission when the required ones pass, else a refusal naming the checks that failed.
 *
 * AIDEV-NOTE: the installer calls it after migrating, so a fresh install's local host takes its operator's own apps
 * without a hand admission (the fresh-install rehearsal of 2026-11-30 found it waiting and every app refused). It is
 * {@link HostAdmission#checkAndAdmit}, the panel verb's own body, never a second admission rule; the local row is
 * created if missing exactly as the SEED stage does ({@link HostModel#localHostId}). It runs as declared system work
 * (the host probe's purpose): an offline command has no caller, and the write invariants refuse work with none.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class CheckLocalHostCommand implements OfflineCommand {

    public static final String FLAG = "--check-local-host";

    @Override
    public @NonNull String flag() {
        return FLAG;
    }

    @Override
    public @NonNull String describe() {
        return "run every check on this machine's own host and admit it when the required ones pass (the host page's"
            + " Check and admit); a refusal names each check that failed";
    }

    @Override
    public void run(@NonNull OfflineCommandContext context) {
        String[] told = new String[1];
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.HOST_PROBE, () -> {
            Row local = Models.get(HostModel.class).findById(HostModel.localHostId());
            try {
                told[0] = words(HostAdmission.checkAndAdmit(local));
            } catch (Violations refused) {
                throw new OfflineCommandException(refused.all().stream().map(Violation::message)
                    .map(CheckLocalHostCommand::words).collect(Collectors.joining("; ")));
            }
        });
        context.print(told[0]);
    }

    /** @return the words in the installation's default content locale, as every offline line reads */
    private static @NonNull String words(@NonNull Microcopy copy) {
        return ContentLocales.forSender(copy, null);
    }
}
