package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.HohenheimChannels;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.zenit.common.channel.ChannelHandler;
import be.elevenways.zenit.common.channel.ChannelLink;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.websocket.WebSocketSession;
import be.elevenways.zenit.server.peer.RelayedChannels;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.function.Consumer;

/**
 * Streams an app's live console over its channel ({@link HohenheimChannels#INSTANCE_CONSOLE}) to a pl-terminal, and --
 * when the workload sits behind a pseudo-terminal ({@code ConsoleKind.TTY}) -- carries the viewer's keystrokes and
 * resize frames back to it, over the driver's attach.
 *
 * A PLAIN console stays OUTPUT ONLY by design: a non-TTY container never echoes, so raw keystrokes would be invisible
 * typing -- commands ride the console operation, which also funnels stop-command observation through the hub. Which
 * of the two a viewer gets is the session's fact ({@link InstanceConsoles.Viewer#interactive()}), never a client
 * choice.
 *
 * AIDEV-NOTE: ONE console for every page: the channel is served where its app lives (RelayedChannels), so a linked
 * server's app's page on its master opens this same handler on that server, as the person the master speaks for, and
 * the frames travel through the master; nothing of the console has a second transport.
 */
public final class InstanceConsoleHandler implements ChannelHandler<Object, Object> {

    private final @NonNull ChannelLink<Object, Object> link;
    private @Nullable Integer instanceId;
    private volatile boolean active = true;
    private InstanceConsoles.@Nullable Viewer viewer;

    public InstanceConsoleHandler(@NonNull ChannelLink<Object, Object> link) {
        this.link = link;
    }

    /** Installs the channel's handler, served where its app lives; called at the MODULES boot stage. */
    public static void init() {
        RelayedChannels.serve(HohenheimChannels.INSTANCE_CONSOLE, InstanceModel.class,
            instance -> instance.get(InstanceModel.ID), InstanceConsoleHandler::new);
    }

    /**
     * @throws DomainRefusal {@code PERMISSION_DENIED} when the link's principal is not offered the console operation on
     *                       the app its open data names (an unknown app alike, so the link is no existence oracle)
     */
    @Override
    public void onOpen(@Nullable Object openData) {
        Integer id = RawValues.parsedInt(openData);
        if (id == null || !this.admitted(id)) {
            this.active = false;
            throw new DomainRefusal(ZenitRefusalReason.PERMISSION_DENIED, "Not permitted");
        }
        this.instanceId = id;
        InstanceConsoles.Viewer attached;
        try {
            attached = InstanceConsoles.attach(id);
        } catch (Violations refused) {
            this.active = false;
            throw new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, refused.getMessage());
        }
        boolean interactive = attached.interactive();
        // AIDEV-NOTE: inside onOpen the link is OPENING and what it submits is queued until the client hears the open:
        // the hub's follow replays the session ring there (already redacted), then attaches -- no gap, no double.
        Consumer<String> listener = chunk -> {
            if (this.active && !this.link.isClosed()) {
                // A pseudo-terminal already emits \r\n; a pipe's bare \n leaves the terminal cursor mid-line, and
                // ghostty wants \r\n.
                this.link.submit(interactive ? chunk : chunk.replace("\n", "\r\n"));
            }
        };
        this.viewer = attached;
        attached.follow(listener);
        Blast.log("CONSOLE: viewer connected to instance", id, interactive ? "(interactive)" : "(plain)");
    }

    /** Mid-session re-check of the admission: a failed one ends this link alone. */
    @Override
    public boolean revalidate(@NonNull WebSocketSession session) {
        Integer id = this.instanceId;
        return id != null && this.admitted(id);
    }

    /**
     * Whether the console operation is offered to this link's principal on its app: the operation's own gate,
     * applicability and authorization, so the channel admits exactly whom the console form does.
     *
     * AIDEV-NOTE: the console is a SURFACE of the operation; a capability check of its own here once let an admin type
     * raw input into a product-generated app's TTY that every placed surface refuses. Ask the operation.
     */
    private boolean admitted(int id) {
        return InstanceOperationHandlers.offered(InstanceOperations.CONSOLE_COMMAND, this.link.getPrincipal(), id);
    }

    /**
     * Keystrokes, or one resize control frame (see {@link TerminalControlFrames}) -- for an interactive console. A
     * plain console ignores inbound text: its input is the console operation, and dropping a frame here rather than
     * writing it blind keeps the "invisible typing" the class note describes impossible.
     */
    @Override
    public void onMessage(@NonNull Object message) {
        InstanceConsoles.Viewer attached = this.viewer;
        String text = message instanceof String typed ? typed : null;
        if (!this.active || attached == null || !attached.interactive() || text == null || text.isEmpty()) {
            return;
        }
        int[] size = TerminalControlFrames.resizeOf(text);
        try {
            if (size != null) {
                attached.resize(size[0], size[1]);
            } else {
                attached.write(text);
            }
        } catch (IOException refused) {
            // Never silent: a terminal that swallows input looks like breakage.
            Blast.log("CONSOLE: input to instance", this.instanceId, "refused:", refused.getMessage());
        }
    }

    @Override
    public void onClose() {
        this.active = false;
        InstanceConsoles.Viewer attached = this.viewer;
        this.viewer = null;
        if (attached != null) {
            attached.close();
            Blast.log("CONSOLE: viewer disconnected from instance", this.instanceId);
        }
    }
}
