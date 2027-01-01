package be.elevenways.hohenheim.server.task;

import be.elevenways.hohenheim.server.security.VisitorCountries;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.EarlierSshBans;
import be.elevenways.hohenheim.server.security.CountryGate;
import be.elevenways.hohenheim.server.security.KnownPeople;
import be.elevenways.hohenheim.server.security.LinkedServerHostnames;
import be.elevenways.hohenheim.server.security.ListedNetworks;
import be.elevenways.hohenheim.server.security.NeededServers;
import be.elevenways.hohenheim.server.security.NeverBanHostnames;
import be.elevenways.hohenheim.server.security.SharedLifts;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Deactivates expired ban rows (nftables already kernel-expired their
 * elements), resyncs the kernel sets when a firewall call failed since the last
 * resync, and re-resolves never_ban hostname entries as an hourly safety net;
 * setting changes also refresh asynchronously. DNS never runs on a request/ban path.
 * The networks run by criminals ({@link ListedNetworks}) and the countries' ({@link CountryGate}) are renewed and counted.
 * Last, the servers sharing the spam service hear of lifts and are heard ({@link SharedLifts}).
 */
public class SecuritySweep extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("security_sweep");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull SecuritySweep newTask() {
        return new SecuritySweep();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.bootAndCron("14 * * * *")),
            HohenheimRoles.Role.FIREWALL);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        sweep();
    }

    /**
     * @throws RuntimeException on failure -- recorded by the task system as FAILED
     */
    public static void sweep() {
        // First: a failed expiry sweep must not delay hostname protection.
        NeverBanHostnames.INSTANCE.refresh();
        LinkedServerHostnames.INSTANCE.refresh();
        NeededServers.INSTANCE.refresh();
        BanService.refreshDeliveryNetworks();
        int expired = BanService.INSTANCE.deactivateExpired();
        if (expired > 0) {
            Blast.log("TASK: SecuritySweep deactivated", expired, "expired bans");
        }
        // A stored ban the firewall refused (or a lift it missed) reaches the kernel here at the latest, and an address
        // protected since its ban leaves it.
        if (BanService.INSTANCE.reconcileKernel()) {
            Blast.log("TASK: SecuritySweep resynced the firewall's ban sets: a firewall call failed or a protection changed");
        }
        KnownPeople.INSTANCE.forget();
        ListedNetworks.INSTANCE.refresh();
        CountryGate.INSTANCE.refresh();
        VisitorCountries.INSTANCE.refresh();
        SharedLifts.INSTANCE.sweep();
        EarlierSshBans.INSTANCE.tell();
        BanService.INSTANCE.learnUses();
        SpamserviceConnection.get().askFeeds();
    }
}
