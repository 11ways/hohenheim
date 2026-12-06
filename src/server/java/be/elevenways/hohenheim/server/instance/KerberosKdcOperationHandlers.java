package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.instance.KerberosKdcOperations;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.operation.OperationHandlers;

import java.util.Objects;

/**
 * The handlers of {@link KerberosKdcOperations}, offered on an app running the KDC image alone and to an
 * administrator alone; {@link #init()} only forces the class to load before boot verifies every operation has its
 * handler.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KerberosKdcOperationHandlers {

    static {
        // An administrator's alone: the realm's master key and its principals' keys pass through both.
        OperationHandlers.attach(KerberosKdcOperations.LOAD_DUMP).source(InstanceOperationHandlers.SUBJECTS)
            .applies(row -> InstanceOperationHandlers.authored(row) && KerberosKdc.isKdc(row))
            .authorize((app, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "only an administrator loads a KDC database"))
            .handle(call -> KerberosKdc.load(call.subject(), Objects.requireNonNull(call.input())));
        OperationHandlers.attach(KerberosKdcOperations.EXPORT_KEYTAB).source(InstanceOperationHandlers.SUBJECTS)
            .applies(row -> InstanceOperationHandlers.authored(row) && KerberosKdc.isKdc(row))
            .authorize((app, input, access) -> HohenheimAccess.isAdmin(access) ? null
                : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "only an administrator keeps a keytab"))
            .handle(call -> KerberosKdc.exportKeytab(call.subject(), Objects.requireNonNull(call.input())));
    }

    private KerberosKdcOperationHandlers() {
    }

    /** Loads the class, attaching the handlers; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }
}
