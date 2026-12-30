package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.ui.ColorHue;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * One persisted Docker-reconciler finding: how a container, volume or network on one
 * server was attributed. The scheduled reconciler makes a server's findings its last
 * sweep's: a resource found again keeps its row and its code, and a new one waits without a code while a linked
 * server holds no number (it gets one with the next block its master grants). The dashboard attention list reads the
 * stored rows so no render ever probes a daemon.
 */
public class ReconcileFindingModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("reconcile_finding");
    /** The reconcile finding model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<ReconcileFindingModel> REF = ModelRef.of(ReconcileFindingModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a reconcile finding is named by in an assistant's tools: "RF12"; one sweep may find hundreds. */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "RF").grantedInBlocksOf(1_000));

    /** {@link #BUCKET}: owner resolves to a live record. */
    public static final String BUCKET_OWNED = "owned";

    /** {@link #BUCKET}: attributed to us, but the record is gone or soft-deleted. */
    public static final String BUCKET_ORPHANED = "orphaned";

    /** {@link #BUCKET}: no owner claim, but a recognised third-party convention. */
    public static final String BUCKET_FOREIGN_KNOWN = "foreign_known";

    /** {@link #BUCKET}: unrecognised, and its name collides with our naming schemes. */
    public static final String BUCKET_FOREIGN_COLLIDING = "foreign_colliding";

    /** {@link #BUCKET}: unrecognised and unrelated to us. */
    public static final String BUCKET_FOREIGN_UNRELATED = "foreign_unrelated";

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final StringField SERVER_NAME = SCHEMA.addField(
        StringField.builder().name("server_name")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("server")).build());
    public static final EnumField KIND = SCHEMA.addField(EnumField.builder("kind")
        .value("container", v -> v.displayName("Container")
            .label(HohenheimMicrocopy.RECONCILE_KIND.of("container")).icon("cube").color(ColorHue.BLUE))
        .value("volume", v -> v.displayName("Volume")
            .label(HohenheimMicrocopy.RECONCILE_KIND.of("volume")).icon("database").color(ColorHue.PURPLE))
        .value("network", v -> v.displayName("Network")
            .label(HohenheimMicrocopy.RECONCILE_KIND.of("network")).icon("diagram-project").color(ColorHue.TEAL))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("kind"))
        .build());
    public static final StringField RESOURCE_NAME = SCHEMA.addField(
        StringField.builder().name("resource_name")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("resource_name")).build());
    public static final EnumField BUCKET = SCHEMA.addField(EnumField.builder("bucket")
        .value(BUCKET_OWNED, v -> v.displayName("Owned")
            .label(HohenheimMicrocopy.RECONCILE_BUCKET.of(BUCKET_OWNED)).icon("circle-check").color(ColorHue.GREEN))
        .value(BUCKET_ORPHANED, v -> v.displayName("Orphaned")
            .label(HohenheimMicrocopy.RECONCILE_BUCKET.of(BUCKET_ORPHANED)).icon("circle-exclamation")
            .color(ColorHue.RED))
        .value(BUCKET_FOREIGN_KNOWN, v -> v.displayName("Foreign (known)")
            .label(HohenheimMicrocopy.RECONCILE_BUCKET.of(BUCKET_FOREIGN_KNOWN)).icon("circle-info")
            .color(ColorHue.GRAY))
        .value(BUCKET_FOREIGN_COLLIDING, v -> v.displayName("Foreign (colliding)")
            .label(HohenheimMicrocopy.RECONCILE_BUCKET.of(BUCKET_FOREIGN_COLLIDING)).icon("triangle-exclamation")
            .color(ColorHue.ORANGE))
        .value(BUCKET_FOREIGN_UNRELATED, v -> v.displayName("Foreign (unrelated)")
            .label(HohenheimMicrocopy.RECONCILE_BUCKET.of(BUCKET_FOREIGN_UNRELATED)).icon("circle")
            .color(ColorHue.GRAY))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("finding_bucket"))
        .build());
    /** How the attribution was made: owner_label, stack_label, name, foreign_label or none. */
    public static final StringField EVIDENCE = SCHEMA.addField(
        StringField.builder().name("evidence")
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("evidence")).build());
    public static final StringField OWNER_MODEL = SCHEMA.addField(
        StringField.builder().name("owner_model").nullable(true).build());
    public static final StringField OWNER_ID = SCHEMA.addField(
        StringField.builder().name("owner_id").nullable(true).build());
    public static final StringField DETAIL = SCHEMA.addField(
        StringField.builder().name("detail").nullable(true)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("detail")).build());
    public static final DateTimeField CREATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("updated_at").build());

    static {
        // A finding is about ONE named resource on a host; the kind and bucket are badges.
        SCHEMA.setDisplayFields(RESOURCE_NAME);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("reconcile finding", "reconcile findings", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("afstemmingsbevinding", "afstemmingsbevindingen", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "ReconcileFinding"; }

    @Override
    public String getTableName() { return "reconcile_findings"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** A derived cache of the last sweep: never recorded (it records nothing today either). */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());
}
