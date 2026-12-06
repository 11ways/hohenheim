package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.StarterTemplate;
import be.elevenways.hohenheim.instance.VariableDelivery;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceTemplateVariableModel;
import be.elevenways.hohenheim.model.InstanceTemplateVolumeModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceVolumeModel;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.docker.CapabilitiesField;
import be.elevenways.hohenheim.server.instance.variable.SecretVariableType;
import be.elevenways.hohenheim.server.instance.variable.StringVariableType;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.orm.seed.SeedContext;
import be.elevenways.zenit.server.orm.seed.Seeder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Seeds the "Kerberos KDC" starter template once ({@link KerberosKdc}), and every boot brings it and every KDC app
 * onto what the code owns of them ({@link #follow}); operator edits of the rest and a deletion stick.
 *
 * AIDEV-NOTE: never approved (APPROVED_AT stays empty), so only an administrator is offered it: a KDC holds the keys of
 * every machine of its realm. Its config files are the template's, so an operator changes kdc.conf or kadm5.acl on the
 * template or on one app, and the realm is the question every file reads.
 *
 * AIDEV-NOTE: what the code owns is declared on KerberosKdc (owned, CAPABILITIES, DELIVERIES, VOLUMES) and follows the
 * code at every boot, an app taking it at its next start as any changed setting: the image build (its tag is a hash of
 * its packaged context), the capabilities and stop grace its launcher needs, how the realm's keys reach it and its
 * folders with the written-by-Hohenheim-alone fact. The realm, the secrets' values, the ports and their reach, its
 * memory and its config files are the operator's and are never touched; a capability an operator added is kept.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class KerberosKdcTemplateSeeder implements Seeder {

    public KerberosKdcTemplateSeeder() {
    }

    @Override
    public void seed(@NonNull SeedContext ctx) {
        ctx.once(KerberosKdc.LEDGER_KEY, KerberosKdcTemplateSeeder::seedTemplate);
        follow();
    }

    /** Brings the starter template and every KDC app onto what the code owns of them, as every boot does. */
    public static void follow() {
        var templates = Models.get(InstanceTemplateModel.class);
        for (Row template : templates.find()
                .where(InstanceTemplateModel.SOURCE.eq(InstanceTemplateModel.SOURCE_STARTER)).all()) {
            Map<String, Object> settings = RawValues.map(template.get(InstanceTemplateModel.SETTINGS));
            if (!KerberosKdc.IMAGE.equals(settings.get(InstanceKindFields.IMAGE))) {
                continue;
            }
            Map<String, Object> moved = followed(settings);
            if (moved != null) {
                template.set(InstanceTemplateModel.SETTINGS, moved);
                templates.save(template);
            }
            followTemplate(template.get(InstanceTemplateModel.ID));
        }
        var apps = Models.get(InstanceModel.class);
        for (Row app : apps.find().where(InstanceModel.KIND.eq(DockerContainerKind.ID.toString())).all()) {
            if (!KerberosKdc.isKdc(app)) {
                continue;
            }
            // The boot's own consequence of the code it ships, as no request's: the tenant write gate is not asked.
            TenantWrites.inAuthorizedOperation(() -> followApp(app));
        }
    }

    /**
     * @return the settings with what the code owns put back, a capability an operator added beside the code's kept;
     *         null when they hold it already
     */
    private static @Nullable Map<String, Object> followed(@NonNull Map<String, Object> settings) {
        Map<String, Object> moved = new LinkedHashMap<>(settings);
        moved.putAll(KerberosKdc.owned());
        Set<String> capabilities = new LinkedHashSet<>(KerberosKdc.CAPABILITIES);
        capabilities.addAll(CapabilitiesField.declaredIn(settings));
        moved.put(CapabilitiesField.SETTING, List.copyOf(capabilities));
        return moved.equals(settings) ? null : moved;
    }

    /** The template's questions of the realm's keys delivered as the code says, and its folders as it declares them. */
    private static void followTemplate(int templateId) {
        var questions = Models.get(InstanceTemplateVariableModel.class);
        for (Row question : questions.findByTemplateId(templateId)) {
            VariableDelivery delivery = KerberosKdc.DELIVERIES.get(question.get(InstanceTemplateVariableModel.KEY));
            Map<String, Object> settings = RawValues.map(question.get(InstanceTemplateVariableModel.SETTINGS));
            if (delivery != null && !delivery.token().equals(settings.get(SecretVariableType.DELIVERY.getName()))) {
                Map<String, Object> moved = new LinkedHashMap<>(settings);
                moved.put(SecretVariableType.DELIVERY.getName(), delivery.token());
                question.set(InstanceTemplateVariableModel.SETTINGS, moved);
                questions.save(question);
            }
        }
        var volumes = Models.get(InstanceTemplateVolumeModel.class);
        for (InstanceTemplates.VolumeDeclaration declared : KerberosKdc.VOLUMES) {
            Row held = volumes.findByTemplateId(templateId).stream()
                .filter(volume -> declared.name().equals(volume.get(InstanceTemplateVolumeModel.NAME)))
                .findFirst().orElse(null);
            if (held == null) {
                InstanceTemplates.declareVolume(templateId, declared);
            } else if (!Objects.equals(declared.containerPath(), held.get(InstanceTemplateVolumeModel.CONTAINER_PATH))
                    || declared.managed() != Boolean.TRUE.equals(held.get(InstanceTemplateVolumeModel.MANAGED))) {
                held.set(InstanceTemplateVolumeModel.CONTAINER_PATH, declared.containerPath());
                held.set(InstanceTemplateVolumeModel.MANAGED, declared.managed());
                volumes.save(held);
            }
        }
    }

    /**
     * The app's settings, the realm's keys it holds delivered as files (an environment-delivered one moves) and its
     * folders as the code declares them, a missing one declared for its next deploy to make.
     */
    private static void followApp(@NonNull Row app) {
        int appId = app.get(InstanceModel.ID);
        Map<String, Object> moved = followed(InstanceModel.settingsOf(app));
        if (moved != null) {
            app.set(InstanceModel.SETTINGS, moved);
            Models.get(InstanceModel.class).save(app);
            Blast.log("KDC: app", appId, "follows the code's settings at its next start");
        }
        KerberosKdc.DELIVERIES.forEach((key, delivery) -> {
            if (InstanceVariables.deliver(appId, key, delivery)) {
                Blast.log("KDC: app", appId, "takes", key, "as a", delivery.token(), "at its next start");
            }
        });
        for (InstanceTemplates.VolumeDeclaration declared : KerberosKdc.VOLUMES) {
            Row held = null;
            for (Row volume : InstanceVolumes.declaredFor(appId)) {
                if (declared.name().equals(volume.get(InstanceVolumeModel.NAME))) {
                    held = volume;
                }
            }
            String path = Objects.requireNonNull(declared.containerPath());
            if (held == null || !path.equals(held.get(InstanceVolumeModel.CONTAINER_PATH))) {
                held = InstanceVolumes.declare(appId, declared.name(), path,
                    held == null ? declared.quotaBytes() : held.get(InstanceVolumeModel.QUOTA_BYTES),
                    held == null ? declared.exclusive() : Boolean.TRUE.equals(held.get(InstanceVolumeModel.EXCLUSIVE)));
            }
            InstanceVolumes.markManaged(held, declared.managed());
        }
    }

    private static void seedTemplate() {
        Integer templateId = InstanceTemplates.seedStarter(StarterTemplate.KERBEROS_KDC,
            "An MIT Kerberos KDC (krb5kdc and kadmind) for one realm, on"
            + " Debian's own packages. Its database lives in the app's data folder, which only the app writes, and"
            + " every stop and every hour dump it there, so its backups carry it; its master key is a secret of the"
            + " app, never in its environment. Kerberos, kpasswd and kadmin are published on the server's own ports,"
            + " to its local network alone. An existing realm comes in by uploading its kdb5_util dump and the stash"
            + " of the KDC it was made on into the load folder and loading them (app_kerberos), and a principal's"
            + " keytab is kept as a secret of the app that never reaches it.",
            DockerContainerKind.ID.toString(), KerberosKdc.settings());
        if (templateId == null) {
            return;
        }

        // How the master password reaches the app, and the template's folders, are the code's: follow() lays them.
        InstanceTemplates.declareVariable(templateId, KerberosKdc.REALM_VARIABLE, "Realm",
            "The Kerberos realm, in capitals (EXAMPLE.ORG). Its config files and its database are made for it.",
            StringVariableType.ID.toString(), Map.of("pattern", "^" + KerberosKdc.REALM_PATTERN + "$",
                "max_length", 253), true, 1);
        InstanceTemplates.declareVariable(templateId, KerberosKdc.MASTER_PASSWORD_VARIABLE, "Master password",
            "The password a new realm's database is made with and opened by; made when the app is, never shown, and"
                + " handed to the app as a file it removes, never in its environment. A loaded database brings its own"
                + " master key instead.",
            SecretVariableType.ID.toString(), Map.of("generate", true, "generate_bytes", 32), false, 2);

        InstanceTemplates.declareFile(templateId, KerberosKdc.KDC_CONF_PATH, KerberosKdc.KDC_CONF, "0644");
        InstanceTemplates.declareFile(templateId, KerberosKdc.KADM5_ACL_PATH, KerberosKdc.KADM5_ACL, "0644");
        InstanceTemplates.declareFile(templateId, KerberosKdc.KRB5_CONF_PATH, KerberosKdc.KRB5_CONF, "0644");
    }
}
