package be.elevenways.hohenheim.server.devtunnel;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.UUID;

/**
 * A person's own dev namespace as operations: ensure it, read its live names and the cap, release a name, change his
 * handle. Each is offered to assistants (HohenheimMcpModule) and over the REST API (DevNamespaceApi) alike, and the
 * dev tunnel runs the ensure on a person's first registration.
 *
 * AIDEV-NOTE: every operation acts on the CALLER's own namespace (DevNamespaces), never on a named one: an admin manages
 * other people's namespaces as the sites they are. The gate is the dev-tunnel permission, which a key's scopes narrow
 * (HohenheimAccess.DEV_TUNNEL); a caller standing behind no account is refused.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DevNamespaceOperations {

    /** What a release names: one of the caller's live names. */
    public record NameInput(@Nullable String name) {
    }

    /** What a handle change names: the new handle. */
    public record HandleInput(@Nullable String handle) {
    }

    static final StringField NAME = StringField.builder("name")
        .label(HohenheimMicrocopy.DEV_SESSIONS.of("name"))
        .help(HohenheimMicrocopy.DEV_SESSIONS.of("dev_name_help"))
        .build();

    static final StringField HANDLE = StringField.builder("handle")
        .label(HohenheimMicrocopy.DEV_SESSIONS.of("dev_handle"))
        .help(HohenheimMicrocopy.DEV_SESSIONS.of("dev_handle_help"))
        .build();

    /** One command per caller and verb: a retried request answers its first result. */
    private static final OperationCommand COMMAND = OperationCommand.perVerb().onDatasource("default");

    /** Makes the caller's namespace when missing, answering it: what the tunnel runs on a first registration. */
    public static final Operation<Void, Void, Microcopy> ENSURE =
            Operation.declare(HohenheimIds.id("ensure_dev_namespace"))
        .happened(OperationSentences.of("ensure_dev_namespace"))
        .label(HohenheimMicrocopy.DEV_SESSIONS.of("dev_ensure"))
        .description(HohenheimMicrocopy.DEV_SESSIONS.of("dev_ensure_description"))
        .icon(Icon.of("flask"))
        .noSubject()
        .verb(HohenheimVerbs.ENSURE)
        .noun(SiteModel.REF)
        .assistantNoun("dev_namespace")
        .gate(OperationGate.permission(HohenheimAccess.DEV_TUNNEL))
        .result(Microcopy.class)
        .command(COMMAND)
        .register();

    /** The caller's live names, each with its public origin, since when and from where, and the cap. */
    public static final Operation<Void, Void, DevNamespaces.LiveNames> NAMES =
            Operation.declare(HohenheimIds.id("read_dev_names"))
        .happened(OperationSentences.of("read_dev_names"))
        .label(HohenheimMicrocopy.DEV_SESSIONS.of("dev_names"))
        .description(HohenheimMicrocopy.DEV_SESSIONS.of("dev_names_description"))
        .icon(Icon.of("flask"))
        .noSubject()
        .verb(OperationVerb.READ)
        .facts(OperationFact.READ_ONLY)
        .noun(SiteModel.REF)
        .assistantNoun("dev_names")
        .gate(OperationGate.permission(HohenheimAccess.DEV_TUNNEL))
        .result(DevNamespaces.LiveNames.class)
        .register();

    /** Lets one of the caller's live names go: its tunnel closes and its client stops. */
    public static final Operation<Void, NameInput, Microcopy> RELEASE =
            Operation.declare(HohenheimIds.id("release_dev_name"))
        .happened(OperationSentences.of("release_dev_name"))
        .label(HohenheimMicrocopy.DEV_SESSIONS.of("dev_release"))
        .description(HohenheimMicrocopy.DEV_SESSIONS.of("dev_release_description"))
        .icon(Icon.of("link-slash"))
        .noSubject()
        .verb(HohenheimVerbs.RELEASE)
        .noun(SiteModel.REF)
        .assistantNoun("dev_name")
        .gate(OperationGate.permission(HohenheimAccess.DEV_TUNNEL))
        .input(OperationInput.of(FormSpec.builder().add(NAME).build(), NameInput.class,
            values -> new NameInput(values.get(NAME))))
        .result(Microcopy.class)
        .command(COMMAND)
        .register();

    /** Changes the caller's handle, moving his namespace when one stands. */
    public static final Operation<Void, HandleInput, Microcopy> CHANGE_HANDLE =
            Operation.declare(HohenheimIds.id("change_dev_handle"))
        .happened(OperationSentences.of("change_dev_handle"))
        .label(HohenheimMicrocopy.DEV_SESSIONS.of("dev_change_handle"))
        .description(HohenheimMicrocopy.DEV_SESSIONS.of("dev_change_handle_description"))
        .icon(Icon.of("at"))
        .noSubject()
        .verb(OperationVerb.CHANGE)
        .noun(SiteModel.REF)
        .assistantNoun("dev_handle")
        .gate(OperationGate.permission(HohenheimAccess.DEV_TUNNEL))
        .input(OperationInput.of(FormSpec.builder().add(HANDLE).build(), HandleInput.class,
            values -> new HandleInput(values.get(HANDLE))))
        .result(Microcopy.class)
        .command(COMMAND)
        .register();

    static {
        // A changed base moves every person's names at once: their live tunnels are asked again now, not at the tick.
        HohenheimSettings.Dev.BASE_DOMAIN.addChangeListener((context, next, previous) -> DevNamespaces.baseChanged());
        OperationHandlers.attach(ENSURE).handle(call -> {
            DevNamespaces.Namespace namespace = DevNamespaces.ensure(accountOf(call.access()));
            return HohenheimMicrocopy.DEV_SESSIONS.of("dev_namespace_ready").withArg("wildcard", namespace.wildcard())
                .withArg("example", namespace.originOf("myproject"));
        });
        OperationHandlers.attach(NAMES).handle(call -> DevNamespaces.liveNames(accountOf(call.access())));
        OperationHandlers.attach(RELEASE).handle(call -> DevNamespaces.release(accountOf(call.access()),
            call.input() == null ? null : call.input().name()));
        OperationHandlers.attach(CHANGE_HANDLE).handle(call -> DevNamespaces.changeHandle(accountOf(call.access()),
            call.input() == null ? null : call.input().handle()));
    }

    private DevNamespaceOperations() {
    }

    /** Loads the declarations and attaches their handlers. */
    public static void init() {
    }

    /**
     * @return the account the caller stands for
     * @throws DomainRefusal when he stands for none: a dev namespace is a person's
     */
    static @NonNull UUID accountOf(@Nullable AccessContext access) {
        UUID account = access == null ? null : access.accountId();
        if (account == null) {
            throw new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "a dev namespace is a person's",
                HohenheimMicrocopy.DEV_SESSIONS.of("dev_no_account"));
        }
        return account;
    }
}
