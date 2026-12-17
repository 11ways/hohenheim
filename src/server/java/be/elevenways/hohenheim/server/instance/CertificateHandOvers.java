package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.CertificateHandOverOperations;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.instance.HandOverRenewal;
import be.elevenways.hohenheim.model.CertificateHandOverModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.hohenheim.server.application.ApplicationDeploys;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.CertificateOperationHandlers;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.orm.GeneratedRows;
import be.elevenways.hohenheim.server.runtime.ContainerState;
import be.elevenways.hohenheim.server.runtime.FileStagingSupport;
import be.elevenways.hohenheim.server.runtime.InstanceFileSupport;
import be.elevenways.hohenheim.server.runtime.SignalSupport;
import be.elevenways.hohenheim.server.runtime.InstanceStatus;
import be.elevenways.hohenheim.server.source.SiteSources;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.tls.CertificateOrderBudget;
import be.elevenways.hohenheim.server.tls.CertificatePem;
import be.elevenways.hohenheim.server.util.EnvVars;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.thread.JobRunnerGroup;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.bootstrap.RuntimeJobs;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.text.Texts;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.TreeMap;

/**
 * A certificate of this server handed to an app as {@code fullchain.pem} and {@code privkey.pem} in a folder of it,
 * written into the app again after every renewal and the app then restarted, signalled or left alone.
 *
 * AIDEV-NOTE: the two files are generated instance_files rows (source {@link #SOURCE}) with EMPTY content: their
 * content is rendered from the certificate at every staging (GeneratedInstanceFiles.renders), so a renewal needs no
 * row write and the key is never copied into a row a linked master keeps. A renewal is seen where the certificate's
 * chain changes (a before-write hook on CertificateModel, whoever writes it: ACME's renewal and an operator's upload
 * alike), carried on that save itself to its after-save hook, and acted on after the write commits, on a background
 * job as system work, so the renewing thread never waits on an app's restart. A certificate's FIRST chain (an order
 * that was pending) is no renewal: the order that waited for it delivers it.
 *
 * AIDEV-NOTE: which apps take one is read off their runtime, never a kind list: a driver that stages files before a
 * start (FileStagingSupport.stagesFiles: Docker, and Incus system containers) takes one; a virtual machine, whose
 * disk only its agent reaches while it runs, is refused in words. A signal needs SignalSupport (Docker, whose first
 * process is the app); elsewhere the first process is an init the signal does not reach, so it is refused there.
 *
 * AIDEV-NOTE: an app run as releases of its source (InstanceKinds.isReleaseManaged) owns no container: its files reach
 * the release a deploy makes, which stages the app's config files (InstanceService.stageConfigFiles) and records their
 * digests, each generated one by what it renders (ReleaseInputs.CONFIG_FILES), so a renewal reads as a change not
 * live. A restart choice then makes that release from the commit the running one was made of (no new code, no build:
 * ApplicationReleases.desiredSettings reuses its image); nothing else does, and the reads say the running release
 * still holds the certificate valid until the expiry it recorded ({@link #expiriesFor}). A signal reaches no release
 * with new files, so it is refused there. Until 2026-12-17 every such app was refused: its resolve refused first, in
 * the words "an application never runs a container itself", since a release staged no files of its app at all.
 *
 * AIDEV-NOTE: a server that does not answer is never "written later": whether the app holds the files is not known,
 * so the hand-over is refused and a renewal is a failure, kept on the hand-over, alerted and on Needs attention
 * (InstanceAttention.failedCertificateHandOvers).
 *
 * AIDEV-NOTE: a name no certificate of this server covers is ordered for the hand-over when the name lies in a zone
 * this server, or a server it is linked with, answers as its primary (board FO154: DNS-01, so it need not reach this
 * server from outside; a linked server's zone takes the challenge over the link, LinkedZones), through the certificate
 * operations' own order on the caller's orders of the hour. The hand-over is saved first with no certificate: it is
 * what declares the name served (CertificateAuthority), and its line says the certificate is being ordered. The order
 * runs on its own background job; once issued, its files are written and the app acted on as a renewal acts.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CertificateHandOvers {

    /** The generating source the file rows are stamped with. */
    static final String SOURCE = "certificate";

    /** The chain's file name in the folder. */
    static final String CHAIN_FILE = "fullchain.pem";

    /** The key's file name in the folder. */
    static final String KEY_FILE = "privkey.pem";

    /** The word a read names an app's handed certificates by. */
    static final String HANDED = "certificates handed";

    /** The word a certificate's read names the apps it is handed to by. */
    static final String HANDED_TO = "handed to";

    /** Deliveries of a renewal: one at a time, so the apps of one renewal restart one after the other. */
    private static final JobRunnerGroup.Member JOBS =
        RuntimeJobs.GROUP.member("certificate-hand-over", JobRunnerGroup.StopMode.DRAIN, 1);

    /** Orders for a hand-over, on their own job so an order waiting on its CA never holds a renewal back. */
    private static final JobRunnerGroup.Member ORDERS =
        RuntimeJobs.GROUP.member("certificate-hand-over-order", JobRunnerGroup.StopMode.DRAIN, 1);

    /** The save attribute a changed chain is carried on, from the certificate's before-write to its after-save. */
    private static final String RENEWED = "hohenheim.certificate_hand_over.renewed";

    /** The hand-overs whose certificate this process is ordering now. */
    private static final Set<Integer> ORDERING = ConcurrentHashMap.newKeySet();

    private static volatile boolean installed;

    private CertificateHandOvers() {
    }

    /** Declares the file renderer and the certificate hooks; idempotent. */
    static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        GeneratedInstanceFiles.renders(SOURCE, CertificateHandOvers::render);
        CertificateModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            if (row == null) {
                return;
            }
            Row stored = StoredRows.of(Models.get(CertificateModel.class), row);
            if (stored == null) {
                return;
            }
            Object before = stored.get(CertificateModel.CERTIFICATE_PEM);
            Object next = row.afterWrite(CertificateModel.CERTIFICATE_PEM, stored);
            if (before != null && next != null && !Objects.equals(before, next)) {
                context.setAttribute(RENEWED, Boolean.TRUE);
            }
        });
        CertificateModel.SCHEMA.addAfterSaveHook(context -> {
            Row row = context.getRow();
            Integer id = row == null ? null : row.get(CertificateModel.ID);
            if (id != null && Boolean.TRUE.equals(context.getAttribute(RENEWED))) {
                afterCommit(Models.get(CertificateModel.class), JOBS, () -> deliverRenewal(id));
            }
        });
        // A certificate that goes takes its hand-overs: their rows now, their files out of the apps once it is gone.
        CertificateModel.SCHEMA.addBeforeRemoveHook(context -> {
            List<Integer> doomed = new ArrayList<>();
            context.eachDoomedRow(certificate -> doomed.add(certificate.get(CertificateModel.ID)));
            List<Row> handOvers = Models.get(CertificateHandOverModel.class).findForCertificates(doomed);
            for (Row handOver : handOvers) {
                forget(handOver);
            }
            if (!handOvers.isEmpty()) {
                afterCommit(Models.get(CertificateModel.class), JOBS, () -> {
                    for (Row handOver : handOvers) {
                        removeFromApp(handOver.get(CertificateHandOverModel.INSTANCE_ID),
                            handOver.get(CertificateHandOverModel.FOLDER));
                    }
                });
            }
        });
    }

    // -- the funnel -------------------------------------------------------------------------------------------------

    /**
     * Hands the certificate covering {@code input}'s name to the app, as two files in its folder, written into the app
     * at once when its container exists; the same folder again changes what it holds. A name no certificate covers is
     * ordered for it when it lies in a zone this server answers, and handed over once issued.
     *
     * @throws Violations every refusal, in words, before anything changes; a write into the app that fails leaves no
     *                    hand-over behind
     */
    public static CertificateHandOverOperations.@NonNull HandedOver handOver(
            @NonNull Row app, CertificateHandOverOperations.@NonNull HandOverInput input, @NonNull AccessContext caller) {
        requireOperator(caller);
        String given = Texts.trimmedOrNull(input.name());
        if (given == null) {
            throw Violations.ofField(CertificateHandOverOperations.NAME.getName(), null,
                HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_name_required"));
        }
        String name = BlastString.lower(given);
        String folder = folderOf(input.folder());
        HandOverRenewal renewal = input.on_renewal() == null || input.on_renewal().isBlank() ? HandOverRenewal.RESTART
            : HandOverRenewal.of(input.on_renewal().strip());
        if (renewal == null) {
            throw Violations.ofField(CertificateHandOverOperations.ON_RENEWAL.getName(), input.on_renewal(),
                HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_renewal_unknown"));
        }
        int appId = app.get(InstanceModel.ID);
        boolean released = InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND));
        // An app run as releases owns no container to resolve: its own resolve refuses.
        InstanceService.Resolved resolved = released ? null : new InstanceService().resolve(appId);
        Microcopy refusal = refusalFor(app, resolved, renewal);
        if (refusal != null) {
            throw Violations.ofForm(refusal);
        }
        Row certificate = CertificateCoverage.coveringCertificate(name);
        boolean ordered = certificate == null || certificate.get(CertificateModel.CERTIFICATE_PEM) == null;
        if (ordered) {
            requireOrderable(name, caller);
        }
        CertificateHandOverModel handOvers = Models.get(CertificateHandOverModel.class);
        Row handOver = handOvers.findAt(appId, folder);
        boolean made = handOver == null;
        if (made) {
            requireFree(appId, folder);
            handOver = handOvers.createEmptyRow();
            handOver.set(CertificateHandOverModel.INSTANCE_ID, appId);
            handOver.set(CertificateHandOverModel.FOLDER, folder);
        } else if (ordered && handOver.get(CertificateHandOverModel.CERTIFICATE_ID) != null) {
            // Its files hold a certificate now; an order is no reason to take them out of a running app.
            throw Violations.ofField(CertificateHandOverOperations.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_order_replaces").withArg("name", name)
                    .withArg("folder", folder));
        }
        boolean rowsWanted = !ordered && handOver.get(CertificateHandOverModel.CERTIFICATE_ID) == null;
        handOver.set(CertificateHandOverModel.CERTIFICATE_ID, ordered ? null : certificate.get(CertificateModel.ID));
        handOver.set(CertificateHandOverModel.NAME, name);
        handOver.set(CertificateHandOverModel.ON_RENEWAL, renewal.storageKey());
        handOver.set(CertificateHandOverModel.RENEWAL_ERROR, null);
        handOver.set(CertificateHandOverModel.RENEWAL_FAILED_AT, null);
        handOvers.save(handOver);
        int handOverId = handOver.get(CertificateHandOverModel.ID);
        if (ordered) {
            startOrder(handOverId, name, caller.detach());
            return new CertificateHandOverOperations.HandedOver(name, folder, renewal.storageKey(), false, true,
                released);
        }
        if (rowsWanted) {
            writeFileRows(handOver);
        }
        boolean written;
        try {
            written = resolved != null && writeInto(resolved, appId, List.of(handOverId));
        } catch (IOException | RuntimeException failed) {
            if (made) {
                forget(handOver);
            }
            throw Violations.ofField(CertificateHandOverOperations.FOLDER.getName(), folder,
                HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_failed")
                    .withArg("reason", HohenheimViolations.reasonOf(failed)));
        }
        if (written) {
            handOver.set(CertificateHandOverModel.WRITTEN_AT, Now.instant());
            handOvers.save(handOver);
        }
        return new CertificateHandOverOperations.HandedOver(certificateName(certificate), folder,
            renewal.storageKey(), written, false, released);
    }

    /**
     * Takes the certificate handed into the folder back: its files leave the app at once where its container exists,
     * and are no longer written.
     *
     * @return 1 when a hand-over was taken back
     * @throws Violations when the app holds none in that folder or the caller may not take it back, in words
     */
    public static int takeBack(@NonNull Row app, @Nullable String given, @NonNull AccessContext caller) {
        requireOperator(caller);
        String folder = folderOf(given);
        int appId = app.get(InstanceModel.ID);
        Row handOver = Models.get(CertificateHandOverModel.class).findAt(appId, folder);
        if (handOver == null) {
            throw Violations.ofField(CertificateHandOverOperations.FOLDER.getName(), folder,
                HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_missing").withArg("folder", folder));
        }
        forget(handOver);
        removeFromApp(appId, folder);
        return 1;
    }

    /**
     * Why the app cannot take a certificate with this renewal, or null when it can.
     *
     * @param resolved the app's own workload; null for an app run as releases of its source
     * @return the refusal's words, naming the app and its kind
     */
    private static @Nullable Microcopy refusalFor(@NonNull Row app, InstanceService.@Nullable Resolved resolved,
                                                  @NonNull HandOverRenewal renewal) {
        String kind = String.valueOf((Object) app.get(InstanceModel.KIND));
        if (app.get(InstanceModel.GENERATED_FOR_MODEL) != null) {
            return HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_not_an_app")
                .withArg("name", InstanceModel.nameOf(app));
        }
        if (resolved == null) {
            return renewal != HandOverRenewal.SIGNAL ? null
                : HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_releases").withArg("name",
                    InstanceModel.nameOf(app));
        }
        if (!(resolved.runtime() instanceof FileStagingSupport staging) || !staging.stagesFiles()) {
            return HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_no_files")
                .withArg("name", InstanceModel.nameOf(app)).withArg("kind", kind);
        }
        if (renewal == HandOverRenewal.SIGNAL && !(resolved.runtime() instanceof SignalSupport)) {
            return HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_no_signal")
                .withArg("name", InstanceModel.nameOf(app)).withArg("kind", kind);
        }
        return null;
    }

    /**
     * @throws Violations {@code certificate_hand_over_no_certificate} naming why this server cannot order a certificate
     *                    for the name by itself, or the caller's spent orders in their own words
     */
    private static void requireOrderable(@NonNull String name, @NonNull AccessContext caller) {
        Microcopy why = CertificateOperationHandlers.whyNotByItself(List.of(name));
        if (why != null) {
            throw Violations.ofField(CertificateHandOverOperations.NAME.getName(), name,
                HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_no_certificate").withArg("name", name)
                    .withArg("reason", why));
        }
        Microcopy spent = CertificateOrderBudget.spent(caller);
        if (spent != null) {
            throw Violations.ofField(CertificateHandOverOperations.NAME.getName(), name, spent);
        }
    }

    private static void requireOperator(@NonNull AccessContext caller) {
        if (!HohenheimAccess.isAdmin(caller)) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_operators"));
        }
    }

    /** @return the folder as an absolute path without a trailing slash */
    private static @NonNull String folderOf(@Nullable String given) {
        String folder = ContainerFileRules.checkedPath(CertificateHandOverOperations.FOLDER.getName(), given);
        while (folder.length() > 1 && folder.endsWith("/")) {
            folder = folder.substring(0, folder.length() - 1);
        }
        return folder;
    }

    /** @throws Violations when one of the two paths already holds a file of the app that is not this hand-over's */
    private static void requireFree(int appId, @NonNull String folder) {
        InstanceFileModel files = Models.get(InstanceFileModel.class);
        for (String file : List.of(CHAIN_FILE, KEY_FILE)) {
            String path = pathOf(folder, file);
            if (files.findAt(appId, path) != null) {
                throw Violations.ofField(CertificateHandOverOperations.FOLDER.getName(), folder,
                    HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_path_taken").withArg("path", path));
            }
        }
    }

    /** Writes the hand-over's two generated file rows, their content empty: it is rendered at staging. */
    private static void writeFileRows(@NonNull Row handOver) {
        InstanceFileModel files = Models.get(InstanceFileModel.class);
        int appId = handOver.get(CertificateHandOverModel.INSTANCE_ID);
        String folder = handOver.get(CertificateHandOverModel.FOLDER);
        try {
            GeneratedRows.as(new GeneratedRows.Attribution(SOURCE, CertificateHandOverModel.MODEL_ID.toString(),
                handOver.get(CertificateHandOverModel.ID)), () -> {
                    for (String file : List.of(CHAIN_FILE, KEY_FILE)) {
                        Row row = files.createEmptyRow();
                        row.set(InstanceFileModel.INSTANCE_ID, appId);
                        row.set(InstanceFileModel.CONTAINER_PATH, pathOf(folder, file));
                        row.set(InstanceFileModel.CONTENT, "");
                        // The key is readable by its owner alone, as an ACME client writes it.
                        row.set(InstanceFileModel.MODE, KEY_FILE.equals(file) ? "0600" : "0644");
                        files.save(row);
                    }
                });
        } catch (RuntimeException failed) {
            throw failed;
        } catch (Exception failed) {
            throw new IllegalStateException(failed);
        }
    }

    /** Removes the hand-over's file rows and the hand-over itself. */
    private static void forget(@NonNull Row handOver) {
        Integer id = handOver.get(CertificateHandOverModel.ID);
        InstanceFileModel files = Models.get(InstanceFileModel.class);
        List<Row> generated = files.find().noCache()
            .where(InstanceFileModel.GENERATED_FOR_MODEL.eq(CertificateHandOverModel.MODEL_ID.toString()))
            .and(InstanceFileModel.GENERATED_FOR_ID.eq(id)).all();
        GeneratedRows.sweeping(() -> {
            for (Row file : generated) {
                files.delete(file);
            }
        });
        Models.get(CertificateHandOverModel.class).delete(handOver);
    }

    /**
     * Writes the files of the given hand-overs into the app's container when one exists, stopped or running; every
     * other file of the app stays as the container holds it.
     *
     * @return false when the app has no container: its files are written as it is made
     * @throws Violations {@code certificate_hand_over_unreachable} when its server does not answer: whether it has a
     *                    container, and what that holds, is not known
     */
    private static boolean writeInto(InstanceService.@NonNull Resolved resolved, int appId,
                                     @NonNull Collection<Integer> handOverIds) throws IOException {
        ContainerState state = resolved.liveStatus().state();
        if (state == ContainerState.UNREACHABLE) {
            throw unreachable(resolved.row());
        }
        if (state == ContainerState.ABSENT) {
            return false;
        }
        String model = CertificateHandOverModel.MODEL_ID.toString();
        new InstanceService().restageConfigFiles(appId, false, file -> SOURCE.equals(file.get(
                InstanceFileModel.GENERATED_BY)) && model.equals(file.get(InstanceFileModel.GENERATED_FOR_MODEL))
            && handOverIds.contains(file.get(InstanceFileModel.GENERATED_FOR_ID)));
        return true;
    }

    /** @return the refusal saying the app's server did not answer, so what it holds is not known */
    private static @NonNull Violations unreachable(@NonNull Row app) {
        return Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("certificate_hand_over_unreachable")
            .withArg("name", InstanceModel.nameOf(app)));
    }

    /**
     * Removes the two files from the app's container where it exists; best effort, said in the log. An app run as
     * releases keeps them in its running release: its next deploy stages them no longer.
     */
    private static void removeFromApp(int appId, @NonNull String folder) {
        try {
            Row app = Models.get(InstanceModel.class).findById(appId);
            if (app == null || InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))) {
                return;
            }
            InstanceService.Resolved resolved = new InstanceService().resolve(appId);
            ContainerState state = resolved.liveStatus().state();
            if (state == ContainerState.ABSENT || state == ContainerState.UNREACHABLE
                    || !(resolved.runtime() instanceof InstanceFileSupport files)) {
                return;
            }
            for (String file : List.of(CHAIN_FILE, KEY_FILE)) {
                files.delete(resolved.spec().handle(), pathOf(folder, file), false, resolved.spec().ownerLabels());
            }
        } catch (IOException | RuntimeException failed) {
            Blast.log("CERTIFICATE HAND-OVER: the files in", folder, "of app", appId,
                "could not be removed:", HohenheimViolations.reasonOf(failed));
        }
    }

    // -- ordering ---------------------------------------------------------------------------------------------------

    /** Orders the hand-over's certificate on its own job once the hand-over is committed, as system work. */
    private static void startOrder(int handOverId, @NonNull String name, @NonNull AccessContext caller) {
        ORDERING.add(handOverId);
        try {
            afterCommit(Models.get(CertificateHandOverModel.class), ORDERS, () -> {
                try {
                    ordered(handOverId, name, caller);
                } finally {
                    ORDERING.remove(handOverId);
                }
            });
        } catch (RuntimeException unsubmitted) {
            ORDERING.remove(handOverId);
            throw unsubmitted;
        }
    }

    /**
     * Places the order and, once the certificate is issued, gives it to the hand-over and delivers it as a renewal
     * is delivered; a refused or failed order is kept on the hand-over in its words and alerted.
     */
    private static void ordered(int handOverId, @NonNull String name, @NonNull AccessContext caller) {
        Integer certificateId = null;
        String failure = null;
        try {
            certificateId = CertificateOperationHandlers.orderByItself(List.of(name), caller);
        } catch (DomainRefusal refused) {
            failure = HohenheimViolations.reasonOf(Violations.ofForm(refused.shown()));
        } catch (RuntimeException failed) {
            failure = HohenheimViolations.reasonOf(failed);
        }
        Row handOver = freshHandOver(handOverId);
        if (handOver == null) {
            // Taken back while it was ordered: the certificate stays this server's, as any ordered one does.
            return;
        }
        boolean written = false;
        if (certificateId != null) {
            handOver.set(CertificateHandOverModel.CERTIFICATE_ID, certificateId);
            Models.get(CertificateHandOverModel.class).save(handOver);
            writeFileRows(handOver);
            try {
                written = deliver(handOver.get(CertificateHandOverModel.INSTANCE_ID), List.of(handOver));
            } catch (IOException | RuntimeException failed) {
                failure = HohenheimViolations.reasonOf(failed);
            }
        } else {
            Blast.log("CERTIFICATE HAND-OVER: the certificate for", name, "could not be ordered:", failure);
        }
        settle(handOverId, failure, written);
    }

    // -- renewal ----------------------------------------------------------------------------------------------------

    /** Runs {@code work} on {@code jobs} once the write in flight on {@code model} commits, or now outside one. */
    private static void afterCommit(@NonNull Model model, JobRunnerGroup.@NonNull Member jobs,
                                    @NonNull Runnable work) {
        Runnable submit = () -> jobs.get().runAsync(
            () -> ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.CERTIFICATE_HAND_OVER, work));
        Datasource ds = model.getResolvedDatasource();
        if (ds.hasActiveTransaction()) {
            ds.afterCommit(submit);
        } else {
            submit.run();
        }
    }

    /**
     * Writes a renewed certificate into every app it is handed to, then restarts or signals each as it asks: one app
     * after another, each restart returning once its app runs again or its start failed, so the next waits for it.
     */
    static void deliverRenewal(int certificateId) {
        Map<Integer, List<Row>> byApp = new LinkedHashMap<>();
        for (Row handOver : Models.get(CertificateHandOverModel.class).findForCertificates(List.of(certificateId))) {
            byApp.computeIfAbsent(handOver.get(CertificateHandOverModel.INSTANCE_ID), app -> new ArrayList<>())
                .add(handOver);
        }
        for (Map.Entry<Integer, List<Row>> app : byApp.entrySet()) {
            String failure = null;
            boolean written = false;
            try {
                written = deliver(app.getKey(), app.getValue());
            } catch (IOException | RuntimeException failed) {
                failure = HohenheimViolations.reasonOf(failed);
                Blast.log("CERTIFICATE HAND-OVER: the renewed certificate", certificateId, "did not reach app",
                    app.getKey(), ":", failure);
            }
            for (Row handOver : app.getValue()) {
                settle(handOver.get(CertificateHandOverModel.ID), failure, written);
            }
        }
    }

    /**
     * Writes the hand-overs' files into the app again and acts on them once: a restart when any of them asks one
     * (it reads every file anew), else a hang-up when any asks one. An app with no container gets them as it is made,
     * a stopped one keeps them for its next start; an app run as releases is {@link #deliverToRelease}'s.
     *
     * @return whether the files reached a container
     */
    private static boolean deliver(int appId, @NonNull List<Row> handOvers) throws IOException {
        Row app = Models.get(InstanceModel.class).findById(appId);
        if (app != null && InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))) {
            return deliverToRelease(app, handOvers);
        }
        InstanceService service = new InstanceService();
        InstanceService.Resolved resolved = service.resolve(appId);
        List<Integer> ids = new ArrayList<>();
        boolean restart = false;
        boolean signal = false;
        for (Row handOver : handOvers) {
            ids.add(handOver.get(CertificateHandOverModel.ID));
            switch (renewal(handOver)) {
                case RESTART -> restart = true;
                case SIGNAL -> signal = true;
                case NOTHING -> {
                    // The app watches its files itself.
                }
            }
        }
        if (!writeInto(resolved, appId, ids)) {
            return false;
        }
        if (resolved.liveStatus().state() != ContainerState.RUNNING) {
            return true;
        }
        if (restart) {
            service.restart(appId);
        } else if (signal) {
            if (!(resolved.runtime() instanceof SignalSupport signals)) {
                throw new IOException("The runtime of app " + appId + " sends no signal");
            }
            signals.hangUp(resolved.spec().handle(), resolved.spec().ownerLabels());
        }
        return true;
    }

    /**
     * Acts on the hand-overs of an app run as releases of its source: a restart choice makes a new release of the
     * commit its running release was made of, which stages the renewed files; any other choice, a stopped app and an
     * app nothing serves are left as they are, the next deploy or start releasing the files.
     *
     * AIDEV-NOTE: never a deploy of the branch's head: a renewal would otherwise ship code nobody asked to ship. An app
     * built from a repository whose running release names no commit is left as it is, as a choice of nothing is. The
     * commit's image is reused (ApplicationReleases.desiredSettings), so the release builds nothing.
     *
     * @return whether a release holding the files serves now
     * @throws Violations when the server of its running release does not answer, or the release was refused while the
     *                    running one kept serving
     */
    private static boolean deliverToRelease(@NonNull Row app, @NonNull List<Row> handOvers) {
        int appId = app.get(InstanceModel.ID);
        Row serving = ApplicationReleases.ownedServing(appId);
        boolean restart = false;
        for (Row handOver : handOvers) {
            restart |= renewal(handOver) == HandOverRenewal.RESTART;
        }
        if (serving == null || !restart) {
            return false;
        }
        InstanceStatus live = new InstanceService().liveStatus(serving.get(InstanceModel.ID));
        if (live.state() == ContainerState.UNREACHABLE) {
            throw unreachable(app);
        }
        if (!live.running()) {
            return false;
        }
        String commit = ApplicationReleases.storedCommit(serving);
        boolean repository = SiteSources.hasRepository(ApplicationReleases.withKindFacts(app));
        if (repository && commit.isEmpty()) {
            return false;
        }
        String ref = repository ? commit : null;
        ApplicationReleases.Release release = ApplicationDeploys.deploy(appId, ref, null, DeployTrigger.SYSTEM);
        if (release.refused() != null) {
            throw release.refused();
        }
        return true;
    }

    /**
     * Keeps what the last order or delivery came to on the hand-over: why it failed and when, or nothing; a failure
     * after none is alerted as a failed renewal is.
     */
    private static void settle(int handOverId, @Nullable String failure, boolean written) {
        Row fresh = freshHandOver(handOverId);
        if (fresh == null) {
            return;
        }
        boolean newly = failure != null && fresh.get(CertificateHandOverModel.RENEWAL_ERROR) == null;
        fresh.set(CertificateHandOverModel.RENEWAL_ERROR, failure);
        fresh.set(CertificateHandOverModel.RENEWAL_FAILED_AT, failure == null ? null : Now.instant());
        if (written) {
            fresh.set(CertificateHandOverModel.WRITTEN_AT, Now.instant());
        }
        Models.get(CertificateHandOverModel.class).save(fresh);
        if (newly) {
            alert(fresh, failure);
        }
    }

    /** Alerts the operators that a hand-over's certificate did not reach its app, or could not be ordered. */
    private static void alert(@NonNull Row handOver, @NonNull String failure) {
        Row app = Models.get(InstanceModel.class).findById(handOver.get(CertificateHandOverModel.INSTANCE_ID));
        String appName = app == null ? String.valueOf((Object) handOver.get(CertificateHandOverModel.INSTANCE_ID))
            : InstanceModel.nameOf(app);
        boolean ordered = handOver.get(CertificateHandOverModel.CERTIFICATE_ID) == null;
        Alerts.trySend(NotificationEvents.CERT_RENEWAL_FAILED,
            Alerts.about(CertificateHandOverModel.MODEL_ID, handOver.get(CertificateHandOverModel.ID)),
            HohenheimMicrocopy.ALERT.of(ordered ? "cert_hand_over_order_failed_subject"
                    : "cert_hand_over_failed_subject")
                .withArg("name", String.valueOf((Object) handOver.get(CertificateHandOverModel.NAME)))
                .withArg("app", appName),
            HohenheimMicrocopy.ALERT.of("cert_hand_over_failed_body").withArg("reason", failure));
    }

    private static @Nullable Row freshHandOver(int handOverId) {
        return Models.get(CertificateHandOverModel.class).find().noCache()
            .where(CertificateHandOverModel.ID.eq(handOverId)).first();
    }

    /** @return a generated file's content: the certificate's chain, or its key */
    private static @NonNull String render(@NonNull Row file) {
        Integer handOverId = file.get(InstanceFileModel.GENERATED_FOR_ID);
        Row handOver = handOverId == null ? null : freshHandOver(handOverId);
        Integer certificateId = handOver == null ? null : handOver.get(CertificateHandOverModel.CERTIFICATE_ID);
        Row certificate = certificateId == null ? null : Models.get(CertificateModel.class).find().noCache()
            .where(CertificateModel.ID.eq(certificateId)).first();
        if (certificate == null) {
            throw new IllegalStateException("The certificate handed into " + file.get(InstanceFileModel.CONTAINER_PATH)
                + " is gone");
        }
        String path = file.get(InstanceFileModel.CONTAINER_PATH);
        return path != null && path.endsWith("/" + KEY_FILE)
            ? CertificatePem.keyText(certificate.get(CertificateModel.PRIVATE_KEY_PEM))
            : CertificatePem.chainText(certificate.get(CertificateModel.CERTIFICATE_PEM));
    }

    // -- reads ------------------------------------------------------------------------------------------------------

    /**
     * What a read or a list of apps says of the certificates handed to them, in one read of the hand-overs whatever
     * the page: each one's line, then its order or its last renewal's failure, with when, or what the running release
     * of an app run as releases still holds.
     */
    static @NonNull Map<String, List<RecordReadLines.Line>> appLines(@NonNull Collection<String> keys,
                                                                     @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (!HohenheimAccess.isAdmin(access)) {
            return lines;
        }
        Map<Integer, List<String>> said = new LinkedHashMap<>();
        List<Row> handOvers = Models.get(CertificateHandOverModel.class).findForApps(idsOf(keys));
        Map<Integer, Microcopy> released = releaseStates(handOvers);
        for (Row handOver : handOvers) {
            said.computeIfAbsent(handOver.get(CertificateHandOverModel.INSTANCE_ID), nothing -> new ArrayList<>())
                .add(withState(access.text(sentence(handOver)), handOver, released, access));
        }
        said.forEach((id, each) -> lines.computeIfAbsent(String.valueOf(id), nothing -> new ArrayList<>())
            .add(new RecordReadLines.Line(HANDED, String.join("; ", each))));
        return lines;
    }

    /** What a read of certificates says of the apps each is handed to, by code and folder, with each one's failure. */
    static @NonNull Map<String, List<RecordReadLines.Line>> certificateLines(@NonNull Collection<String> keys,
                                                                             @NonNull AccessContext access) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (!HohenheimAccess.isAdmin(access)) {
            return lines;
        }
        List<Row> handOvers = Models.get(CertificateHandOverModel.class).findForCertificates(idsOf(keys));
        Map<Integer, Microcopy> released = releaseStates(handOvers);
        Set<String> apps = new LinkedHashSet<>();
        for (Row handOver : handOvers) {
            apps.add(String.valueOf((Object) handOver.get(CertificateHandOverModel.INSTANCE_ID)));
        }
        Map<String, String> codes = apps.isEmpty() ? Map.of() : RecordCodes.codes(InstanceModel.MODEL_ID, apps, access);
        Map<Integer, List<String>> said = new LinkedHashMap<>();
        for (Row handOver : handOvers) {
            String app = codes.get(String.valueOf((Object) handOver.get(CertificateHandOverModel.INSTANCE_ID)));
            String folder = String.valueOf((Object) handOver.get(CertificateHandOverModel.FOLDER));
            Microcopy where = app == null
                ? HohenheimMicrocopy.APP_NETWORK.of("certificate_handed_to_hidden").withArg("folder", folder)
                : HohenheimMicrocopy.APP_NETWORK.of("certificate_handed_to").withArg("app", app)
                    .withArg("folder", folder);
            said.computeIfAbsent(handOver.get(CertificateHandOverModel.CERTIFICATE_ID), nothing -> new ArrayList<>())
                .add(withState(access.text(where), handOver, released, access));
        }
        said.forEach((id, each) -> lines.computeIfAbsent(String.valueOf(id), nothing -> new ArrayList<>())
            .add(new RecordReadLines.Line(HANDED_TO, String.join("; ", each))));
        return lines;
    }

    private static @NonNull Set<Integer> idsOf(@NonNull Collection<String> keys) {
        Set<Integer> ids = new LinkedHashSet<>();
        for (String key : keys) {
            Integer id = RawValues.parsedInt(key);
            if (id != null) ids.add(id);
        }
        return ids;
    }

    /** @return {@code line} followed by the hand-over's order, failure or what an app's running release holds */
    private static @NonNull String withState(@NonNull String line, @NonNull Row handOver,
                                             @NonNull Map<Integer, Microcopy> released,
                                             @NonNull AccessContext access) {
        Microcopy state = failure(handOver);
        if (state == null) {
            state = ordering(handOver);
        }
        if (state == null) {
            state = released.get((Integer) handOver.get(CertificateHandOverModel.ID));
        }
        return state == null ? line : line + " " + access.text(state);
    }

    /**
     * What the running release of each app run as releases holds of the certificate handed to it, by hand-over id:
     * that it holds none yet, or the one before and until when that is valid; nothing for a hand-over its running
     * release holds, for any other app and for an app nothing serves. Read in four queries whatever the count.
     *
     * AIDEV-NOTE: judged by the expiry the release recorded for the folder ({@link #expiriesFor}) against the
     * certificate's own, which every renewal moves. Whether a release holds the files at all is the deploy's own
     * comparison (ReleaseInputs.CONFIG_FILES), which AppHealth reads as changes not live; this only says until when
     * the certificate it runs with is valid.
     */
    public static @NonNull Map<Integer, Microcopy> releaseStates(@NonNull Collection<Row> handOvers) {
        Map<Integer, Microcopy> states = new HashMap<>();
        Set<Integer> appIds = new LinkedHashSet<>();
        Set<Integer> certificateIds = new LinkedHashSet<>();
        for (Row handOver : handOvers) {
            Integer certificateId = handOver.get(CertificateHandOverModel.CERTIFICATE_ID);
            if (certificateId != null) {
                appIds.add(handOver.get(CertificateHandOverModel.INSTANCE_ID));
                certificateIds.add(certificateId);
            }
        }
        if (appIds.isEmpty()) {
            return states;
        }
        List<Row> released = Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(appIds)).all().stream()
            .filter(app -> InstanceKinds.isReleaseManaged(app.get(InstanceModel.KIND))).toList();
        if (released.isEmpty()) {
            return states;
        }
        Map<Integer, Row> runtimes = ApplicationReleases.runtimeRows(released);
        Map<Integer, String> expiries = expiriesOf(certificateIds);
        for (Row handOver : handOvers) {
            Integer appId = handOver.get(CertificateHandOverModel.INSTANCE_ID);
            Row serving = runtimes.get(appId);
            Integer certificateId = handOver.get(CertificateHandOverModel.CERTIFICATE_ID);
            if (serving == null || appId.equals(serving.get(InstanceModel.ID)) || certificateId == null) {
                continue;
            }
            String held = EnvVars.toMap(InstanceModel.settingsOf(serving).get(ApplicationReleases.CERTIFICATE_EXPIRIES))
                .get(String.valueOf((Object) handOver.get(CertificateHandOverModel.FOLDER)));
            Microcopy state = held == null ? HohenheimMicrocopy.APP_NETWORK.of("certificate_release_waits")
                : held.equals(expiries.get(certificateId)) ? null : heldUntil(held);
            if (state != null) {
                states.put(handOver.get(CertificateHandOverModel.ID), state);
            }
        }
        return states;
    }

    /** @return that the running release holds the certificate before, valid until {@code held}, or until not known */
    private static @NonNull Microcopy heldUntil(@NonNull String held) {
        try {
            return HohenheimMicrocopy.APP_NETWORK.of("certificate_release_old").withArg("until", Instant.parse(held));
        } catch (DateTimeParseException unknown) {
            return HohenheimMicrocopy.APP_NETWORK.of("certificate_release_old_unknown");
        }
    }

    /**
     * The expiry of each certificate handed to the app, by folder: what a release made now records it was staged with
     * (ApplicationReleases.desiredSettings), so its reads can say until when the one it runs with is valid.
     *
     * @return sorted by folder, an expiry not known as empty text; empty when it holds none
     */
    public static @NonNull Map<String, String> expiriesFor(int appId) {
        Map<String, String> byFolder = new TreeMap<>();
        List<Row> handOvers = of(appId);
        Set<Integer> certificateIds = new LinkedHashSet<>();
        for (Row handOver : handOvers) {
            Integer certificateId = handOver.get(CertificateHandOverModel.CERTIFICATE_ID);
            if (certificateId != null) {
                certificateIds.add(certificateId);
            }
        }
        if (certificateIds.isEmpty()) {
            return byFolder;
        }
        Map<Integer, String> expiries = expiriesOf(certificateIds);
        for (Row handOver : handOvers) {
            String expiry = expiries.get((Integer) handOver.get(CertificateHandOverModel.CERTIFICATE_ID));
            if (expiry != null) {
                byFolder.put(String.valueOf((Object) handOver.get(CertificateHandOverModel.FOLDER)), expiry);
            }
        }
        return byFolder;
    }

    /** @return each certificate's expiry as an instant's text, empty when it names none, by certificate id */
    private static @NonNull Map<Integer, String> expiriesOf(@NonNull Collection<Integer> certificateIds) {
        Map<Integer, String> expiries = new HashMap<>();
        for (Row certificate : Models.get(CertificateModel.class).find().noCache()
                .where(CertificateModel.ID.in(certificateIds)).all()) {
            Instant expires = certificate.get(CertificateModel.EXPIRES_ON);
            expiries.put(certificate.get(CertificateModel.ID), expires == null ? "" : expires.toString());
        }
        return expiries;
    }

    /** @return the app's hand-overs, by folder, for its Network tab */
    public static @NonNull List<Row> of(int appId) {
        return Models.get(CertificateHandOverModel.class).findForApps(List.of(appId));
    }

    /** @return the hand-over's line, as a read says it: the name, then {@link #rest} */
    public static @NonNull Microcopy sentence(@NonNull Row handOver) {
        return HohenheimMicrocopy.APP_NETWORK.of("certificate_handed_line")
            .withArg("name", String.valueOf((Object) handOver.get(CertificateHandOverModel.NAME)))
            .withArg("rest", rest(handOver));
    }

    /** @return what follows the name on the hand-over's line: the folder of its files and what a renewal does */
    public static @NonNull Microcopy rest(@NonNull Row handOver) {
        return HohenheimMicrocopy.APP_NETWORK.of("certificate_handed_rest")
            .withArg("folder", String.valueOf((Object) handOver.get(CertificateHandOverModel.FOLDER)))
            .withArg("renewal", renewal(handOver).sentence());
    }

    /** @return what a renewal does to the hand-over's app; a restart for a choice stored before choices existed */
    public static @NonNull HandOverRenewal renewal(@NonNull Row handOver) {
        return Objects.requireNonNullElse(HandOverRenewal.of(handOver.get(CertificateHandOverModel.ON_RENEWAL)),
            HandOverRenewal.RESTART);
    }

    /**
     * @return why the hand-over's order or its last renewal's delivery failed and when, or that its order was cut off
     *         by a stop of Hohenheim; null when nothing failed
     */
    public static @Nullable Microcopy failure(@NonNull Row handOver) {
        boolean ordered = handOver.get(CertificateHandOverModel.CERTIFICATE_ID) == null;
        String reason = handOver.get(CertificateHandOverModel.RENEWAL_ERROR);
        if (reason != null) {
            Instant at = Objects.requireNonNullElse(handOver.get(CertificateHandOverModel.RENEWAL_FAILED_AT),
                Objects.requireNonNullElse(handOver.get(CertificateHandOverModel.UPDATED_AT), Now.instant()));
            return HohenheimMicrocopy.APP_NETWORK.of(ordered ? "certificate_order_failed" : "certificate_renewal_failed")
                .withArg("when", at).withArg("reason", reason);
        }
        if (ordered && !ORDERING.contains(handOver.get(CertificateHandOverModel.ID))) {
            return HohenheimMicrocopy.APP_NETWORK.of("certificate_order_cut_off");
        }
        return null;
    }

    /** @return that the hand-over's certificate is being ordered now, or null */
    public static @Nullable Microcopy ordering(@NonNull Row handOver) {
        return ORDERING.contains(handOver.get(CertificateHandOverModel.ID))
            ? HohenheimMicrocopy.APP_NETWORK.of("certificate_ordering") : null;
    }

    private static @NonNull String certificateName(@NonNull Row certificate) {
        Object nice = certificate.get(CertificateModel.NICE_NAME);
        return nice != null ? String.valueOf(nice) : String.valueOf((Object) certificate.get(CertificateModel.ID));
    }

    private static @NonNull String pathOf(@NonNull String folder, @NonNull String file) {
        return ("/".equals(folder) ? "" : folder) + "/" + file;
    }
}
