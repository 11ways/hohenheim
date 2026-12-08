package be.elevenways.hohenheim.server.dns;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.xbill.DNS.Message;

/**
 * What one asker of a listener is answered from: a side of the zone store ({@link DnsResponder}), or a network's own
 * names with what it passes on ({@code LocalNetworkAnswers}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@FunctionalInterface
public interface DnsView {

    /** @return the answer and its source owner, or null when the query must be dropped */
    DnsResponder.@Nullable Answer answer(@NonNull Message query);
}
