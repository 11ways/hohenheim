package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FormSection;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.StartOrder;
import be.elevenways.hohenheim.instance.WorkloadIsolation;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * THE collapsible-section vocabulary of Hohenheim's type-switched settings forms.
 *
 * AIDEV-NOTE: the ids are TOPICAL and deliberately never {@code advanced}. A kind's
 * settings render as a sub-form INSIDE a record form that already ends in its own
 * {@link FormSection#advanced} fold, so a second bar reading "Advanced" a few hundred
 * pixels above the first says nothing about which half of the form it folds. A label
 * naming what is inside costs one microcopy key and answers that on sight.
 *
 * @author Jelle De Loecker
 * @since  0.5.0
 */
public final class HohenheimFormSections {

    /** How a checkout becomes an artifact: builder, paths, timeouts, checkout options. */
    public static final String BUILD = "build";

    /** When and how a new revision reaches the host, previews included. */
    public static final String DEPLOYMENT = "deployment";

    /** What the workload gets while it runs: environment, resource ceilings. */
    public static final String RUNTIME = "runtime";

    /** Resource ceilings alone, where the runtime is not otherwise configurable. */
    public static final String LIMITS = "limits";

    /** How a container port reaches the outside world. */
    public static final String PORTS = "ports";

    /** Guest-side configuration of a virtual machine. */
    public static final String GUEST = "guest";

    /** How a guest is attached to the network (behind its host or on its local network) and who there reaches it. */
    public static final String NETWORK = "network";

    /** The health probe and its cadence. */
    public static final String HEALTH = "health";

    /** Values a generator owns: shown so they are not invisible, folded so they are not noise. */
    public static final String MANAGED = "managed";

    /** How a request is forwarded once the upstream is chosen: websockets, redirects, certificates, timing. */
    public static final String FORWARDING = "forwarding";

    /** What a static site does with folders: index files, listings, hidden files. */
    public static final String LISTING = "listing";

    /** What a site shares with browsers: the websites that may read it and how long its files may be kept. */
    public static final String SHARING = "sharing";

    /** How much one visitor may ask of a site: requests at once and per minute. */
    public static final String VISITOR_LIMITS = "visitor_limits";

    /** The values a workload reads from its environment, per lane (running, building, previews). */
    public static final String VARIABLES = "variables";

    /**
     * Where the code comes from and how it becomes a release: repository, branch, builder, deploy-on-push, previews.
     */
    public static final String SOURCE = "source";

    /** What starts the app and where it listens: the start command and its port. */
    public static final String START = "start";

    /** Which requests an address answers: the name, how it matches, the path under it and the local address. */
    public static final String ADDRESS_REQUESTS = "address_requests";

    /** What an address does about HTTPS: forcing it, its certificate, HSTS and the Let's Encrypt opt-out. */
    public static final String ADDRESS_HTTPS = "address_https";

    /** The headers an address adds or removes on the way to the app and back to the visitor. */
    public static final String ADDRESS_HEADERS = "address_headers";

    /** When the app comes back after its server started: its start order and the wait before the next. */
    public static final String SERVER_START = "server_start";

    /** How the app's backups and snapshots are taken. */
    public static final String BACKUPS = "backups";

    /** How a watched web address is asked beyond its address: method, header, slow limit, and whether it is asked. */
    public static final String WATCH_MORE = "watch_more";

    /** What task sandboxes an app asks for, and what an operator allowed it. */
    public static final String SANDBOXES = "sandboxes";

    private HohenheimFormSections() {}

    /**
     * A folded section carrying this id's shared label.
     *
     * @param id         one of the constants above; it is also the microcopy key
     * @param entryNames the fields it claims, in render order
     */
    public static @NonNull FormSection collapsed(@NonNull String id, @NonNull List<String> entryNames) {
        return new FormSection(id, HohenheimMicrocopy.FORM_SECTION.of(id), null, null, true, entryNames);
    }

    /**
     * An open section carrying this id's shared label: the decisions a reader of the record comes to change, still
     * foldable by the viewer.
     *
     * @param id         one of the constants above; it is also the microcopy key
     * @param entryNames the fields it claims, in render order
     */
    public static @NonNull FormSection open(@NonNull String id, @NonNull List<String> entryNames) {
        return new FormSection(id, HohenheimMicrocopy.FORM_SECTION.of(id), null, null, false, entryNames);
    }

    /** An open section with a line under its label saying when its values take effect. */
    public static @NonNull FormSection open(@NonNull String id, @NonNull Microcopy description,
                                            @NonNull List<String> entryNames) {
        return new FormSection(id, HohenheimMicrocopy.FORM_SECTION.of(id), description, null, false, entryNames);
    }

    /** A folded section with a line under its label saying when its values take effect. */
    public static @NonNull FormSection collapsed(@NonNull String id, @NonNull Microcopy description,
                                                 @NonNull List<String> entryNames) {
        return new FormSection(id, HohenheimMicrocopy.FORM_SECTION.of(id), description, null, true, entryNames);
    }

    /** @return the line under a limits section saying what saving a new memory or CPU limit does to a running app */
    public static @NonNull Microcopy limitsNote() {
        return HohenheimMicrocopy.FORM_SECTION.of("limits_description");
    }

    /**
     * @return {@link #limitsNote} for an app deployed as releases: nothing in the section reaches the running release,
     *         the next deploy's release has it
     */
    public static @NonNull Microcopy releaseLimitsNote() {
        return HohenheimMicrocopy.FORM_SECTION.of("release_limits_description");
    }

    /**
     * @return the line under a Ports section saying what saving changed published ports does to a running workload of
     *         this isolation, worded for it as its ports help is
     */
    public static @NonNull Microcopy portsNote(@NonNull WorkloadIsolation isolation) {
        return HohenheimMicrocopy.FORM_SECTION.of("ports_description").withFilter("workload", isolation.token());
    }

    /** @return the folded section of an app's start order and wait, saying they apply the next time its server starts */
    public static @NonNull FormSection serverStart() {
        return collapsed(SERVER_START, HohenheimMicrocopy.FORM_SECTION.of("server_start_description"),
            StartOrder.SETTINGS);
    }

    /** @return the folded section of how an app's backups and snapshots are taken, saying from when it counts */
    public static @NonNull FormSection backups() {
        return collapsed(BACKUPS, HohenheimMicrocopy.FORM_SECTION.of("backups_description"),
            List.of(InstanceKindFields.BACKUP_WHILE_RUNNING));
    }

    /** @return one list, so a section can name a shared group plus its own members */
    @SafeVarargs
    public static @NonNull List<String> join(@NonNull List<String>... groups) {
        List<String> joined = new ArrayList<>();
        for (List<String> group : groups) {
            joined.addAll(group);
        }
        return joined;
    }
}
