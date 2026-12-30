package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.protoblast.common.net.IpRangeSet;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.sftp.server.SshOfferedKey;
import be.elevenways.zenit.sftp.server.SshPeer;
import be.elevenways.zenit.sftp.server.SshProgram;
import be.elevenways.zenit.sftp.server.SshRefusal;
import be.elevenways.zenit.sftp.server.SshRequest;
import be.elevenways.zenit.sftp.server.SshService;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.util.Objects;
import java.util.Set;

/**
 * The trap as an SSH service: any name may try, a guessed password lets a guesser into the pretend server, a key is
 * noted and never accepted.
 *
 * AIDEV-NOTE: a decoy for our own servers. Nothing in this package starts a program, opens a connection or runs
 * anything it is given; SshTrapJourneyTest reads every class of it for that, and the unit it runs in forbids both.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class TrapService implements SshService {

    /** The longest name a try may have; a longer one is refused and noted cut. */
    private static final int NAME_LENGTH = 32;
    private static final int PASSWORD_KEPT = 1024;

    private final TrapVisitors visitors;
    private final TrapSpool spool;
    private final TrapLimits limits;
    private final IpRangeSet own;
    private final JobRunner clock;

    TrapService(@NonNull TrapVisitors visitors, @NonNull TrapSpool spool, @NonNull TrapLimits limits,
                @NonNull IpRangeSet own, @NonNull JobRunner clock) {
        this.visitors = visitors;
        this.spool = spool;
        this.limits = limits;
        this.own = own;
        this.clock = clock;
    }

    @Override
    public boolean claims(@NonNull String loginName) {
        return true;
    }

    /** Ours have no business here: nobody of ours lands in it by mistake, and none of ours is reported. */
    @Override
    public boolean admits(@NonNull String address) {
        byte[] literal = IpRanges.parseLiteral(address);
        return literal != null && !this.own.contains(literal);
    }

    private @Nullable TrapSession session(@NonNull SshPeer peer) {
        TrapSession session = peer.attached(TrapSession.class);
        String address = peer.address();
        if (session == null && address != null) {
            session = new TrapSession(peer, address, this.spool, this.limits);
            peer.attach(session);
        }
        return session;
    }

    @Override
    public boolean password(@NonNull SshPeer peer, @NonNull String loginName, @NonNull String password) {
        TrapSession session = this.session(peer);
        String address = peer.address();
        if (session == null || address == null) {
            return false;
        }
        boolean lets = isName(loginName) && password.length() <= PASSWORD_KEPT
            && this.visitors.lets(address, loginName, password);
        try {
            session.record(new TrapEvent.Password(TrapSession.word(loginName),
                TrapSession.cut(password, PASSWORD_KEPT), lets));
        } catch (IOException notKept) {
            return false;
        }
        session.name(loginName);
        return lets;
    }

    private static boolean isName(@NonNull String name) {
        if (name.isEmpty() || name.length() > NAME_LENGTH) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    /** Notes the key; it never signs anybody in. */
    @Override
    public boolean key(@NonNull SshPeer peer, @NonNull String loginName, @NonNull SshOfferedKey key) {
        TrapSession session = this.session(peer);
        if (session != null) {
            try {
                session.record(new TrapEvent.Key(TrapSession.word(loginName), key.type(), key.fingerprint(),
                    TrapSession.cut(key.line(), 8192)));
            } catch (IOException notKept) {
                // Its connection ends already.
                return false;
            }
        }
        return false;
    }

    @Override
    public boolean signedIn(@NonNull SshPeer peer) {
        TrapSession session = this.session(peer);
        String address = peer.address();
        if (session == null || address == null) {
            return false;
        }
        boolean entered = false;
        try {
            TrapEvent.Limit limit = this.visitors.enter(address);
            if (limit != null) {
                session.record(new TrapEvent.TurnedAway(limit));
                return false;
            }
            entered = true;
            session.record(new TrapEvent.SignedIn(session.name(),
                TrapSession.word(Objects.requireNonNullElse(peer.clientVersion(), ""))));
        } catch (IOException notKept) {
            if (entered) {
                this.visitors.left(address);
            }
            return false;
        }
        this.clock.schedule(() -> session.end(TrapEvent.End.TIME), this.limits.sessionLasts().toMillis());
        return true;
    }

    @Override
    public @NonNull Set<String> subsystems() {
        return Set.of("sftp");
    }

    @Override
    public @Nullable SshProgram open(@NonNull SshPeer peer, @NonNull SshRequest request) {
        TrapSession session = this.session(peer);
        return session == null ? null : session.answer(request);
    }

    @Override
    public void refused(@NonNull SshPeer peer, @NonNull SshRefusal refusal) {
        TrapSession session = this.session(peer);
        if (session == null) {
            return;
        }
        try {
            session.count();
            session.wanted(switch (refusal.kind()) {
                case CONNECT -> TrapEvent.Want.CONNECT;
                case LISTEN -> TrapEvent.Want.LISTEN;
                case TUNNEL -> TrapEvent.Want.TUNNEL;
                case AGENT -> TrapEvent.Want.AGENT;
                case X11 -> TrapEvent.Want.X11;
            }, refusal.target());
        } catch (SessionOver over) {
            session.end(over.why());
        } catch (IOException notKept) {
            // Its connection ends already.
            return;
        }
    }

    @Override
    public void closed(@NonNull SshPeer peer) {
        TrapSession session = peer.attached(TrapSession.class);
        String address = peer.address();
        if (session != null && address != null) {
            this.visitors.left(address);
            session.closed();
        }
    }
}
