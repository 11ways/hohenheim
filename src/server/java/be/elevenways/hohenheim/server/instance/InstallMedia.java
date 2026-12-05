package be.elevenways.hohenheim.server.instance;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.DeviceType;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceDeviceModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.docker.HostService;
import be.elevenways.hohenheim.server.host.HostKeys;
import be.elevenways.hohenheim.server.incus.IncusClient;
import be.elevenways.hohenheim.server.runtime.IncusInstanceRuntime;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FieldOption;
import be.elevenways.protoblast.common.async.ProgressSink;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.validation.UrlPolicy;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.net.BodySink;
import be.elevenways.zenit.server.net.FetchFailure;
import be.elevenways.zenit.server.net.FetchOutcome;
import be.elevenways.zenit.server.net.FetchRequest;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.net.PinnedFetcher;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Operator-published install media (ISO volumes) on one Incus host: the storage half
 * of the interactive-install lane. Media lives in the host's OWN managed pool (the
 * same pool the device lane places volumes in, one authority --
 * {@link IncusInstanceRuntime#managedPoolNameOf}), is per-host exactly like a
 * prepared image, and is referenced by cdrom device rows by NAME.
 *
 * Every entry here is operator work behind the admin permission (the endpoints
 * declare it); this class still refuses non-Incus hosts by name rather than by NPE.
 */
public final class InstallMedia {

    /** Media volume names become daemon volume names; same shape as device names. */
    private static final String NAME_PATTERN = "[a-z0-9][a-z0-9._-]{0,60}";

    /**
     * Hard cap on one fetched ISO. Dual-layer DVD media tops out under 9 GB and every
     * OS install ISO in circulation fits well under this; a cap is what keeps a typoed
     * URL from filling the controller's disk.
     */
    public static final long MAX_ISO_BYTES = ByteUnit.GIGABYTE.bytes(16);

    /** @return the refusal of a download larger than {@link #MAX_ISO_BYTES}, the cap worded for its reader */
    public static @NonNull Violations downloadTooLarge() {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("media_too_large").withArg("cap", MAX_ISO_BYTES));
    }

    private static final UrlPolicy FETCH_POLICY = UrlPolicy.builder()
        .schemes("http", "https")
        .build();

    /** The whole-exchange bound of one fetch: 16 GiB at roughly 2.3 MB/s, then refused. */
    static final Duration FETCH_DEADLINE = Duration.ofHours(2);

    /**
     * THE fetch of a media URL: public addresses only, every redirect hop re-checked and
     * pinned, one deadline over the whole exchange and the ISO cap on the decoded body.
     *
     * AIDEV-NOTE: public-internet only although only an operator reaches this lane. The
     * fetch runs ON the controller, so a private URL (the cloud metadata address, a
     * loopback admin port, another host's LAN service) is the controller's network
     * reached on someone's say-so; a stolen operator session must not turn this form into
     * that. An ISO on a private mirror has a lane already: the operator uploads it
     * (HOST_MEDIA_UPLOAD), which moves bytes the operator holds and reaches nothing.
     */
    private static final PinnedFetcher FETCHER = PinnedFetcher.builder(OutboundUrlGuard.PUBLIC_INTERNET)
        .connectTimeout(Duration.ofSeconds(30))
        .deadline(FETCH_DEADLINE)
        .maxBodyBytes(MAX_ISO_BYTES)
        .redirects(PinnedFetcher.Redirects.follow(5))
        .userAgent("Hohenheim")
        .build();

    /** One listed medium: the volume name, its daemon-reported description and its size, null when unstated. */
    public record Medium(@NonNull String name, @Nullable String description, @Nullable Long bytes) {}

    private final @NonNull HostService servers;

    public InstallMedia() {
        this(new HostService());
    }

    InstallMedia(@NonNull HostService servers) {
        this.servers = servers;
    }

    /** The ISO volumes of one host's managed pool, name order. */
    public @NonNull List<Medium> listFor(@NonNull Row server) throws IOException {
        IncusClient incus = clientOf(server);
        String pool = IncusInstanceRuntime.managedPoolNameOf(incus);
        List<Medium> media = new ArrayList<>();
        for (var volume : incus.customVolumes(pool)) {
            if (!"iso".equals(volume.get("content_type"))) {
                continue;
            }
            String name = String.valueOf(volume.get("name"));
            String description = volume.get("description") instanceof String text
                && !text.isBlank() ? text : null;
            // An ISO volume states its size in bytes in its config (measured on daystrom 2026-12-05: "3356672").
            Long bytes = volume.get("config") instanceof Map<?, ?> config && config.get("size") != null
                ? RawValues.parsedLong(config.get("size")) : null;
            media.add(new Medium(name, description, bytes));
        }
        media.sort((a, b) -> a.name().compareTo(b.name()));
        return media;
    }

    /**
     * One host's ISO volumes as a pick's options, the volume's description beside its name.
     *
     * @return empty for a host that is gone, not Incus, holds no ISO or cannot be read right now (its Install media
     *         tab names why)
     */
    public @NonNull List<FieldOption<String>> optionsOn(@Nullable Integer serverId) {
        Row server = serverId == null ? null : Models.get(HostModel.class).findById(serverId);
        if (server == null || !HostModel.isIncus(server)) {
            return List.of();
        }
        try {
            return options(this.listFor(server), null);
        } catch (IOException unreadable) {
            return List.of();
        }
    }

    /**
     * Every Incus host's ISO volumes, grouped by host name: the pick of a create that has not been placed yet, so the
     * operator sees which host holds which ISO. A host that cannot be read offers nothing.
     */
    public @NonNull List<FieldOption<String>> optionsEverywhere() {
        List<FieldOption<String>> options = new ArrayList<>();
        for (Row server : Models.get(HostModel.class).find().all()) {
            if (!HostModel.isIncus(server)) {
                continue;
            }
            try {
                options.addAll(options(this.listFor(server), String.valueOf((Object) server.get(HostModel.NAME))));
            } catch (IOException unreadable) {
                Blast.log("INSTALL_MEDIA: media of", server.get(HostModel.NAME), "unreadable:",
                    unreadable.getMessage());
            }
        }
        return options;
    }

    /**
     * Why an install-media pick offers nothing, the one wording home of both picks: {@link #optionsOn} names its host,
     * {@link #optionsEverywhere} (a null host) says no host holds one.
     */
    public static @NonNull Microcopy noneReason(@Nullable Integer serverId) {
        return serverId == null ? HohenheimMicrocopy.INSTANCE_DEVICE.of("install_media_none_anywhere")
            : HohenheimMicrocopy.INSTANCE_DEVICE.of("install_media_none").withArg("host", HostModel.labelOf(serverId));
    }

    /**
     * Refuse install media the host does not hold, by name.
     *
     * @throws Violations {@code install_media_not_on_host}
     */
    public void requireOn(int serverId, @NonNull String name) {
        if (!this.absentOn(serverId, List.of(name)).isEmpty()) {
            throw Violations.ofField(InstanceOperations.INSTALL_MEDIA.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("install_media_not_on_host").withArg("media", name)
                    .withArg("host", HostModel.labelOf(serverId)));
        }
    }

    /**
     * The media of these names the host does not hold; a host that cannot be read holds none.
     *
     * @return the absent names, in the order given
     */
    public @NonNull List<String> absentOn(int serverId, @NonNull Collection<String> names) {
        Set<String> held = new HashSet<>();
        for (FieldOption<String> option : this.optionsOn(serverId)) {
            held.add(option.value());
        }
        List<String> absent = new ArrayList<>();
        for (String name : names) {
            if (!held.contains(name)) {
                absent.add(name);
            }
        }
        return absent;
    }

    private static @NonNull List<FieldOption<String>> options(@NonNull List<Medium> media, @Nullable String host) {
        List<FieldOption<String>> options = new ArrayList<>();
        for (Medium medium : media) {
            FieldOption<String> option = FieldOption.of(medium.name(), Microcopy.literal(medium.name()))
                .withDescription(Microcopy.literalOrNull(medium.description()));
            options.add(host == null ? option : option.inGroup(host));
        }
        return options;
    }

    /**
     * The request-thread half of a fetch: every refusal an operator must read straight away, BEFORE a
     * background job is started -- the name, the URL policy, the public-address check and a medium of
     * that name already on the host.
     *
     * @throws Violations {@code media_name_invalid}, {@code media_url_invalid},
     *         {@code media_url_not_public}, {@code media_exists}, {@code media_fetch_failed}
     */
    public void requireFetchable(@NonNull Row server, @NonNull String name, @NonNull String url) {
        requireName(name);
        String problem = FETCH_POLICY.problemOf(url);
        if (problem != null) {
            throw Violations.ofField("url", url, HohenheimMicrocopy.VIOLATIONS.of("media_url_invalid"));
        }
        // The named refusal, before any daemon contact: the fetcher asks the SAME guard
        // again per hop, so this is a message, never the only gate.
        if (OutboundUrlGuard.PUBLIC_INTERNET.check(url) instanceof OutboundUrlGuard.Refused) {
            throw Violations.ofField("url", url, HohenheimMicrocopy.VIOLATIONS.of("media_url_not_public"));
        }
        try {
            IncusClient incus = clientOf(server);
            requireAbsent(incus, IncusInstanceRuntime.managedPoolNameOf(incus), name);
        } catch (IOException e) {
            Blast.log("MEDIA: checking", name, "on",
                server.get(HostModel.NAME), "failed -", e.getMessage());
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("media_fetch_failed")
                .withArg("media", name)
                .withArg("reason", HohenheimViolations.reasonOf(e)));
        }
    }

    /**
     * The background half of a fetch: download {@code url} and import it into the host's managed pool
     * as an ISO volume named {@code name}. The download lands in a controller temp file first (capped),
     * then STREAMS to the daemon; the temp file is always removed.
     *
     * AIDEV-NOTE: runs on a background job ({@code InstallMediaFetches}), never on the request thread:
     * a 16 GiB ISO under the 2 h {@link #FETCH_DEADLINE} held a request thread for the whole exchange.
     * The security properties are unchanged by the move -- the SAME pinned public-internet fetcher,
     * cap and deadline; only the waiting moved. Callers run {@link #requireFetchable} first.
     *
     * @param progress  told the downloaded fraction whenever the body's size is known
     * @param importing told once, when the download is complete and the import begins
     * @throws IOException naming what failed, the stored reason of the fetch
     */
    public void transfer(@NonNull Row server, @NonNull String name, @NonNull String url,
                         @NonNull ProgressSink progress, @NonNull Runnable importing) throws IOException {
        requireName(name);
        IncusClient incus = clientOf(server);
        String pool = IncusInstanceRuntime.managedPoolNameOf(incus);
        // Checked again: the request's check is minutes old by now, and an upload of the same
        // name may have landed meanwhile.
        if (incus.customVolume(pool, name) != null) {
            throw new IOException("media '" + name + "' already exists on this host");
        }
        Path temp = Files.createTempFile("hohenheim-media-", ".iso");
        try {
            download(url, temp, progress);
            importing.run();
            incus.importIsoVolume(pool, name, temp);
        } finally {
            Files.deleteIfExists(temp);
        }
        requirePresent(incus, pool, name);
    }

    /**
     * Import an ISO ALREADY on the controller's disk (an operator's upload) into the
     * host's managed pool as an ISO volume named {@code name}.
     *
     * The caller owns {@code source} and its removal: this is the half of {@link #transfer}
     * below the download, split out so an upload never has to invent a URL for a file
     * the operator already has.
     *
     * @throws Violations {@code media_name_invalid}, {@code media_exists},
     *         {@code media_fetch_failed}
     */
    public void importFrom(@NonNull Row server, @NonNull String name, @NonNull Path source) {
        requireName(name);
        try {
            IncusClient incus = clientOf(server);
            String pool = IncusInstanceRuntime.managedPoolNameOf(incus);
            requireAbsent(incus, pool, name);
            incus.importIsoVolume(pool, name, source);
            requirePresent(incus, pool, name);
        } catch (IOException e) {
            Blast.log("MEDIA: importing", name, "onto",
                server.get(HostModel.NAME), "failed -", e.getMessage());
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("media_fetch_failed")
                .withArg("media", name)
                .withArg("reason", HohenheimViolations.reasonOf(e)));
        }
    }

    /**
     * Delete one medium, refused while ANY cdrom device row on this host still
     * references it -- a deploy would otherwise fail its reconcile by name later,
     * which is the worse place to find out.
     *
     * @throws Violations {@code media_in_use}, {@code media_delete_failed}
     */
    public void delete(@NonNull Row server, @NonNull String name) {
        requireName(name);
        List<String> holders = referencingInstances(server, name);
        if (!holders.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("media_in_use")
                .withArg("media", name)
                .withArg("instances", String.join(", ", holders)));
        }
        try {
            IncusClient incus = clientOf(server);
            String pool = IncusInstanceRuntime.managedPoolNameOf(incus);
            incus.deleteCustomVolume(pool, name);
            if (incus.customVolume(pool, name) != null) {
                throw new IOException("volume '" + name + "' still exists on pool '"
                    + pool + "' after its delete was accepted");
            }
        } catch (IOException e) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("media_delete_failed")
                .withArg("media", name)
                .withArg("reason", HohenheimViolations.reasonOf(e)));
        }
        // The fetch that brought it in no longer says anything true: "Available" would name a deleted volume.
        InstallMediaFetches.forgetEnded(server.get(HostModel.ID), name);
    }

    /** Names of instances ON THIS HOST whose cdrom rows reference the medium. */
    static @NonNull List<String> referencingInstances(@NonNull Row server,
                                                      @NonNull String name) {
        Integer serverId = server.get(HostModel.ID);
        List<String> holders = new ArrayList<>();
        for (Row device : Models.get(InstanceDeviceModel.class).find()
                .where(InstanceDeviceModel.TYPE.eq(DeviceType.CDROM.token()))
                .where(InstanceDeviceModel.SOURCE_MEDIA.eq(name))
                .all()) {
            Row instance = Models.get(InstanceModel.class)
                .findById(device.get(InstanceDeviceModel.INSTANCE_ID));
            if (instance == null) {
                continue;
            }
            int instanceHost = HostModel.canonicalHostId(
                instance.get(InstanceModel.HOST_ID));
            if (serverId != null && serverId == instanceHost) {
                holders.add(String.valueOf((Object) instance.get(InstanceModel.NAME)));
            }
        }
        return holders;
    }

    /** Stream one URL into {@code destination} through {@link #FETCHER}; a partial file is the caller's to delete. */
    private static void download(@NonNull String url, @NonNull Path destination,
                                 @NonNull ProgressSink progress) throws IOException {
        SuccessSink sink;
        FetchOutcome outcome;
        try (OutputStream out = Files.newOutputStream(destination)) {
            sink = new SuccessSink(out, progress);
            outcome = FETCHER.fetch(FetchRequest.get(url), sink);
        }
        if (outcome instanceof FetchOutcome.Failed failed && failed.kind() == FetchFailure.TOO_LARGE) {
            throw downloadTooLarge();
        }
        outcome.requireSuccess("download");
        if (sink.total == 0) {
            throw new IOException("download carried no body");
        }
    }

    /**
     * Writes a 2xx body to the temp file, counting it and reporting the fraction when the response
     * declared its length; any other status is skipped unread.
     */
    private static final class SuccessSink implements BodySink {

        private final @NonNull OutputStream out;
        private final @NonNull ProgressSink progress;
        private long total;
        private long expected = -1;

        SuccessSink(@NonNull OutputStream out, @NonNull ProgressSink progress) {
            this.out = out;
            this.progress = progress;
        }

        @Override
        public boolean accepts(int status, @NonNull Map<String, List<String>> headers) {
            if (status < 200 || status >= 300) {
                return false;
            }
            this.expected = declaredLength(headers);
            return true;
        }

        @Override
        public void write(byte @NonNull [] bytes, int offset, int length) throws IOException {
            this.total += length;
            this.out.write(bytes, offset, length);
            if (this.expected > 0) {
                this.progress.reportProgress(Math.min(1.0, (double) this.total / this.expected));
            }
        }

        /** The Content-Length the response declared, or -1 (absent, malformed or chunked). */
        private static long declaredLength(@NonNull Map<String, List<String>> headers) {
            for (Map.Entry<String, List<String>> header : headers.entrySet()) {
                if (header.getKey() == null || !header.getKey().equalsIgnoreCase("Content-Length")
                        || header.getValue() == null || header.getValue().isEmpty()) {
                    continue;
                }
                try {
                    return Long.parseLong(header.getValue().get(0).trim());
                } catch (NumberFormatException malformed) {
                    return -1;
                }
            }
            return -1;
        }
    }

    private @NonNull IncusClient clientOf(@NonNull Row server) throws IOException {
        if (!HostModel.isIncus(server)) {
            throw new IOException("Host '" + server.get(HostModel.NAME)
                + "' is not an Incus host; install media is an Incus capability");
        }
        try {
            return this.servers.incusClientFor(server.get(HostModel.NAME));
        } catch (HostKeys.HostTrustException refused) {
            // Client CONSTRUCTION refusals (no pinned certificate yet) are named
            // facts about the host, not page failures -- fold them onto the
            // IOException lane every caller already renders (the tab's load_error,
            // the handlers' flash). Found live: an un-enrolled Incus host 500'd
            // its own media tab. Deliberately NOT catch(IllegalStateException):
            // any other ISE here is a programming error that must surface.
            throw new IOException(refused.getMessage(), refused);
        }
    }

    /** Refuse a name the pool already holds, before anything is transferred. */
    private static void requireAbsent(@NonNull IncusClient incus, @NonNull String pool,
                                      @NonNull String name) throws IOException {
        if (incus.customVolume(pool, name) != null) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("media_exists")
                .withArg("media", name));
        }
    }

    /** An accepted import that does not read back is a failure, not a success. */
    private static void requirePresent(@NonNull IncusClient incus, @NonNull String pool,
                                       @NonNull String name) throws IOException {
        if (incus.customVolume(pool, name) == null) {
            throw new IOException("import was accepted but volume '" + name
                + "' does not read back on pool '" + pool + "'");
        }
    }

    private static void requireName(@NonNull String name) {
        if (!name.matches(NAME_PATTERN)) {
            throw Violations.ofField("name", name, HohenheimMicrocopy.VIOLATIONS.of("media_name_invalid")
                .withArg("name", name));
        }
    }

}
