package be.elevenways.hohenheim.server.spamservice;

import be.elevenways.hohenheim.instance.StarterTemplate;
import be.elevenways.hohenheim.model.InstanceTemplateFileModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.variable.SecretVariableType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.orm.seed.SeedContext;
import be.elevenways.zenit.server.orm.seed.Seeder;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Map;

/**
 * Seeds the "Spam service" starter template once ({@link SpamserviceApp}); operator edits and a deletion stick.
 *
 * AIDEV-NOTE: never approved (APPROVED_AT stays empty), so only an administrator is offered it under "Put something
 * online"; Hohenheim putting its own one online at boot does so under its own system purpose
 * ({@code HohenheimSystemPurposes.SPAM_SERVICE}), never by approving the template for everyone.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class SpamserviceTemplateSeeder implements Seeder {

    public SpamserviceTemplateSeeder() {
    }

    @Override
    public void seed(@NonNull SeedContext ctx) {
        ctx.once(SpamserviceApp.LEDGER_KEY, SpamserviceTemplateSeeder::seedTemplate);
    }

    private static void seedTemplate() {
        var model = Models.get(InstanceTemplateModel.class);
        String name = StarterTemplate.SPAM_SERVICE.familyName();
        if (model.find().where(InstanceTemplateModel.NAME.eq(name)).first() != null) {
            return;
        }
        Row row = model.createEmptyRow();
        row.set(InstanceTemplateModel.NAME, name);
        row.set(InstanceTemplateModel.DESCRIPTION, "The spam service of this Hohenheim, as an app: it scores mail"
            + " and forms, keeps the reputation of addresses and takes the events Hohenheim reports. Hohenheim"
            + " puts it online from Settings, Abuse protection, and connects itself to it.");
        row.set(InstanceTemplateModel.KIND, "hohenheim:docker_container");
        row.set(InstanceTemplateModel.SETTINGS, SpamserviceApp.settings());
        row.set(InstanceTemplateModel.SOURCE, InstanceTemplateModel.SOURCE_STARTER);
        model.save(row);
        int templateId = row.get(InstanceTemplateModel.ID);

        Row key = Models.get(InstanceTemplateVariableModel.class).createEmptyRow();
        key.set(InstanceTemplateVariableModel.TEMPLATE_ID, templateId);
        key.set(InstanceTemplateVariableModel.KEY, SpamserviceApp.KEY_VARIABLE);
        key.set(InstanceTemplateVariableModel.LABEL, "Key");
        key.set(InstanceTemplateVariableModel.DESCRIPTION,
            "The key Hohenheim speaks to its spam service with; made when the app is, never shown.");
        key.set(InstanceTemplateVariableModel.TYPE, SecretVariableType.ID.toString());
        key.set(InstanceTemplateVariableModel.SETTINGS, Map.of("generate", true, "generate_bytes", 32));
        key.set(InstanceTemplateVariableModel.REQUIRED, false);
        Models.get(InstanceTemplateVariableModel.class).save(key);

        Row launcher = Models.get(InstanceTemplateFileModel.class).createEmptyRow();
        launcher.set(InstanceTemplateFileModel.TEMPLATE_ID, templateId);
        launcher.set(InstanceTemplateFileModel.CONTAINER_PATH, SpamserviceApp.LAUNCHER_PATH);
        launcher.set(InstanceTemplateFileModel.CONTENT, SpamserviceApp.LAUNCHER);
        launcher.set(InstanceTemplateFileModel.MODE, "0755");
        Models.get(InstanceTemplateFileModel.class).save(launcher);

        InstanceTemplates.declareVolume(templateId, SpamserviceApp.DATA_VOLUME, SpamserviceApp.DATA_PATH, null, false);
    }
}
