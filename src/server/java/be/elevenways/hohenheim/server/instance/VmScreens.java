package be.elevenways.hohenheim.server.instance;

import be.elevenways.zenit.kvm.common.ScreenProtocol;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.ControllerScope;
import be.elevenways.hohenheim.server.cms.ServerScreenPages;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.websocket.WebSocketSession;
import be.elevenways.zenit.kvm.server.ScreenAccess;
import be.elevenways.zenit.kvm.server.ScreenEndpoint;
import be.elevenways.zenit.kvm.server.ScreenOptions;
import be.elevenways.zenit.kvm.server.ScreenSession;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.function.BiPredicate;

/**
 * The screens of virtual machines on the console's screen socket: one zenit-kvm session per running VM, opened when its
 * first viewer arrives and ended when its last one leaves, fed by the VM's SPICE server.
 *
 * AIDEV-NOTE: the gate is the open-framebuffer operation's offer, which the screen mode's tab asks too: its holders
 * (CONSOLE, which MANAGE implies) see and may drive the screen, anyone else is closed 1008 at open and on the next
 * revalidation. Who drives at a given moment is the session's call: the first viewer, until it hands control over.
 * One session per VM, so a second viewer never forces a second console over the first; a viewer past
 * {@link #MAX_VIEWERS} reads that the screen is full. A new session opens the console without force: one someone else
 * holds reads HELD, and only a viewer reconnecting with {@link ScreenProtocol#TAKE_OVER_PARAM} (the "Take over"
 * button, which the gate's CONSOLE holders alone reach) ends it.
 *
 * @author Jelle De Loecker
 * @since 0.2.0
 */
public final class VmScreens {

    /** Viewers one VM's screen admits at once; each may hold up to the session's queued-bytes bound. */
    public static final int MAX_VIEWERS = 4;

    private static final ScreenOptions OPTIONS = ScreenOptions.DEFAULTS.endingWhenUnwatched()
        .withMaxViewers(MAX_VIEWERS);

    private static final Map<Integer, ScreenSession> LIVE = new HashMap<>();

    private VmScreens() {
    }

    /**
     * Puts the screens on their sockets; called once while the handlers are installed. A server's own screen watches
     * one through a socket of its own, admitted by its screen link (ServerScreenPages.watches), watching only and
     * sharing the VM's one session.
     */
    public static void install() {
        ScreenEndpoint.on(HohenheimEndpoints.VM_FRAMEBUFFER, VmScreens::subject)
            .gate((principal, screen) -> InstanceOperationHandlers.offered(InstanceOperations.OPEN_FRAMEBUFFER,
                principal, screen.instanceId()) ? ScreenAccess.CONTROL : ScreenAccess.NONE)
            .sessions(VmScreens::session)
            .install();
        ScreenEndpoint.on(HohenheimEndpoints.SCREEN_FRAMEBUFFER, VmScreens::watched)
            .gate((principal, screen) -> ServerScreenPages.watches(screen.token(), screen.instanceId())
                ? ScreenAccess.WATCH : ScreenAccess.NONE)
            .sessions(watched -> session(new Screen(watched.instanceId(), false)))
            .install();
    }

    /** Which VM's screen a server's screen link watches, and the link's token, judged again at every revalidation. */
    record Watched(int instanceId, @NonNull String token) {
    }

    /** @return the VM a screen socket's link watches, null when its token names no app it may watch */
    private static @Nullable Watched watched(@NonNull WebSocketSession socket) {
        String token = socket.getParameter(HohenheimEndpoints.SCREEN_TOKEN);
        Integer instanceId = socket.getParameter(HohenheimEndpoints.INSTANCE_ID);
        return token == null || instanceId == null ? null : new Watched(instanceId, token);
    }

    /** Which VM's screen a socket names, and whether its viewer asked to take a held console over. */
    record Screen(int instanceId, boolean takeOver) {
    }

    /** @return the socket's screen, null when it names no instance */
    private static @Nullable Screen subject(@NonNull WebSocketSession socket) {
        Integer instanceId = socket.getParameter(HohenheimEndpoints.INSTANCE_ID);
        return instanceId == null ? null
            : new Screen(instanceId, socket.getHandshake() != null
                && "1".equals(socket.getHandshake().queryParam(ScreenProtocol.TAKE_OVER_PARAM)));
    }

    /** @return the running VM's screen session, opened for its first viewer; null while the VM is not running */
    private static @Nullable ScreenSession session(@NonNull Screen screen) {
        int instanceId = screen.instanceId();
        Row instance = Models.get(InstanceModel.class).findById(instanceId);
        String status = instance == null ? null : instance.get(InstanceModel.STATUS);
        if (!InstanceModel.STATUS_RUNNING.equals(status) && !InstanceModel.STATUS_STARTING.equals(status)) {
            return null;
        }
        String serverName = HostModel.nameOf(instance.get(InstanceModel.HOST_ID));
        String handle = ControllerScope.handle(ControllerScope.KIND_INSTANCE, instanceId);
        ScreenSession opened;
        synchronized (LIVE) {
            ScreenSession live = LIVE.get(instanceId);
            if (live != null && !live.isEnded()) {
                return live;
            }
            opened = ScreenSession.open(new SpiceScreenSource(() -> VmSpice.SEAM.require().connect(serverName,
                handle, screen.takeOver())), OPTIONS);
            LIVE.put(instanceId, opened);
        }
        opened.onEnd(() -> {
            synchronized (LIVE) {
                LIVE.remove(instanceId, opened);
            }
        });
        return opened;
    }
}
