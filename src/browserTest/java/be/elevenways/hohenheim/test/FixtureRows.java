package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.test.application.FakeApps;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.field.SchemaField;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;

import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Rows the journeys save, read and remove straight through the models.
 *
 * AIDEV-NOTE: a helper another test class calls lives on a class like this one, never on a test class: protoblast's
 * ClasspathReload refuses to reload an edited test class that another class file names, so a warm test host would
 * start anew for it.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class FixtureRows {

    /**
     * Columns every write moves by design, so they are not evidence of a leak: the ORM
     * stamps {@code updated_at} on every UPDATE.
     */
    public static final Set<String> BOOKKEEPING = Set.of("updated_at");

    private FixtureRows() {
    }

    /** @return the id of a row saved with these values, deleted again at the end */
    public static int record(Class<? extends Model> model, Deque<Runnable> cleanUp, Consumer<Row> fill) {
        Row row = Models.get(model).createEmptyRow();
        fill.accept(row);
        Models.get(model).save(row);
        int id = (Integer) Objects.requireNonNull(Models.get(model).getPrimaryKeyValue(row));
        cleanUp.push(() -> HardDeletes.byId(Models.get(model), id));
        return id;
    }

    /** @return the stored record, which must exist */
    public static Row row(Identifier model, int id) {
        return Objects.requireNonNull(Models.get(model).findById(id), "record " + id);
    }

    /** @return an app record, deleted at the end */
    public static int application(Deque<Runnable> cleanUp, String name) {
        int id = FakeApps.application(name, "v1");
        cleanUp.push(() -> HardDeletes.byId(Models.get(InstanceModel.class), id));
        return id;
    }

    /** Stamps an app's status as the engine and the status reconciler write it: no hook run, no container touched. */
    public static void stampStatus(int appId, String status) {
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
            .assign(InstanceModel.STATUS, status).bypassBehaviours().updateAll();
    }

    /** @return the id of an enabled static site whose name is its slug, serving from a folder of that name */
    public static int site(String name) {
        Row row = Models.get(SiteModel.class).createEmptyRow();
        row.set(SiteModel.NAME, name);
        row.set(SiteModel.SLUG, name);
        row.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        row.set(SiteModel.ENABLED, true);
        row.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
        row.set(SiteModel.SETTINGS, new LinkedHashMap<>(Map.of("root_path", "/tmp/" + name)));
        Models.get(SiteModel.class).save(row);
        return row.get(SiteModel.ID);
    }

    /** A static site answering one exact hostname; the DNS tests that judge hostname authority share it. */
    public static int site(String name, String slug, String hostname) {
        Model sites = Models.get(SiteModel.class);
        Row site = sites.createEmptyRow();
        site.set(SiteModel.NAME, name);
        site.set(SiteModel.SLUG, slug);
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        site.set(SiteModel.STATUS, "active");
        site.set(SiteModel.ENABLED, true);
        sites.save(site);
        Model domains = Models.get(SiteDomainModel.class);
        Row domain = domains.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, site.get(SiteModel.ID));
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domain.set(SiteDomainModel.FORCE_SSL, false);
        domains.save(domain);
        return site.get(SiteModel.ID);
    }

    /** @return the site's settings as stored now, empty for none */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> settingsOf(int siteId) {
        Object settings = Models.get(SiteModel.class).findById(siteId).get(SiteModel.SETTINGS);
        return settings instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    /** @return the site's registration token as stored now, null for none */
    public static String tokenOf(int siteId) {
        Object token = settingsOf(siteId).get("registration_token");
        return token == null ? null : String.valueOf(token);
    }

    /** @return the rule's place among its siblings, as stored now */
    public static int sortOf(int ruleId) {
        return Objects.requireNonNull(Models.get(AccessRuleModel.class).find().noCache()
            .where(AccessRuleModel.ID.eq(ruleId)).first().get(AccessRuleModel.SORT));
    }

    /** Removes a protected path and the list its protection made. */
    public static void forget(Row path) {
        HardDeletes.byId(Models.get(ProtectedPathModel.class), path.get(ProtectedPathModel.ID));
        HardDeletes.byId(Models.get(AccessListModel.class), path.get(ProtectedPathModel.ACCESS_LIST_ID));
    }

    /**
     * Every stored column of the row, as the database holds it.
     *
     * AIDEV-NOTE: table-stored and localized fields are skipped rather than read -- the
     * first throws on a plain {@code row.get}, the second needs a locale chain. No
     * resource here declares either as inline-editable (the framework refuses a
     * localized one at registration), so the skip cannot hide a leak they would carry.
     */
    public static Map<String, Object> storedValues(Model model, int id) {
        Row row = model.findById(id);
        assertThat(row).as("the fixture row of " + model.getModelId() + " still exists").isNotNull();
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, Field<?, ?>> entry : model.getSchema().getFields().entrySet()) {
            Field<?, ?> field = entry.getValue();
            if (field.isLocalized()
                    || (field instanceof SchemaField schema && schema.isTableStored())) {
                continue;
            }
            values.put(entry.getKey(), row.get(field));
        }
        return values;
    }
}
