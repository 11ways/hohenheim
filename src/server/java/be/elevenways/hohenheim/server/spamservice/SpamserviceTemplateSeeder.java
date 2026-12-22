package be.elevenways.hohenheim.server.spamservice;

import be.elevenways.hohenheim.instance.ReadinessKind;
import be.elevenways.hohenheim.instance.StarterTemplate;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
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
        ctx.once(SpamserviceApp.LEDGER_KEY + ".ready-when-it-answers",
            SpamserviceTemplateSeeder::readyWhenItAnswers);
    }

    /**
     * An app of the template counts as started once its spam service answers. Only a template that still waits for its
     * port, as it was seeded, changes: the daemon opens that port whether or not anything in the container listens.
     */
    private static void readyWhenItAnswers() {
        Row template = SpamserviceApp.template();
        if (template == null
                || !ReadinessKind.PORT.token().equals(template.get(InstanceTemplateModel.READINESS_KIND))) {
            return;
        }
        template.set(InstanceTemplateModel.READINESS_KIND, ReadinessKind.HTTP.token());
        template.set(InstanceTemplateModel.READINESS_TARGET, SpamserviceApp.READY_PATH);
        Models.get(InstanceTemplateModel.class).save(template);
    }

    private static void seedTemplate() {
        Integer templateId = InstanceTemplates.seedStarter(StarterTemplate.SPAM_SERVICE,
            "The spam service of this Hohenheim, as an app: it scores mail"
            + " and forms, keeps the reputation of addresses and takes the events Hohenheim reports. Hohenheim"
            + " puts it online from Settings, Abuse protection, and connects itself to it.",
            "hohenheim:docker_container", SpamserviceApp.settings());
        if (templateId == null) {
            return;
        }
        InstanceTemplates.declareVariable(templateId, SpamserviceApp.KEY_VARIABLE, "Key",
            "The key Hohenheim speaks to its spam service with; made when the app is, never shown.",
            SecretVariableType.ID.toString(), Map.of("generate", true, "generate_bytes", 32), false, null);
        InstanceTemplates.declareFile(templateId, SpamserviceApp.LAUNCHER_PATH, SpamserviceApp.LAUNCHER, "0755");
        InstanceTemplates.declareVolume(templateId, SpamserviceApp.DATA_VOLUME, SpamserviceApp.DATA_PATH, null, false);
    }
}
