package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimVerbs;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SpamserviceInstallationModel;
import be.elevenways.hohenheim.model.SpamserviceUse;
import be.elevenways.hohenheim.server.spamservice.SpamserviceApp;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.CmsMicrocopy;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Secret;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationHandlers;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * The spam service this Hohenheim uses, as operations (board FO138): THE one choice ({@link #SET}: its own, one at an
 * address, none) and the test of the one in use ({@link #TEST}). The settings screen and the tools
 * ({@code spam_service_set}, {@code spam_service_test}) are placements of these two, nothing beside them.
 *
 * AIDEV-NOTE: a Save of one at an address asks it first ({@link SpamserviceConnection#test}) and stores nothing unless
 * it answers and accepts the key, so a stored row is always a spam service that once answered. Nothing a switch does
 * deletes or stops anything: its own app keeps running with its data until it is stopped on its page; the answer says
 * what happened to the other one. The key goes in as a {@link Secret} and comes out nowhere: no answer, no activity
 * line, no log names it.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class SpamserviceUseOperations {

    /** The one choice: own, address or none. */
    public static final EnumField USE = useField();

    /** The address of one at an address. */
    public static final StringField ADDRESS = StringField.builder("address")
        .label(HohenheimMicrocopy.SPAMSERVICE.of("address"))
        .help(HohenheimMicrocopy.SPAMSERVICE.of("address_help")).build();

    /** The key one at an address accepts: written once, never shown; left out, the stored one stays. */
    public static final StringField KEY = StringField.builder("key").secret()
        .label(HohenheimMicrocopy.SPAMSERVICE.of("key"))
        .help(HohenheimMicrocopy.SPAMSERVICE.of("key_help")).build();

    /**
     * The choice as the pipeline coerced it.
     *
     * @param use     the choice's token: a {@link SpamserviceUse} token or {@link SpamserviceUse#NONE}
     * @param address the address given, null for none
     * @param key     the key given, null to keep the stored one
     */
    public record UseInput(@NonNull String use, @Nullable String address, @Nullable Secret key) {
    }

    /** Chooses the spam service this Hohenheim uses; the answer says what happened to the other one. */
    public static final Operation<Void, UseInput, Microcopy> SET = Operation.declare(HohenheimIds.id("spam_service_set"))
        .happened(OperationSentences.of("spam_service_set"))
        .label(HohenheimMicrocopy.SPAMSERVICE.of("set"))
        .description(HohenheimMicrocopy.SPAMSERVICE.of("set_description"))
        .icon(Icon.of("robot"))
        .noSubject()
        .noun(SpamserviceInstallationModel.REF)
        .gate(HohenheimSources.OPERATOR)
        .input(OperationInput.of(FormSpec.builder().add(USE).add(ADDRESS).add(KEY).build(), UseInput.class,
                values -> new UseInput(String.valueOf(values.get(USE.getName())),
                    values.get(ADDRESS.getName()) instanceof String text && !text.isBlank() ? text.strip() : null,
                    values.get(KEY.getName()) instanceof Secret given && !given.reveal().isBlank() ? given : null))
            .component(USE.getName(), "use")
            .component(ADDRESS.getName(), "address")
            .component(KEY.getName(), "key"))
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    /** Asks the spam service in use now; one of the four answers, nothing changed. */
    public static final Operation<Void, Void, Microcopy> TEST = Operation.declare(HohenheimIds.id("spam_service_test"))
        .happened(OperationSentences.of("spam_service_test"))
        .label(HohenheimMicrocopy.SPAMSERVICE.of("test"))
        .description(HohenheimMicrocopy.SPAMSERVICE.of("test_description"))
        .icon(Icon.of("stethoscope"))
        .noSubject()
        .verb(HohenheimVerbs.TEST)
        .noun(SpamserviceInstallationModel.REF)
        .gate(HohenheimSources.OPERATOR)
        .result(Microcopy.class)
        .facts(OperationFact.REACHES_OUTSIDE)
        .command(CmsCommands.EXTERNAL)
        .register();

    static {
        OperationHandlers.attach(SET)
            .handle(call -> set(call.input(), call.access()));
        OperationHandlers.attach(TEST)
            .handle(call -> test());
    }

    private SpamserviceUseOperations() {
    }

    /** Loads the class, declaring the operations and attaching their handlers; idempotent. */
    public static void init() {
        // The static initializer did the work.
    }

    private static @NonNull EnumField useField() {
        EnumField.Builder builder = EnumField.builder("use");
        for (SpamserviceUse use : SpamserviceUse.values()) {
            builder.value(use.token(), v -> v.displayName(use.token()).label(use.label())
                .icon(use.icon()));
        }
        builder.value(SpamserviceUse.NONE, v -> v.displayName("none")
            .label(HohenheimMicrocopy.SPAMSERVICE.of("use_none")).icon("ban"));
        return builder.label(HohenheimMicrocopy.SPAMSERVICE.of("use"))
            .help(HohenheimMicrocopy.SPAMSERVICE.of("use_help")).build();
    }

    /** @return what the choice did, and to the other one */
    private static @NonNull Microcopy set(@Nullable UseInput input, @Nullable AccessContext caller) {
        if (input == null) {
            throw Violations.ofField(USE.getName(), null, HohenheimMicrocopy.SPAMSERVICE.of("use_required"));
        }
        SpamserviceInstallationModel installations = Models.get(SpamserviceInstallationModel.class);
        Row row = installations.installation();
        if (row == null) {
            row = installations.createEmptyRow();
            row.set(SpamserviceInstallationModel.ID, SpamserviceInstallationModel.SINGLETON_ID);
        }
        SpamserviceUse before = SpamserviceInstallationModel.useOf(row);
        String formerHost = before == SpamserviceUse.ADDRESS ? hostOf(row.get(SpamserviceInstallationModel.ADDRESS))
            : null;
        Row app = SpamserviceApp.appOf(row.get(SpamserviceInstallationModel.INSTANCE_ID));
        List<Microcopy> answer = new ArrayList<>();
        if (SpamserviceUse.NONE.equals(input.use())) {
            row.set(SpamserviceInstallationModel.USE, null);
            row.set(SpamserviceInstallationModel.ADDRESS, null);
            row.set(SpamserviceInstallationModel.KEY, null);
            row.set(SpamserviceInstallationModel.KEY_SET_AT, null);
            installations.save(row);
            answer.add(HohenheimMicrocopy.SPAMSERVICE.of("set_none"));
            appendOthers(answer, caller, before == SpamserviceUse.OWN ? app : null, formerHost);
        } else if (SpamserviceUse.OWN.token().equals(input.use())) {
            boolean first = app == null;
            int appId = first ? SpamserviceApp.putOnline(null, caller) : app.get(InstanceModel.ID);
            if (!first && !SpamserviceApp.running(app)) {
                SpamserviceApp.startInBackground(appId);
            }
            row.set(SpamserviceInstallationModel.USE, SpamserviceUse.OWN.token());
            row.set(SpamserviceInstallationModel.INSTANCE_ID, appId);
            row.set(SpamserviceInstallationModel.ADDRESS, null);
            row.set(SpamserviceInstallationModel.KEY, null);
            row.set(SpamserviceInstallationModel.KEY_SET_AT, null);
            installations.save(row);
            Row made = SpamserviceApp.appOf(appId);
            answer.add(HohenheimMicrocopy.SPAMSERVICE.of("set_own").withArg("app", appLabel(made, caller)));
            SpamserviceConnection.Answer asked = SpamserviceConnection.get().testInUse();
            answer.add(asked == null || !asked.kind().usable() ? HohenheimMicrocopy.SPAMSERVICE.of("set_starting")
                : HohenheimMicrocopy.SPAMSERVICE.of("set_answers"));
            appendOthers(answer, caller, null, formerHost);
        } else if (SpamserviceUse.ADDRESS.token().equals(input.use())) {
            String address = normalized(input.address());
            Secret given = input.key();
            // The stored key goes only to the address it was given for: a new address takes its own key.
            String stored = before == SpamserviceUse.ADDRESS
                && address.equals(row.get(SpamserviceInstallationModel.ADDRESS))
                ? row.get(SpamserviceInstallationModel.KEY) : null;
            String key = given != null ? given.reveal() : stored;
            if (key == null || key.isBlank()) {
                throw Violations.ofField(KEY.getName(), null, HohenheimMicrocopy.SPAMSERVICE.of("key_required"));
            }
            SpamserviceConnection.Target target = new SpamserviceConnection.Target(SpamserviceUse.ADDRESS, address,
                key, null);
            SpamserviceConnection.Answer asked = SpamserviceConnection.get().test(target);
            SpamserviceConnection.get().tried(asked, target);
            if (!asked.kind().usable()) {
                throw Violations.ofForm(SpamservicePartWords.answer(asked, target.shownAs(), null));
            }
            row.set(SpamserviceInstallationModel.USE, SpamserviceUse.ADDRESS.token());
            row.set(SpamserviceInstallationModel.ADDRESS, address);
            if (given != null || stored == null) {
                row.set(SpamserviceInstallationModel.KEY, key);
                row.set(SpamserviceInstallationModel.KEY_SET_AT, Now.instant());
            }
            installations.save(row);
            answer.add(HohenheimMicrocopy.SPAMSERVICE.of("set_address").withArg("host", target.shownAs()));
            appendOthers(answer, caller, before == SpamserviceUse.OWN ? app : null, null);
        } else {
            throw Violations.ofField(USE.getName(), input.use(), HohenheimMicrocopy.SPAMSERVICE.of("use_required"));
        }
        SpamserviceConnection.get().reconnect();
        return CmsMicrocopy.sentences(answer);
    }

    /** The lines on the other one: its own app keeps running, and the address and key of one at an address went. */
    private static void appendOthers(@NonNull List<Microcopy> answer, @Nullable AccessContext caller,
                                     @Nullable Row keptApp,
                                     @Nullable String forgottenHost) {
        if (keptApp != null) {
            answer.add(HohenheimMicrocopy.SPAMSERVICE.of("other_app_keeps_running")
                .withArg("app", appLabel(keptApp, caller)));
        }
        if (forgottenHost != null) {
            answer.add(HohenheimMicrocopy.SPAMSERVICE.of("other_address_forgotten").withArg("host", forgottenHost));
        }
    }

    /** @return one of the four answers of the one in use, as its tool and its screen say it */
    private static @NonNull Microcopy test() {
        SpamserviceConnection.Answer asked = SpamserviceConnection.get().testInUse();
        if (asked == null) {
            throw Violations.ofForm(HohenheimMicrocopy.SPAMSERVICE.of("not_set"));
        }
        SpamserviceConnection.Snapshot snapshot = SpamserviceConnection.get().snapshot();
        SpamserviceConnection.Tried tried = snapshot.lastTest();
        String shownAs = tried == null ? "" : tried.shownAs();
        // Its own app is named instead of its loopback address (board FO138 1c).
        Row app = snapshot.use() == SpamserviceUse.OWN ? SpamserviceApp.appOf(snapshot.instanceId()) : null;
        Microcopy words = SpamservicePartWords.answer(asked, shownAs,
            app == null ? null : String.valueOf((Object) app.get(InstanceModel.NAME)));
        if (!asked.kind().usable()) {
            // A refused key says when it was last accepted (board FO138 frame 4), so the reader knows since when.
            Microcopy accepted = asked.kind() == SpamserviceConnection.Answer.Kind.REFUSES_KEY
                ? SpamservicePartWords.lastAccepted(snapshot) : null;
            throw Violations.ofForm(accepted == null ? words
                : CmsMicrocopy.sentences(List.of(words, accepted)));
        }
        return words;
    }

    /** @return the app as the answers name it: its code and its name */
    static @NonNull String appLabel(@Nullable Row app, @Nullable AccessContext reader) {
        if (app == null) {
            return "";
        }
        String code = reader == null ? null
            : RecordCodes.code(InstanceModel.MODEL_ID, String.valueOf((Object) app.get(InstanceModel.ID)), reader);
        return (code == null ? "" : code + " ") + app.get(InstanceModel.NAME);
    }

    /**
     * @return the address as stored: trimmed, without a trailing slash
     * @throws Violations {@code address_required} for none, {@code address_invalid} for one that names no http(s) host
     */
    static @NonNull String normalized(@Nullable String address) {
        if (address == null || address.isBlank()) {
            throw Violations.ofField(ADDRESS.getName(), address,
                HohenheimMicrocopy.SPAMSERVICE.of("address_required"));
        }
        String trimmed = address.strip();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (uri.getHost() == null || scheme == null
                    || !("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))) {
                throw new IllegalArgumentException(trimmed);
            }
        } catch (IllegalArgumentException unreadable) {
            throw Violations.ofField(ADDRESS.getName(), address,
                HohenheimMicrocopy.SPAMSERVICE.of("address_invalid"));
        }
        return trimmed;
    }

    /** @return the host an address names, the address itself when it names none */
    static @Nullable String hostOf(@Nullable String address) {
        if (address == null) {
            return null;
        }
        try {
            String host = URI.create(address).getHost();
            return host == null ? address : host;
        } catch (IllegalArgumentException unreadable) {
            return address;
        }
    }
}
