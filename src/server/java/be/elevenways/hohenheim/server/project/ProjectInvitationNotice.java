package be.elevenways.hohenheim.server.project;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.delivery.envelope.InboxEnvelope;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import be.elevenways.zenit.notifications.Notification;
import be.elevenways.zenit.notifications.NotificationRecipient;
import be.elevenways.zenit.notifications.server.Notifications;
import be.elevenways.zenit.notifications.server.watch.PrincipalRecipients;
import be.elevenways.zenit.server.http.ExternalUrls;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 * Tells an account that already exists about its invitation into a project, as an unknown address is told by its
 * account invitation: in its inbox and by mail, linking the main address's Invitations, where it joins or declines.
 *
 * AIDEV-NOTE: the zenit-notifications home, never a private mail: the recipient is resolved through the installed
 * principal seam (its address, name and locale); an invitation given again (another role) is told again.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
final class ProjectInvitationNotice extends Notification {

    private static final Identifier KEY = HohenheimIds.id("project_invitation");

    private final Microcopy title;
    private final Microcopy body;
    private final @Nullable String url;

    private ProjectInvitationNotice(@NonNull Microcopy title, @NonNull Microcopy body, @Nullable String url) {
        this.title = Objects.requireNonNull(title, "title cannot be null");
        this.body = body;
        this.url = url;
    }

    /**
     * Tells the account; one it cannot reach (no address, disabled) is told nothing.
     *
     * @param inviter the name of the Manager who invited, verbatim
     * @param role    the role's label
     */
    static void tell(@NonNull String projectName, @NonNull UUID account, @NonNull String inviter,
                     @NonNull Microcopy role) {
        NotificationRecipient recipient = PrincipalRecipients.resolve(PrincipalRef.account(account));
        if (recipient == null) {
            return;
        }
        String url = ExternalUrls.configuredBase() == null ? null
            : ExternalUrls.requireAbsolute(CmsRoutes.list(HohenheimSlugs.MANAGE, HohenheimSlugs.PROJECT_INVITATIONS));
        Notifications.notify(new ProjectInvitationNotice(
            HohenheimMicrocopy.PROJECT.of("invitation_notice_title").withArg("project", projectName),
            HohenheimMicrocopy.PROJECT.of("invitation_notice_body").withArg("inviter", inviter)
                .withArg("project", projectName).withArg("role", role), url), recipient);
    }

    @Override
    public @NonNull Identifier getKey() {
        return KEY;
    }

    @Override
    public @Nullable MailEnvelope toMail(@NonNull NotificationRecipient recipient) {
        return new MailEnvelope().setSubject(this.title).setTextBody(this.body).setUrl(this.url);
    }

    @Override
    public @Nullable InboxEnvelope toInbox(@NonNull NotificationRecipient recipient) {
        return new InboxEnvelope().setTitle(this.title).setBody(this.body).setIcon("envelope-open");
    }
}
