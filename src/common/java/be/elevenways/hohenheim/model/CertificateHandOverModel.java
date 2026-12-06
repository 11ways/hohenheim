package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * A certificate of this server handed to an app: its {@code fullchain.pem} and {@code privkey.pem} are written into a
 * folder of the app, again after every renewal (CertificateHandOvers).
 *
 * AIDEV-NOTE: NOT shared with a linked master, as certificates are not (docs/cluster.md): the row names a certificate
 * only this server holds. The files are generated instance_files rows with EMPTY content, rendered from the
 * certificate at every staging (GeneratedInstanceFiles), so the key is never copied into a row a master keeps.
 *
 * AIDEV-NOTE: a row whose certificate is null is one whose certificate Hohenheim is ordering for it (a name in a zone
 * it answers, board FO154): it has no file rows until the certificate is issued, and its renewal_error then says why
 * the order failed. The row is also what declares its name served (CertificateAuthority), so the order may be placed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class CertificateHandOverModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("certificate_hand_over");
    /** The hand-over model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<CertificateHandOverModel> REF = ModelRef.of(CertificateHandOverModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The app the files are written into. */
    public static final IntegerField INSTANCE_ID = SCHEMA.addField(IntegerField.builder().name("instance_id")
        .required().label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("instance")).build());

    /** The certificate handed over; null while Hohenheim orders it for this hand-over. */
    public static final IntegerField CERTIFICATE_ID = SCHEMA.addField(IntegerField.builder().name("certificate_id")
        .build());

    /** The name the certificate was asked for, lower case. */
    public static final StringField NAME = SCHEMA.addField(StringField.builder().name("name").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("certificate_hand_over_name")).build());

    /** The folder in the app the two files are written into, absolute. */
    public static final StringField FOLDER = SCHEMA.addField(StringField.builder().name("folder").required()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("certificate_hand_over_folder")).build());

    /** What a renewal does to the app: a {@code HandOverRenewal} key. */
    public static final StringField ON_RENEWAL = SCHEMA.addField(StringField.builder().name("on_renewal")
        .required().build());

    /** When the files last reached the app, null until they did. */
    public static final DateTimeField WRITTEN_AT = SCHEMA.addField(DateTimeField.builder().name("written_at").build());

    /**
     * Why the order of the certificate (while it has none), or the files or the app's restart or signal after the last
     * renewal failed; null when nothing did.
     */
    public static final StringField RENEWAL_ERROR = SCHEMA.addField(StringField.builder().name("renewal_error")
        .build());

    /** When {@link #RENEWAL_ERROR} was stamped, null beside a null one. */
    public static final DateTimeField RENEWAL_FAILED_AT = SCHEMA.addField(DateTimeField.builder()
        .name("renewal_failed_at").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** A hand-over's change is filed on its app. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes()
        .filedOn(InstanceModel.class, row -> row.get(INSTANCE_ID)));

    /** @return every hand-over of the given apps, by app and folder */
    public @NonNull List<Row> findForApps(@NonNull Collection<Integer> instanceIds) {
        if (instanceIds.isEmpty()) {
            return List.of();
        }
        return find().where(INSTANCE_ID.in(instanceIds)).orderBy(INSTANCE_ID, SortOrder.ASC)
            .orderBy(FOLDER, SortOrder.ASC).all();
    }

    /** @return every hand-over of the given certificates, oldest first */
    public @NonNull List<Row> findForCertificates(@NonNull Collection<Integer> certificateIds) {
        if (certificateIds.isEmpty()) {
            return List.of();
        }
        return find().noCache().where(CERTIFICATE_ID.in(certificateIds)).orderBy(ID, SortOrder.ASC).all();
    }

    /** @return the app's hand-over into the folder, or null */
    public @Nullable Row findAt(int instanceId, @NonNull String folder) {
        return find().noCache().where(INSTANCE_ID.eq(instanceId)).and(FOLDER.eq(folder)).first();
    }

    /** @return a hand-over naming {@code hostname} (lower case, as it is stored), or null */
    public @Nullable Row findNamed(@NonNull String hostname) {
        return find().noCache().where(NAME.eq(hostname)).orderBy(ID, SortOrder.ASC).first();
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("certificate hand-over", "certificate hand-overs", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("certificaatoverdracht", "certificaatoverdrachten", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public Field<?, ?> getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "CertificateHandOver"; }
    @Override public String getTableName() { return "certificate_hand_overs"; }
    @Override public Schema getSchema() { return SCHEMA; }
}
