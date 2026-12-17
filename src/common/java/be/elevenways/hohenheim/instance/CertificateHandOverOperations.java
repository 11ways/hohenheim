package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.activity.OperationSentences;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.edit.FormStep;
import be.elevenways.zenit.common.edit.OptionSource;
import be.elevenways.zenit.common.edit.Plain;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.edit.StepAnswers;
import be.elevenways.zenit.common.edit.SummaryLine;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationCommand;
import be.elevenways.zenit.common.operation.OperationFact;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.OperationVerb;
import be.elevenways.zenit.common.orm.command.CommandExecution;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * A certificate of the app's server handed to the app as two files in a folder of it, and taken back: by the app's
 * Network tab and by tool (app_certificate).
 *
 * AIDEV-NOTE: the gate asks config on the app; who may hand one over at all (an administrator, since the key then
 * lives in the app) and every refusal before a change are CertificateHandOvers', which the handler runs. The folder
 * names the hand-over within its app, so the take-back is drawn once per line with the folder as its item.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CertificateHandOverOperations {
    private static final OperationCommand COMMAND = OperationCommand.perSubject(InstanceOperations.KEYS)
        .execution(CommandExecution.OUTSIDE_TRANSACTION);

    /** The name the certificate is for; a certificate of this server covering it is handed over. */
    public static final StringField NAME = StringField.builder("name").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("certificate_hand_over_name"))
        .help(HohenheimMicrocopy.HELP.of("certificate_hand_over_name_help"))
        .placeholder("vpn.example.com").build();

    /** The folder in the app the two files are written into. */
    public static final StringField FOLDER = StringField.builder("folder").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("certificate_hand_over_folder"))
        .help(HohenheimMicrocopy.HELP.of("certificate_hand_over_folder_help"))
        .placeholder("/certs").monospace().build();

    /** What a renewal does to the app: a {@link HandOverRenewal} key; its words are the operation's and its cards'. */
    public static final StringField ON_RENEWAL = StringField.builder("on_renewal")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("certificate_hand_over_on_renewal"))
        .defaultValue(HandOverRenewal.RESTART.storageKey()).build();

    /**
     * The dialog's form (board FO154 screen 7): the key warning under the renewal cards, and one step whose summary
     * reads its own answers, so the sentence of what happens follows the chosen renewal.
     */
    private static final FormSpec HAND_OVER_INPUT = FormSpec.builder()
        .add(Plain.of(NAME))
        .add(Plain.of(FOLDER))
        .add(Select.of(ON_RENEWAL).options(OptionSource.of(HandOverRenewal.options()))
            .presentation(Select.Presentation.CARDS)
            .note(record -> HohenheimMicrocopy.APP_NETWORK.of("certificate_hand_over_key_lives")).build())
        .step(new FormStep("hand_over", HohenheimMicrocopy.APP_NETWORK.of("certificate_hand_over"), null,
            List.of(NAME.getName(), FOLDER.getName(), ON_RENEWAL.getName()))
            .summarizedWithItsOwn(CertificateHandOverOperations::handOverSummary))
        .build();

    /** @return the dialog's sentence of what the answers do, nothing until both the name and the folder are given */
    private static @NonNull List<SummaryLine> handOverSummary(@NonNull StepAnswers answers) {
        Row app = answers.subject(Row.class);
        String name = answers.text(NAME.getName());
        String folder = answers.text(FOLDER.getName());
        if (app == null || name == null || name.isBlank() || folder == null || folder.isBlank()) {
            return List.of();
        }
        HandOverRenewal renewal = Objects.requireNonNullElse(HandOverRenewal.of(answers.text(ON_RENEWAL.getName())),
            HandOverRenewal.RESTART);
        return List.of(new SummaryLine(HohenheimMicrocopy.APP_NETWORK.of("certificate_hand_over"),
            renewal.summary(InstanceModel.nameOf(app), BlastString.lower(name.trim()), folder.trim())));
    }

    private static final FormSpec TAKE_BACK_INPUT = FormSpec.builder()
        .add(FOLDER)
        .build();

    /**
     * What a hand-over asks.
     *
     * @param name       the name a certificate of this server must cover
     * @param folder     the folder in the app
     * @param on_renewal a {@link HandOverRenewal} key, null for a restart; named as the form's entry
     */
    public record HandOverInput(@Nullable String name, @Nullable String folder, @Nullable String on_renewal) {
    }

    /**
     * What a take-back asks.
     *
     * @param folder the folder the hand-over writes into
     */
    public record TakeBackInput(@Nullable String folder) {
    }

    /**
     * What a hand-over answers.
     *
     * @param certificate the certificate's own name, as its list shows it; the name asked while it is ordered
     * @param written     whether the files reached the app now; false: they are written as it is next made
     * @param ordering    whether no certificate covered the name and Hohenheim orders one for the app now: its files
     *                    are written once it is issued
     * @param nextDeploy  whether the app runs as releases of its source: the files reach the release its next deploy
     *                    makes, never the one running now
     */
    @HawkeyeClass
    public record HandedOver(@NonNull String certificate, @NonNull String folder, @NonNull String onRenewal,
                             boolean written, boolean ordering, boolean nextDeploy) {

        /** @return the folder and the certificate, as a run records an outcome */
        @Override
        public @NonNull String toString() {
            return this.certificate + " in " + this.folder;
        }
    }

    /** Hands a certificate of the app's server to the app as fullchain.pem and privkey.pem in a folder of it. */
    public static final Operation<Row, HandOverInput, HandedOver> HAND_OVER =
        Operation.declare(HohenheimIds.id("hand_over_certificate"))
            .happened(OperationSentences.of("hand_over_certificate"))
            .label(HohenheimMicrocopy.APP_NETWORK.of("certificate_hand_over"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("hand_over_certificate_description"))
            .icon(Icon.of("certificate"))
            .one(InstanceOperations.INSTANCE)
            .verb(OperationVerb.LINK)
            .assistantNoun("app_certificate")
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(HAND_OVER_INPUT, HandOverInput.class,
                values -> new HandOverInput(values.get(NAME), values.get(FOLDER), values.get(ON_RENEWAL))))
            .result(HandedOver.class)
            .command(COMMAND)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    /** Takes a handed certificate back: its files leave the app and are no longer written. */
    public static final Operation<Row, TakeBackInput, Integer> TAKE_BACK =
        Operation.declare(HohenheimIds.id("take_back_certificate"))
            .happened(OperationSentences.of("take_back_certificate"))
            .label(HohenheimMicrocopy.APP_NETWORK.of("certificate_take_back"))
            .description(HohenheimMicrocopy.HOHENHEIM.of("take_back_certificate_description"))
            .icon(Icon.of("rotate-left"))
            .one(InstanceOperations.INSTANCE)
            .verb(OperationVerb.UNLINK)
            .assistantNoun("app_certificate")
            .gate(InstanceOperations.gate(HohenheimCapabilities.CONFIG))
            .input(OperationInput.of(TAKE_BACK_INPUT, TakeBackInput.class,
                values -> new TakeBackInput(values.get(FOLDER))))
            .result(Integer.class)
            .command(COMMAND)
            .facts(OperationFact.REACHES_OUTSIDE, OperationFact.DESTRUCTIVE, OperationFact.RUNS_WHERE_SUBJECT_LIVES)
            .register();

    private CertificateHandOverOperations() {
    }
}
