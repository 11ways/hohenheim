package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * The one spam service this Hohenheim uses (board FO138): which one ({@link #USE}, none without a value), the address
 * and key of one at an address, and the app Hohenheim runs its own as.
 *
 * AIDEV-NOTE: a row is only ever written by the spam service operations (SpamserviceUseOperations), after the service
 * at that address answered and accepted that key, so what is stored is always a spam service that once answered. Its
 * own app's address (its loopback port) and key (a generated secret variable of the app) are the app's own, so
 * {@link #ADDRESS} and {@link #KEY} stay empty for OWN; {@link #KEY} holds a child process's key only until the boot
 * puts its app online with it (M016, SpamserviceApp.boot).
 */
public class SpamserviceInstallationModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("spamservice_installation");

    /** The installation model's reference: the noun of the spam service operations. */
    public static final ModelRef<SpamserviceInstallationModel> REF = ModelRef.of(SpamserviceInstallationModel.class,
        MODEL_ID);

    public static final int SINGLETON_ID = 1;
    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(
        IntegerField.builder().name("id").defaultValue(SINGLETON_ID).build());

    /** Which spam service is used, one value per {@link SpamserviceUse} member; none without a value. */
    public static final EnumField USE = SCHEMA.addField(useField());

    /** The address of one at an address; empty for its own app, whose address is the app's. */
    public static final StringField ADDRESS = SCHEMA.addField(StringField.builder().name("address")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("spam_service_address")).build());

    /**
     * The key one at an address accepts, as an administrator gave it; written once, never shown. Empty for its own app,
     * whose key is the app's.
     */
    public static final StringField KEY = SCHEMA.addField(
        StringField.builder().name("controller_key").secret().encrypted().filterable(false).build());

    /** When the key in force was set, the one fact about it a screen says. */
    public static final DateTimeField KEY_SET_AT = SCHEMA.addField(DateTimeField.builder().name("key_set_at").build());

    /** The app Hohenheim runs its own spam service as; it outlives a switch to one at an address. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(IntegerField.builder().name("instance_id").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("updated_at").build());

    private static @NonNull EnumField useField() {
        EnumField.Builder builder = EnumField.builder("use");
        for (SpamserviceUse use : SpamserviceUse.values()) {
            builder.value(use.token(), v -> v.displayName(use.token())
                .label(use.label()).icon(use.icon()).color(use.color()));
        }
        return builder.label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("spam_service_use")).build();
    }

    /** @return the spam service in use, null for none */
    public static @Nullable SpamserviceUse useOf(@Nullable Row row) {
        return row == null ? null : SpamserviceUse.ofToken(row.get(USE));
    }

    /** Returns the one configured installation row without creating it. */
    public @Nullable Row installation() {
        return findById(SINGLETON_ID);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("spam service", "spam services", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("spamdienst", "spamdiensten", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SpamserviceInstallation"; }
    @Override public String getTableName() { return "spamservice_installations"; }
    @Override public Schema getSchema() { return SCHEMA; }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());
}
