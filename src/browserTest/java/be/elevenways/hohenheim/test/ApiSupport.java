package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.ProjectModel;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.cms.CertificateOperations;
import be.elevenways.hohenheim.server.cms.InstanceFromTemplatePage;
import be.elevenways.hohenheim.server.instance.OwnedInstances;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.text.HtmlEscape;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.cms.common.page.CmsEndpoints;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.render.action.CmsConfirmation;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.server.microcopy.ShippedCatalogs;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** The plumbing the API journey tests share: body encoding, response field reads, and a user row. */
public final class ApiSupport {

    private static final Pattern ID = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");
    private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern FIELD = Pattern.compile("\"field\"\\s*:\\s*\"([^\"]+)\"");

    private ApiSupport() {
    }

    /** A urlencoded body from alternating key/value pairs. */
    public static String form(String... pairs) {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < pairs.length; i += 2) {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(URLEncoder.encode(pairs[i], StandardCharsets.UTF_8)).append('=')
                .append(URLEncoder.encode(pairs[i + 1], StandardCharsets.UTF_8));
        }
        return body.toString();
    }

    /** The id the response carries. */
    public static int idOf(String json) {
        Matcher matcher = ID.matcher(json);
        assertThat(matcher.find()).as("the response carries an id: " + json).isTrue();
        return Integer.parseInt(matcher.group(1));
    }

    /** The refusal code the response carries. */
    public static String codeOf(String json) {
        Matcher matcher = CODE.matcher(json);
        assertThat(matcher.find()).as("the refusal carries a code: " + json).isTrue();
        return matcher.group(1);
    }

    /** The path of the value the refusal names, or null when it names none. */
    public static String fieldOf(String json) {
        Matcher matcher = FIELD.matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** An enabled user row; returns its id. */
    public static UUID user(String email, String name) {
        Row user = Models.get(UserModel.class).createEmptyRow();
        user.set(UserModel.EMAIL, email);
        user.set(UserModel.DISPLAY_NAME, name);
        user.set(UserModel.ENABLED, true);
        user.set(UserModel.CREATED_AT, Now.instant());
        user.set(UserModel.UPDATED_AT, Now.instant());
        Models.get(UserModel.class).save(user);
        return user.get(UserModel.ID);
    }

    /** An enabled user row whose display name is its email; returns its id. */
    public static UUID user(String email) {
        return user(email, email);
    }

    /** A project row (its permission group made on save); returns its id. */
    public static int project(String name) {
        Row row = Models.get(ProjectModel.class).createEmptyRow();
        row.set(ProjectModel.NAME, name);
        Models.get(ProjectModel.class).save(row);
        return row.get(ProjectModel.ID);
    }

    /** A Docker container instance row in its created state, owned by nobody; returns its id. */
    public static int instance(String name) {
        Row row = Models.get(InstanceModel.class).createEmptyRow();
        row.set(InstanceModel.NAME, name);
        row.set(InstanceModel.KIND, "hohenheim:docker_container");
        row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "alpine", "tag", "latest")));
        row.set(InstanceModel.STATUS, InstanceModel.STATUS_CREATED);
        Models.get(InstanceModel.class).save(row);
        return row.get(InstanceModel.ID);
    }

    /**
     * An instance of a kind only another record makes (a stack's service, a managed database's container), stopped,
     * written in its owner's scope as that owner writes it: outside that scope the row is read-only.
     *
     * @param source the owner's generated-rows source (StackInstances.SOURCE, DatabaseInstances.SOURCE)
     * @return what deletes it again, in that same scope
     */
    public static Runnable ownedInstance(String source, Identifier owner, int ownerId, String kind, String name,
                                         int hostId) {
        InstanceModel instances = Models.get(InstanceModel.class);
        Row row = instances.createEmptyRow();
        OwnedInstances.inScopeUnchecked(source, owner, ownerId, () -> {
            row.set(InstanceModel.NAME, name);
            row.set(InstanceModel.KIND, kind);
            row.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "nginx")));
            row.set(InstanceModel.STATUS, InstanceModel.STATUS_STOPPED);
            row.set(InstanceModel.HOST_ID, hostId);
            instances.save(row);
        });
        return () -> OwnedInstances.inScopeUnchecked(source, owner, ownerId, () -> HardDeletes.row(instances, row));
    }

    /**
     * The from-template wizard's no-script final submit: its invoke route in the panel, over the template, with the
     * transport fields a document posts once (a fresh invocation and the opened-document confirmation).
     *
     * @return the path, with the template as the selected subject
     */
    public static String fromTemplateTarget(String panel, Object templateId) {
        return CmsRoutes.invoke(panel, HohenheimSlugs.INSTANCES_FROM_TEMPLATE, InstanceFromTemplatePage.CREATE.id())
            .with(CmsEndpoints.SUBJECT_PARAM, String.valueOf(templateId)).toUrl();
    }

    /** @return the transport fields the wizard's document posts beside its input */
    public static String fromTemplateTransport() {
        return invokeTransport();
    }

    /** @return the transport fields every no-script operation submit posts beside its input */
    public static String invokeTransport() {
        return form(CmsEndpoints.INVOCATION_PARAM.getName(), UUID.randomUUID().toString(),
            CmsConfirmation.FIELD, CmsConfirmation.PLAIN_PROOF);
    }

    /** @return the certificate list's "Request certificate" invoke path */
    public static String requestCertificateTarget() {
        return CmsRoutes.invoke(HohenheimSlugs.ADMIN, HohenheimSlugs.CERTIFICATES, CertificateOperations.REQUEST.id())
            .toUrl();
    }

    /** @return a shipped message's English text as a page escapes it */
    public static String shippedText(Microcopy message) {
        return HtmlEscape.text(message.resolve(LocaleChain.ofTags("en"), new ShippedCatalogs()));
    }
}
