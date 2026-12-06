package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.channel.ChannelHandler;
import be.elevenways.zenit.common.channel.ChannelLink;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.websocket.WebSocketSession;
import be.elevenways.zenit.server.peer.RelayedChannels;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;

/**
 * Streams one server's own live readings to an administrator over {@link HohenheimChannels#SERVER_STATS}, the shape
 * {@link InstanceStatsHandler} streams an app's in, from the same hub.
 *
 * AIDEV-NOTE: a server's figures are an administrator's alone (the gate of its kept figures, UsageReads.READ_SERVER),
 * so admission is the administrator permission, asked at the open and at every revalidation; a linked server's page
 * opens the link by the server's key among every server's, and that server streams its own kernel (RelayedChannels).
 */
public final class ServerStatsHandler implements ChannelHandler<Object, Object> {

    private final @NonNull ChannelLink<Object, Object> link;

    private InstanceStats.@Nullable Subscription subscription;

    public ServerStatsHandler(@NonNull ChannelLink<Object, Object> link) {
        this.link = link;
    }

    /** Install the factory; called at the MODULES boot stage beside the app's. */
    public static void init() {
        RelayedChannels.serve(HohenheimChannels.SERVER_STATS, HostModel.class, server -> server.get(HostModel.ID),
            ServerStatsHandler::new);
    }

    @Override
    public void onOpen(@Nullable Object openData) {
        Integer serverId = RawValues.parsedInt(openData);
        if (serverId == null || !InstanceViewLinks.isOperator(this.link)) {
            throw new DomainRefusal(ZenitRefusalReason.PERMISSION_DENIED, "Not permitted");
        }
        try {
            // Inside onOpen the link is OPENING: what it submits is queued until the client hears the open, the
            // hub's replay included (InstanceStatsHandler's note).
            this.subscription = InstanceStats.subscribeServer(serverId, InstanceStats.Viewer.ofFrames(frame -> {
                if (!this.link.isClosed()) {
                    this.link.submit(frame);
                }
            }));
        } catch (IOException noStream) {
            Blast.log("STATS: no live readings for server", serverId, "-", noStream.getMessage());
            throw new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "No live readings: "
                + noStream.getMessage());
        }
    }

    @Override
    public boolean revalidate(@NonNull WebSocketSession session) {
        return InstanceViewLinks.isOperator(this.link);
    }

    @Override
    public void onClose() {
        InstanceStats.Subscription subscription = this.subscription;
        this.subscription = null;
        if (subscription != null) {
            subscription.close();
        }
    }
}
