package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.hohenheim.model.InstanceDatabaseModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.database.DatabaseBackups;
import be.elevenways.hohenheim.server.database.TenantDatabases;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.cms.common.resource.RecordTab;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.result.ActionResult;
import be.elevenways.zenit.common.result.RenderTemplateResult;
import be.elevenways.zenit.common.ui.Icon;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Restore tab on a managed database: connection details plus the dump-upload form posting to the host-declared
 * restore endpoint, offered only while the database serves (DatabaseVerdict) and a dump of it can be stored: the
 * upload is an in-place restore whose fresh pre-restore dump the confirmation names. Otherwise the tab says why
 * instead of offering an upload that can only fail.
 */
public final class DatabaseRestorePage implements RecordTab.Rendered<Row> {

    @Override public @NonNull Identifier id() { return HohenheimIds.id("database_restore"); }
    @Override public @NonNull Microcopy label() { return HohenheimMicrocopy.DATABASE.of("restore"); }
    @Override public @NonNull String slug() { return HohenheimSlugs.Tab.RESTORE; }
    @Override public @NonNull Icon icon() { return Icon.of("upload"); }

    @Override
    public @NonNull ActionResult<?> render(@NonNull PanelRequest request, @NonNull Row record) {
        Conduit conduit = request.conduit();
        String name = record.get(DatabaseModel.NAME);
        Map<String, Object> vars = new HashMap<>(DatabaseConnectionCard.facts(record,
            !CmsSupport.isDelegatedPanel(conduit)));
        String shown = String.valueOf(TenantDatabases.shownName(record));
        vars.put("title", CmsSupport.pageTitle(conduit, HohenheimMicrocopy.DATABASE_RESTORE, shown));
        Microcopy refusal = restoreRefusal(record);
        if (refusal != null) {
            vars.put("restoreRefusal", refusal);
        } else {
            vars.put("restoreUrl", HohenheimEndpoints.DATABASES_RESTORE
                .with(HohenheimEndpoints.DATABASE_NAME, name).toUrl());
            vars.put("restoreConfirm", HohenheimMicrocopy.DATABASE_TAB.of("restore_upload_confirm")
                .withArg("name", shown));
        }
        vars.put("usedBy", usedBy(record.get(DatabaseModel.ID)));
        vars.put("head", recordHead(conduit));
        return new RenderTemplateResult(HohenheimTemplateIds.DATABASE_RESTORE, vars);
    }

    /**
     * Why no outside dump can be restored into the database now, null when one can: it must serve, and a dump of it
     * must have somewhere to go (the pre-restore dump). The tab's own words, and the restore operation's availability.
     */
    static @Nullable Microcopy restoreRefusal(@NonNull Row record) {
        DatabaseVerdict verdict = DatabaseVerdict.ofDatabase(record);
        if (!verdict.serves()) {
            return HohenheimMicrocopy.DATABASE_TAB.of("restore_needs_running").withArg("state",
                verdict.state().label());
        }
        return DatabaseBackups.targetRefusal(record);
    }

    /** Live INSTANCES this database is attached to (env injection), for the "Used by" line. */
    private static @NonNull List<Map<String, Object>> usedBy(Integer databaseId) {
        List<Map<String, Object>> instances = new ArrayList<>();
        InstanceModel instanceModel = Models.get(InstanceModel.class);
        for (Row link : Models.get(InstanceDatabaseModel.class).findByDatabaseId(databaseId)) {
            Row instance = instanceModel.find()
                .where(InstanceModel.ID.eq(link.get(InstanceDatabaseModel.INSTANCE_ID)))
                .first();
            if (instance != null) {
                instances.add(Map.of(
                    "name", String.valueOf(instance.get(InstanceModel.NAME)),
                    "target", CmsRoutes.subpage(HohenheimSlugs.ADMIN, HohenheimSlugs.INSTANCES,
                        instance.get(InstanceModel.ID), "databases")));
            }
        }
        return instances;
    }
}
