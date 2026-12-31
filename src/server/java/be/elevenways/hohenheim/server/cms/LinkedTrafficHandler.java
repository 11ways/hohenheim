package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.server.cluster.TrafficAsks;
import be.elevenways.hohenheim.traffic.ActivityAsk;
import be.elevenways.hohenheim.traffic.map.LinkedTraffic;
import be.elevenways.zenit.auth.server.ShareLink;
import be.elevenways.zenit.common.channel.ChannelLink;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Principal;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.UUID;

/**
 * Admits a world map to the traffic of the linked servers by the rule of the live traffic itself, and has it hear those
 * its viewer is shown: a TV link those its maker is shown at that moment, never an address.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class LinkedTrafficHandler extends TrafficActivityHandler<LinkedTraffic> {

    private TrafficAsks.@Nullable Viewer viewer;
    private boolean closed;

    LinkedTrafficHandler(@NonNull ChannelLink<Object, LinkedTraffic> link) {
        super(link);
    }

    @Override
    void hears(@NonNull ActivityAsk heard, @Nullable ShareLink tv) {
        if (heard.kind() != ActivityAsk.Kind.EVERY) {
            throw new DomainRefusal(ZenitRefusalReason.PERMISSION_DENIED, "Not permitted");
        }
        UUID maker = tv == null ? null : tv.createdBy();
        TrafficAsks.Viewer open = TrafficAsks.listen(() -> tv == null ? this.reader()
            : TrafficTvLinkLevel.makerNow(maker), tv == null, this.link::submit);
        synchronized (this) {
            this.viewer = open;
            if (!this.closed) {
                return;
            }
        }
        // The link closed while it was opening: nobody looks.
        open.close();
    }

    private @Nullable AccessContext reader() {
        Principal principal = this.link.getPrincipal();
        return principal == null ? null : AccessContext.detached(principal);
    }

    @Override
    public void onClose() {
        TrafficAsks.Viewer open;
        synchronized (this) {
            this.closed = true;
            open = this.viewer;
        }
        if (open != null) {
            open.close();
        }
    }
}
