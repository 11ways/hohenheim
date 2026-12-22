package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.zenit.delivery.envelope.MailEnvelope;
import org.checkerframework.checker.nullness.qual.NonNull;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What an alert's mail says beside the server it was sent from: every alert's mail names that server before its
 * subject and under its text (AlertsTest holds the words), so a journey reads its own words alone.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class AlertMails {

    private AlertMails() {
    }

    /** @return the alert's headline, the sending server's name before it taken off */
    public static @NonNull String subject(@NonNull MailEnvelope mail) {
        String sender = LinkedServers.ownName() + ": ";
        assertThat(mail.getSubject()).as("the mail names the server it comes from").startsWith(sender);
        return mail.getSubject().substring(sender.length());
    }

    /** @return what the alert means, the line naming the sending server taken off */
    public static @NonNull String text(@NonNull MailEnvelope mail) {
        String text = mail.getTextBody();
        int sender = text.lastIndexOf("\n\n");
        assertThat(text.substring(sender)).as("the mail's last line names the server it comes from")
            .endsWith(" " + LinkedServers.ownName() + ".");
        return text.substring(0, sender);
    }
}
