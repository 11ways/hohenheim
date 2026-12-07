package be.elevenways.hohenheim.model;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.IntegerField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.TextField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * A group number a removed shared folder of this installation held on its server's ledger, until the ledger gave it
 * back: what the settling may release (SharedFolders.settleLedgers), and nothing else.
 *
 * AIDEV-NOTE: written in the transaction that removes the folder's row and removed once the server released the
 * number, so a release that failed, or never ran, is retried by number and path; a ledger line no row of this table
 * names (another installation's, or a folder made by hand) is never released by this installation.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@BlastAutoLoad
public class SharedGroupReleaseModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("shared_group_release");
    /** The release model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SharedGroupReleaseModel> REF = ModelRef.of(SharedGroupReleaseModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());

    /** The server whose ledger holds the number. */
    public static final IntegerField SERVER_ID = SCHEMA.addField(IntegerField.builder().name("server_id").required()
        .build());

    /** The removed folder's directory on that server, as the ledger names it. */
    public static final StringField HOST_PATH = SCHEMA.addField(StringField.builder().name("host_path").required()
        .build());

    /** The number its row held. */
    public static final IntegerField GROUP_ID = SCHEMA.addField(IntegerField.builder().name("group_id").required()
        .build());

    /**
     * Why the removed folder's directory is still on its server, as its removal or the last settling met it; null once
     * it is gone. The server's page says it while it is set, and the settling tries the removal again.
     */
    public static final TextField LEFT_REASON = SCHEMA.addField(TextField.builder().name("left_reason")
        .nullable(true).build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    /** Bookkeeping of a removal already recorded on its folder: never recorded itself. */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.untracked());

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("group number to give back", "group numbers to give back",
            Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("terug te geven groepsnummer", "terug te geven groepsnummers",
            Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }
    @Override public Identifier getModelId() { return MODEL_ID; }
    @Override public IntegerField getPrimaryKeyField() { return ID; }
    @Override public String getModelName() { return "SharedGroupRelease"; }
    @Override public String getTableName() { return "shared_group_releases"; }
    @Override public Schema getSchema() { return SCHEMA; }
    // A settling reads what the last removal wrote, never a cached answer.
    @Override public Long getQueryCacheDuration() { return 0L; }
}
