package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.model.LinkedServerModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Map;

/**
 * The master's side of the {@code ask} call, for the round of checks from outside (CheckRounds): one call to one
 * server it manages, presenting the link's key.
 *
 * AIDEV-NOTE: a server that answers anything but 200 (a build without {@code ask} answers 404, a refusal 401 or 403)
 * or does not answer is simply not heard this round; the link's own check says what is wrong with it. One that lets
 * this server only look is not asked, from its first refusal on also when its status answer has not said so yet.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OutsideAsks {

    private OutsideAsks() {
    }

    /** @return the managed server's answer's body, null when it was not heard */
    public static @Nullable Map<String, Object> ask(@NonNull Row server, @NonNull Map<String, Object> body) {
        if (LinkedServers.stopsSending(server) || MasterReach.onlyLooksAt(server)) {
            return null;
        }
        LinkCalls.Answer answer = LinkCalls.ask(server.get(LinkedServerModel.BASE_URL),
            server.get(LinkedServerModel.LINK_KEY), body);
        return !MasterReach.refusedBy(server, answer) && answer instanceof LinkCalls.Answered answered
            && answered.status() == 200 ? answered.body() : null;
    }
}
