package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.host.ServerGlassView;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceBackupModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceStatus;
import be.elevenways.hohenheim.model.LocalNetworkModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.host.DiskFill;
import be.elevenways.hohenheim.server.host.HostReadings;
import be.elevenways.hohenheim.server.host.ServerScreens;
import be.elevenways.hohenheim.server.instance.InstanceStatusReconciler;
import be.elevenways.hohenheim.server.instance.StatusDoubt;
import be.elevenways.hohenheim.server.traffic.UsageTrouble;
import be.elevenways.hohenheim.traffic.UsageView;
import be.elevenways.plumage.component.StatusDotStatus;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.wording.ByteShare;
import be.elevenways.protoblast.common.i18n.wording.DateStyle;
import be.elevenways.protoblast.common.i18n.wording.Reader;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.RelativeUnits;
import be.elevenways.protoblast.common.time.ZoneClock;
import be.elevenways.protoblast.common.value.Percent;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.time.OfficeZone;
import be.elevenways.zenit.server.http.ExternalUrls;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The picture of a server's machine itself on its own screen (board FO163 screen 1), built from the reads its pages
 * already show and nothing measured anew: its kept minute reading (HostReadings, its Overview's figures and Disks), the
 * apps every record of the machine lists (HostOverviewState.Placed: its Docker and its Incus apps alike) with their
 * stored state, their newest backups and the machine's local network's read address. What needs attention is only
 * what Hohenheim already calls attention: an app stopped by itself (ERROR), a disk its one disk judgement finds filling
 * up (DiskFill), a backup whose newest run failed.
 *
 * AIDEV-NOTE: every word is resolved here on the office clock (OfficeZone.reader), whoever reads it: the glass is
 * nobody's screen. A figure that cannot be read says "not known" and nothing throws, so a server that stopped
 * answering still draws its picture. No app's address, no person and no secret is ever in it: a passer-by reads it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class ServerGlass {

    /** How many apps the glass lists; the others are counted on one line (ruling on board FO163, not drawn). */
    static final int APPS_SHOWN = 8;

    /** How long after the server started the glass says it just started, its apps "starting" until seen running. */
    static final Duration JUST_STARTED = Duration.ofMinutes(10);

    private ServerGlass() {
    }

    /**
     * One app as the glass says it: its words, its mark, whether it counts as running and needs attention.
     *
     * @param runtime the row whose status speaks for it: an application's serving release, else the app itself
     */
    private record Shown(@NonNull Row app, @NonNull Row runtime, @NonNull Microcopy state,
                         @NonNull StatusDotStatus dot, boolean running, boolean starting, boolean trouble) {
    }

    /**
     * @param reader the page's reader, whose language the words are in
     * @return the server's machine itself as its screen draws it now: named as a person knows it, with every record's
     *         apps; a machine of one record draws exactly what that record's picture drew before machines had one
     */
    static @NonNull ServerGlassView of(@NonNull Row server, @NonNull AccessContext reader) {
        Reader words = OfficeZone.reader(reader);
        MessageResolver resolver = reader.messageResolver();
        ServerScreens.Machine machine = ServerScreens.machineOf(server);
        String name = machine.name();
        HostReadings.Usage usage = HostReadings.freshUsageOf(server);
        Instant upSince = usage == null ? null : usage.upSince();
        boolean justStarted = upSince != null && upSince.isAfter(Now.instant().minus(JUST_STARTED));

        List<Shown> apps = new ArrayList<>();
        List<Integer> serverIds = new ArrayList<>();
        for (Row record : machine.records()) {
            serverIds.add(record.get(HostModel.ID));
            List<Row> placed = HostOverviewState.Placed.on(record.get(HostModel.ID)).instances();
            Set<Integer> placedIds = new HashSet<>();
            for (Row app : placed) {
                placedIds.add(app.get(InstanceModel.ID));
            }
            Function<Row, Row> runtimes = AppRuntimes.among(placed);
            for (Row app : placed) {
                // A release beside its application is that one app: said once, by the application's name.
                int owner = ApplicationReleases.linkOwnerOf(app);
                if (owner == (int) app.get(InstanceModel.ID) || !placedIds.contains(owner)) {
                    apps.add(shown(app, runtimes.apply(app), record, justStarted ? upSince : null, words));
                }
            }
        }
        apps.sort(Comparator.comparing((Shown shown) -> !shown.trouble())
            .thenComparing(shown -> String.valueOf((Object) shown.app().get(InstanceModel.NAME))));
        int running = (int) apps.stream().filter(Shown::running).count();
        int starting = (int) apps.stream().filter(Shown::starting).count();

        List<UsageView.Disk> disks = disksOf(server, usage);
        List<ServerGlassView.Meter> meters = meters(usage, disks, words, resolver);
        List<Microcopy> attention = new ArrayList<>();
        for (Shown shown : apps) {
            if (shown.trouble()) {
                attention.add(stopped(shown.app(), shown.runtime(), "glass_trouble_"));
            }
        }
        for (UsageView.Disk disk : disks) {
            if (disk.tone() != null) {
                attention.add(glass("glass_trouble_disk").withArg("disk",
                    UsageTrouble.diskWords(Map.of(disk.key(), disk.name()), disk.key())));
            }
        }
        List<Microcopy> lately = new ArrayList<>();
        List<String> failed = backups(apps, lately, words);
        if (!failed.isEmpty()) {
            attention.add(glass("glass_trouble_backups").withArg("apps",
                Microcopy.list(failed.stream().map(Microcopy::literal).toList())));
        }
        lately.add(upSince == null ? glass("glass_started_unknown").withArg("server", name)
            : glass("glass_started").withArg("when", Wording.momentInSentence(words, upSince, DateStyle.NUMERIC)));
        if (attention.isEmpty()) {
            lately.add(glass("glass_calm"));
        }

        List<ServerGlassView.App> listed = new ArrayList<>();
        for (Shown shown : apps.subList(0, Math.min(APPS_SHOWN, apps.size()))) {
            listed.add(new ServerGlassView.App(String.valueOf((Object) shown.app().get(InstanceModel.ID)),
                String.valueOf((Object) shown.app().get(InstanceModel.NAME)), say(shown.state(), words, resolver),
                shown.dot()));
        }
        List<Shown> hidden = apps.subList(Math.min(APPS_SHOWN, apps.size()), apps.size());
        long hiddenRunning = hidden.stream().filter(Shown::running).count();
        Microcopy more = hidden.isEmpty() ? null : hiddenRunning == hidden.size()
            ? glass("glass_more_running").withArg("count", hidden.size())
            : glass("glass_more_mixed").withArg("count", hidden.size()).withArg("running", hiddenRunning);

        Microcopy started = !justStarted ? null
            : (apps.isEmpty() ? glass("glass_just_started_alone")
                : running == apps.size() ? glass("glass_just_started_all")
                : starting == apps.size() - running ? glass("glass_just_started_others")
                : glass("glass_just_started_some").withArg("starting", starting))
                .withArg("server", name)
                .withArg("ago", Wording.relative(words, upSince, resolver, RelativeUnits.ONE))
                .withArg("running", running).withArg("count", apps.size());
        Microcopy heading = apps.isEmpty() ? glass("glass_apps_none").withArg("server", name)
            : justStarted ? HohenheimMicrocopy.USAGE.of("apps_title")
            : glass("glass_apps").withArg("running", running).withArg("count", apps.size());

        List<String> latelySaid = new ArrayList<>();
        for (Microcopy line : lately) {
            latelySaid.add(say(line, words, resolver));
        }
        List<String> attentionSaid = new ArrayList<>();
        for (Microcopy line : attention) {
            attentionSaid.add(say(line, words, resolver));
        }
        return new ServerGlassView(name, say(addressOf(serverIds), words, resolver),
            attentionSaid.isEmpty() ? null : String.join(" ", attentionSaid),
            started == null ? null : say(started, words, resolver), say(heading, words, resolver), listed,
            more == null ? null : say(more, words, resolver), meters, latelySaid,
            say(manage(), words, resolver));
    }

    /**
     * @param runtime the row whose status speaks for the app ({@link AppRuntimes})
     * @param server  the server's record; one Hohenheim cannot ask leaves its apps' state not known
     * @param upSince when the server started, while it just did: an app not seen running since then is starting, and
     *                one stopped does not start by itself; null otherwise
     * @return the app as the glass says it, by its stored status's member (an unknown token: its state is not known)
     */
    private static @NonNull Shown shown(@NonNull Row app, @NonNull Row runtime, @NonNull Row server,
                                        @Nullable Instant upSince, @NonNull Reader words) {
        InstanceStatus status = InstanceStatus.forToken(runtime.get(InstanceModel.STATUS));
        if (status == null || (status == InstanceStatus.RUNNING || status == InstanceStatus.STARTING)
                && StatusDoubt.serverUnread(runtime, server)) {
            return new Shown(app, runtime, glass("glass_app_unknown"), StatusDotStatus.OFFLINE, false, false, false);
        }
        Shown starting = new Shown(app, runtime, glass("glass_app_starting"), StatusDotStatus.OFFLINE, false, true,
            false);
        return switch (status) {
            case RUNNING -> {
                Instant observed = runtime.get(InstanceModel.STATUS_OBSERVED_AT);
                Instant since = runtime.get(InstanceModel.STARTED_AT);
                boolean seen = upSince == null || observed != null && observed.isAfter(upSince)
                    || since != null && since.isAfter(upSince);
                yield !seen ? starting : new Shown(app, runtime, since == null ? glass("glass_app_running")
                    : glass("glass_app_since").withArg("today",
                        sameDay(words, since, Now.instant()) ? "yes" : "no")
                    .withArg("at", since), StatusDotStatus.ONLINE, true, false, false);
            }
            case STARTING -> starting;
            case CREATED -> new Shown(app, runtime, glass("glass_app_created"), StatusDotStatus.OFFLINE, false, false,
                false);
            case STOPPED -> new Shown(app, runtime, glass(upSince == null ? "glass_app_stopped"
                : "glass_app_stays_stopped"), StatusDotStatus.OFFLINE, false, false, false);
            case ERROR -> new Shown(app, runtime, stopped(app, runtime, "glass_app_"), StatusDotStatus.DESTRUCTIVE,
                InstanceStatusReconciler.runningAfterError(runtime), false, true);
            case CAPTURING -> new Shown(app, runtime, glass("glass_app_capturing"), StatusDotStatus.ONLINE, true, false,
                false);
            case RESTORING -> new Shown(app, runtime, glass("glass_app_restoring"), StatusDotStatus.OFFLINE, false,
                false, false);
            case MIGRATING -> new Shown(app, runtime, glass("glass_app_moving"), StatusDotStatus.OFFLINE, false, false,
                false);
            case DESTROYING -> new Shown(app, runtime, glass("glass_app_removing"), StatusDotStatus.OFFLINE, false,
                false, false);
        };
    }

    /**
     * @param prefix the words' place: an app's line ({@code glass_app_}) or the attention sentence
     *               ({@code glass_trouble_})
     * @return what stopped an app in ERROR, by its stored stoppage (WorkloadErrors), at the moment it was stamped
     */
    private static @NonNull Microcopy stopped(@NonNull Row app, @NonNull Row runtime, @NonNull String prefix) {
        if (InstanceStatusReconciler.runningAfterError(runtime)) {
            return glass(prefix + "running_after_error").withArg("app", app.get(InstanceModel.NAME));
        }
        String kind = switch (WorkloadErrors.stoppageOf(runtime)) {
            case AFTER_ERROR -> "stopped_itself";
            case START_FAILED -> "not_started";
            case DEPLOY_FAILED -> "deploy_failed";
        };
        Instant at = runtime.get(InstanceModel.STOPPAGE_AT);
        return glass(prefix + kind).withArg("app", String.valueOf((Object) app.get(InstanceModel.NAME)))
            .withArg("known", at == null ? "no" : "yes").withArg("at", at);
    }

    /**
     * AIDEV-NOTE: a disk is never shown by its mount point here (the glass is read by passers-by): one no storage area
     * names reads "Disk", the next "Disk 2". A server with no first storage area cannot be stored through its model
     * (HostModel's create hook, M018, M020) and StorageAreas fails closed on one; the glass then says its disks are not
     * known and draws the rest, since it never throws.
     *
     * @return the server's disks as its page's Disks card reads them, none when they cannot be read
     */
    private static @NonNull List<UsageView.Disk> disksOf(@NonNull Row server, HostReadings.@Nullable Usage usage) {
        try {
            return UsageScreens.disks(server, usage, Map.of(), count -> count == 1 ? glass("glass_disk")
                : glass("glass_disk_numbered").withArg("number", count));
        } catch (IllegalStateException unplanted) {
            return List.of();
        }
    }

    /** @return Processor, Memory and each disk its page's Disks card draws, each figure in words or not known */
    private static @NonNull List<ServerGlassView.Meter> meters(HostReadings.@Nullable Usage usage,
                                                             @NonNull List<UsageView.Disk> disks,
                                                             @NonNull Reader words,
                                                             @Nullable MessageResolver resolver) {
        List<ServerGlassView.Meter> meters = new ArrayList<>();
        Long processor = usage == null ? null : HostReadings.shareOf(usage.processorCores(), usage.cores());
        meters.add(new ServerGlassView.Meter("processor",
            say(HohenheimMicrocopy.USAGE.of("processor_title"), words, resolver),
            say(processor == null ? glass("glass_not_known")
                : HohenheimMicrocopy.USAGE.of("percent").withArg("share", Percent.of(processor)), words, resolver),
            processor == null ? null : (int) Math.min(100, Math.max(0, processor)), null, null));
        boolean memoryKnown = usage != null && usage.totalBytes() > 0;
        meters.add(new ServerGlassView.Meter("memory",
            say(HohenheimMicrocopy.USAGE.of("memory_title"), words, resolver),
            say(!memoryKnown ? glass("glass_not_known") : HohenheimMicrocopy.USAGE.of("disk_shown")
                .withArg("share", new ByteShare(usage.usedBytes(), usage.totalBytes())), words, resolver),
            !memoryKnown ? null : DiskFill.meterPercent(usage.usedBytes(), usage.totalBytes()), null, null));
        if (disks.isEmpty()) {
            meters.add(new ServerGlassView.Meter("disk",
                say(HohenheimMicrocopy.SERVER_OVERVIEW.of("disk_capacity"), words, resolver),
                say(glass("glass_not_known"), words, resolver), null, null, null));
        }
        int other = 0;
        for (UsageView.Disk disk : disks) {
            // The meter's key is never the mount point either: the page's markup is read too.
            String key = "/".equals(disk.key()) ? "system" : "disk-" + ++other;
            meters.add(new ServerGlassView.Meter(key, say(disk.name(), words, resolver),
                say(disk.shown(), words, resolver), disk.percent(), DiskFill.HIGH.fromPercent(),
                DiskFill.CRITICAL.fromPercent()));
        }
        return meters;
    }

    /**
     * Says the apps' completed backups as one line of lately: every app's newest run, and the newest completed one of
     * those not failing now; two reads however many apps there are. A failed one is said once, in the attention
     * sentence, never again here.
     *
     * @return the names of the apps whose newest backup failed, by name
     */
    private static @NonNull List<String> backups(@NonNull List<Shown> apps, @NonNull List<Microcopy> lately,
                                                 @NonNull Reader words) {
        List<Integer> ids = apps.stream().map(shown -> (Integer) shown.app().get(InstanceModel.ID)).toList();
        InstanceBackupModel backups = Models.get(InstanceBackupModel.class);
        Map<Integer, Row> newest = ids.isEmpty() ? Map.of() : backups.newestOfEach(ids);
        Map<Integer, Row> complete = ids.isEmpty() ? Map.of() : backups.newestCompleteOfEach(ids);
        List<String> failed = new ArrayList<>();
        int backedUp = 0;
        Instant last = null;
        for (Shown shown : apps) {
            Integer id = shown.app().get(InstanceModel.ID);
            Row run = newest.get(id);
            if (run != null && InstanceBackupModel.STATUS_FAILED.equals(run.get(InstanceBackupModel.STATUS))) {
                failed.add(String.valueOf((Object) shown.app().get(InstanceModel.NAME)));
                continue;
            }
            Row done = complete.get(id);
            Instant at = done == null ? null : done.get(InstanceBackupModel.CREATED_AT);
            if (at != null) {
                backedUp++;
                last = last == null || at.isAfter(last) ? at : last;
            }
        }
        if (last != null) {
            lately.add(glass("glass_backups_all").withArg("count", backedUp)
                .withArg("when", Wording.momentInSentence(words, last, DateStyle.NUMERIC)));
        } else if (failed.isEmpty()) {
            lately.add(glass("glass_backups_none"));
        }
        return failed;
    }

    /**
     * @return the machine's own address on its local network in words, as the last read of any of its records' local
     *         network said it (the record that declares a {@code lan_parent} holds one), or not known
     */
    private static @NonNull Microcopy addressOf(@NonNull List<Integer> serverIds) {
        String address = null;
        for (Row network : Models.get(LocalNetworkModel.class).find()
                .where(LocalNetworkModel.SERVER_ID.in(serverIds)).all()) {
            String read = network.get(LocalNetworkModel.ADDRESS);
            if (address == null && read != null && !read.isBlank()) {
                address = read;
            }
        }
        return address == null ? glass("glass_address_unknown") : glass("glass_address").withArg("address", address);
    }

    /** @return the foot's line: the panel's own address to open, or Hohenheim's panel where none is set */
    private static @NonNull Microcopy manage() {
        String base = ExternalUrls.configuredBase();
        String host = null;
        if (base != null) {
            try {
                host = URI.create(base).getHost();
            } catch (IllegalArgumentException unparsed) {
                host = null;
            }
        }
        return host == null ? glass("glass_manage_panel") : glass("glass_manage").withArg("address", host);
    }

    /** @return whether the two moments fall on one day of the reader's wall calendar */
    private static boolean sameDay(@NonNull Reader words, @NonNull Instant at, @NonNull Instant other) {
        ZoneClock clock = ZoneClock.SEAM.require();
        return clock.localDateTimeAt(words.zoneId(), at).toLocalDate()
            .equals(clock.localDateTimeAt(words.zoneId(), other).toLocalDate());
    }

    private static @NonNull String say(@NonNull Microcopy copy, @NonNull Reader words,
                                       @Nullable MessageResolver resolver) {
        return copy.resolve(words, resolver);
    }

    private static @NonNull Microcopy glass(@NonNull String key) {
        return HohenheimMicrocopy.SERVER_OVERVIEW.of(key);
    }
}
