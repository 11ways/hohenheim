package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.instance.CertificateHandOverOperations;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordReadLines;

import java.util.Map;
import java.util.Objects;

/**
 * The handlers of {@link CertificateHandOverOperations} and the reads of what is handed to an app and where a
 * certificate is handed to, attached once per JVM with the renewal hooks; {@link #init()} only forces the class to load
 * before boot verifies every operation has its handler.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CertificateHandOverOperationHandlers {

    /**
     * The one reader of what is handed to an app and where a certificate is handed to, held so a replayed declaration
     * registers the same one.
     *
     * AIDEV-NOTE: an every-model reader, not a model's own: an app's listed reader is AppLinks' (one per model), so
     * these lines show on a read of an app or a certificate, never in a list row.
     */
    private static final RecordReadLines.EveryModelReader LINES = (model, keys, access) ->
        InstanceModel.MODEL_ID.equals(model) ? CertificateHandOvers.appLines(keys, access)
            : CertificateModel.MODEL_ID.equals(model) ? CertificateHandOvers.certificateLines(keys, access)
            : Map.of();

    static {
        CertificateHandOvers.install();
        // Offered to an administrator alone: the key then lives in the app too.
        OperationHandlers.attach(CertificateHandOverOperations.HAND_OVER).source(InstanceOperationHandlers.SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .authorize((app, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "only an administrator hands a certificate over"))
            .handle(call -> CertificateHandOvers.handOver(call.subject(), Objects.requireNonNull(call.input()),
                call.subjectAccess()));
        OperationHandlers.attach(CertificateHandOverOperations.TAKE_BACK).source(InstanceOperationHandlers.SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .authorize((app, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "only an administrator takes a certificate back"))
            .handle(call -> CertificateHandOvers.takeBack(call.subject(), Objects.requireNonNull(call.input()).folder(),
                call.subjectAccess()));
        RecordReadLines.registerForEveryModel(HohenheimIds.id("certificate_hand_overs"),
            CertificateHandOverOperationHandlers.class, LINES);
    }

    private CertificateHandOverOperationHandlers() {
    }

    /** Loads the class, attaching the handlers and the hooks; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }
}
