package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.DatabaseEngineModel;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Datasource;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.StoredDocumentValues;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.peer.SharedRow;
import be.elevenways.zenit.server.peer.SharedStates;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * The state kind of database servers (shared engines): what this server tells its master of each of its engines, as
 * the facts its own Database servers list draws (board FO136).
 *
 * AIDEV-NOTE: an entry is the engine's portable document of the columns its list reads ({@link #TOLD}), with this
 * process's verdict beside it (its state line and
 * health, judged here from the engine's own container), keyed by its id; the master revives it as an engine row
 * (PeerRecords.rows) and draws the verdict as told, never judging another server's engine from its own containers. An
 * engine is a shared model, so its commits tell the master at once; a container stopping is seen at the minute
 * compare.
 * AIDEV-NOTE: the kind is declared as describing engines (DatabaseEngineModel.SCHEMA), so core tells every entry by
 * the one rule of what of a row may leave its owner (SharedStates): the list above narrows what is told, it never
 * keeps a secret home; SharedKindsDriftTest probes each secret of the engine against it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DatabaseEngineStates {

    /** The kind an engine's state is offered and kept under. */
    public static final Identifier KIND = HohenheimIds.id("database_engine_state");

    /** The columns the list draws, the only ones told; the superuser's password stays home by core's told rule. */
    private static final List<Field<?, ?>> TOLD = List.of(DatabaseEngineModel.ID, DatabaseEngineModel.NAME,
        DatabaseEngineModel.ENGINE, DatabaseEngineModel.HOST_ID, DatabaseEngineModel.MEMORY_LIMIT_MB,
        DatabaseEngineModel.STATUS);

    private static final AtomicBoolean DECLARED = new AtomicBoolean();

    private DatabaseEngineStates() {
    }

    /** Offers this server's engines' state to its master, once however often the handlers install. */
    public static void declare() {
        if (DECLARED.compareAndSet(false, true)) {
            SharedStates.declare(KIND, DatabaseEngineStates.class, DatabaseEngineModel.SCHEMA,
                DatabaseEngineStates::entries);
        }
    }

    /** @return one entry per engine, its name as the title; the engines are judged together, one read each */
    private static @NonNull List<SharedRow> entries() {
        DatabaseEngineModel model = Models.get(DatabaseEngineModel.class);
        Datasource datasource = model.getResolvedDatasource();
        List<Row> engines = model.find().noCache().all();
        Function<Row, DatabaseVerdict> verdicts = DatabaseVerdict.ofEngines(engines);
        List<SharedRow> entries = new ArrayList<>();
        for (Row engine : engines) {
            Map<String, Object> portable = StoredDocumentValues.portableDocument(model, engine, datasource);
            Map<String, Object> told = new LinkedHashMap<>();
            for (Field<?, ?> column : TOLD) {
                told.put(column.getName(), portable.get(column.getName()));
            }
            DatabaseVerdict verdict = verdicts.apply(engine);
            told.put("state", ToldFacts.line(verdict.cell()));
            told.put("health", ToldFacts.health(verdict.health()));
            entries.add(new SharedRow(String.valueOf((Object) engine.get(DatabaseEngineModel.ID)), null,
                String.valueOf((Object) engine.get(DatabaseEngineModel.NAME)), Zenit.DRY.toJson(told)));
        }
        return entries;
    }
}
