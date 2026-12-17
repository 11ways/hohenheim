package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.instance.AppLinkOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.server.operation.OperationHandlers;

import java.util.Objects;

/**
 * The handlers of {@link AppLinkOperations}, attached once per JVM; {@link #init()} only forces the class to load
 * before boot verifies every operation has its handler. A list and a read of an app say its links both ways through
 * the app's listed lines (InstanceOperationHandlers).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AppLinkOperationHandlers {

    static {
        // Not offered where no link can be made: only an operator links apps outside a project.
        OperationHandlers.attach(AppLinkOperations.LINK).source(InstanceOperationHandlers.SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .authorize((app, input, access) -> AppLinks.mayOffer(app, access) ? null
                : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "only an operator links an app outside a project"))
            .handle(call -> AppLinks.link(call.subject(), Objects.requireNonNull(call.input()).reaches(),
                call.input().ports(), call.subjectAccess()));
        OperationHandlers.attach(AppLinkOperations.UNLINK).source(InstanceOperationHandlers.SUBJECTS)
            .applies(InstanceOperationHandlers::authored)
            .authorize((app, input, access) -> AppLinks.mayOffer(app, access) ? null
                : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "only an operator links an app outside a project"))
            .handle(call -> AppLinks.unlink(call.subject(), Objects.requireNonNull(call.input()).reaches(),
                call.subjectAccess()));
    }

    private AppLinkOperationHandlers() {
    }

    /** Loads the class, attaching the handlers; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }
}
