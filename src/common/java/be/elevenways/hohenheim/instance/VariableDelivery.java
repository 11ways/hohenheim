package be.elevenways.hohenheim.instance;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.EnumField;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;


/**
 * THE vocabulary of how an app variable's value reaches the app: in its environment, as a file staged into it before
 * it starts, or never (kept on the app for Hohenheim's own use).
 *
 * AIDEV-NOTE: a stored null is {@link #ENVIRONMENT}, every variable written before this existed; a token nobody
 * recognizes reads as {@link #KEPT}, so a drifted row is delivered nowhere rather than into the environment, which
 * {@code docker inspect} and every process of the app read.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum VariableDelivery {

    /** In the app's environment, and in {@code {{KEY}}} of its command and config files. */
    ENVIRONMENT("environment", true, false, true),

    /** As the file {@code /run/secrets/KEY}, staged into the app before every start and nowhere else. */
    FILE("file", false, true, true),

    /** Nowhere: the value is kept on the app for what Hohenheim does with it (a KDC's exported keytab). */
    KEPT("kept", false, false, false);

    /** The folder a file-delivered value is staged into, under its key. */
    public static final String FILE_FOLDER = "/run/secrets";

    private final String token;
    private final boolean inEnvironment;
    private final boolean asFile;
    private final boolean declarable;

    VariableDelivery(@NonNull String token, boolean inEnvironment, boolean asFile, boolean declarable) {
        this.token = token;
        this.inEnvironment = inEnvironment;
        this.asFile = asFile;
        this.declarable = declarable;
    }

    /** @return the stored column value */
    public @NonNull String token() {
        return this.token;
    }

    /** @return whether the value enters the app's environment and its {@code {{KEY}}} substitutions */
    public boolean inEnvironment() {
        return this.inEnvironment;
    }

    /** @return whether the value is staged into the app as a file before it starts */
    public boolean asFile() {
        return this.asFile;
    }

    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.VARIABLE_KIND.of("delivery_" + this.token);
    }

    /** @return the path a file-delivered value of {@code key} is staged at */
    public static @NonNull String filePath(@NonNull String key) {
        return FILE_FOLDER + "/" + key;
    }

    /** The stored column's builder: every member; a null is {@link #ENVIRONMENT}. */
    public static EnumField.@NonNull Builder fieldBuilder(@NonNull String name) {
        return builder(name, false);
    }

    /**
     * The template question's choice of delivery: the members a template may declare, {@link #KEPT} not among them,
     * as a question's answer is meant to reach the app.
     */
    public static EnumField.@NonNull Builder declarableBuilder(@NonNull String name) {
        return builder(name, true).defaultValue(ENVIRONMENT.token);
    }

    private static EnumField.@NonNull Builder builder(@NonNull String name, boolean declarableOnly) {
        EnumField.Builder builder = EnumField.builder(name);
        for (VariableDelivery delivery : values()) {
            if (delivery.declarable || !declarableOnly) {
                builder.value(delivery.token, value -> value
                    .displayName(delivery.token).label(delivery.label()));
            }
        }
        return builder;
    }

    /** @return the member stored as {@code token}: null is {@link #ENVIRONMENT}, an unknown token {@link #KEPT} */
    public static @NonNull VariableDelivery of(@Nullable Object token) {
        if (token == null) {
            return ENVIRONMENT;
        }
        VariableDelivery known = parse(token);
        return known != null ? known : KEPT;
    }

    /** @return the member stored as {@code token}, or null when it is no member (a writer refuses it) */
    public static @Nullable VariableDelivery parse(@Nullable Object token) {
        if (token == null) {
            return null;
        }
        for (VariableDelivery delivery : values()) {
            if (delivery.token.equals(token.toString())) {
                return delivery;
            }
        }
        return null;
    }
}
