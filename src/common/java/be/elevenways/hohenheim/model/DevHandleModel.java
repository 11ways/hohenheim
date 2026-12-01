package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.UuidField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A person's dev handle: the one DNS label his dev namespace sits under ({@code *.<handle>.<dev.base_domain>}), and
 * the dev-namespace site that serves it once made.
 *
 * AIDEV-NOTE: DevNamespaces alone reads and writes these rows. One row per account and one account per handle (both
 * unique in the table): a handle is taken once, set by default from the account's name through the slug fold, and
 * changed only by the explicit handle change, which moves the namespace. site_id is null until the namespace is first
 * made, and a site gone since is made again by the next ensure.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public class DevHandleModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("dev_handle");
    /** The dev handle model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<DevHandleModel> REF = ModelRef.of(DevHandleModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The account the handle is his. */
    public static final UuidField ACCOUNT_ID = SCHEMA.addField(UuidField.builder("account_id").nullable(false)
        .build());

    /** One lowercase DNS label. */
    public static final StringField HANDLE = SCHEMA.addField(StringField.builder().name("handle").nullable(false)
        .build());

    /** The account's dev-namespace site, null until it is first made. */
    public static final IntegerField SITE_ID = SCHEMA.addField(IntegerField.builder().name("site_id").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** The operations that write these rows are recorded; the rows are their bookkeeping. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("dev handle", "dev handles", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("dev-handle", "dev-handles", Map.of(NounFact.GENDER, "common"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public IntegerField getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "DevHandle"; }
    @Override public String getTableName() { return "dev_handles"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // A handle decides who is served where: never from a query cache.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
