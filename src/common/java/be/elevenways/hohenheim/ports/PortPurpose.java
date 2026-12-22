package be.elevenways.hohenheim.ports;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.util.BlastCollection;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collection;

/**
 * What a published port is for, read off the name a template gives it (the Pterodactyl allocation's role).
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
public enum PortPurpose {

    /** The port players connect to. */
    GAME,

    /** A server-list or status query port. */
    QUERY,

    /** Remote console access. */
    RCON,

    /** A voice chat port. */
    VOICE,

    /** Any name this vocabulary does not know. */
    OTHER;

    /** @return the port name a template uses for this purpose */
    public @NonNull String token() {
        return switch (this) {
            case GAME -> "game";
            case QUERY -> "query";
            case RCON -> "rcon";
            case VOICE -> "voice";
            case OTHER -> "other";
        };
    }

    /** @return the purpose a port name declares; an unknown name is {@link #OTHER}, which carries no SRV record */
    public static @NonNull PortPurpose forName(@Nullable String name) {
        PortPurpose known = BlastCollection.first(values(), purpose -> purpose.token().equals(name));
        return known != null ? known : OTHER;
    }

    /** @return the purpose in words */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.PORT_PURPOSE.of("purpose_" + this.token());
    }

    /** Whether a game address's SRV record points at this port. */
    public boolean carriesSrv() {
        return switch (this) {
            case GAME -> true;
            case QUERY, RCON, VOICE, OTHER -> false;
        };
    }

    /** Whether players' game clients connect to this port: the game itself, its server-list query, its voice. */
    public boolean reachedByPlayers() {
        return switch (this) {
            case GAME, QUERY, VOICE -> true;
            case RCON, OTHER -> false;
        };
    }

    /** @return the Connect to card's lead for ports of these purposes: the players' words only when one is theirs */
    public static @NonNull Microcopy connectLead(@NonNull Collection<PortPurpose> purposes) {
        return HohenheimMicrocopy.INSTANCE_OVERVIEW.of(purposes.stream().anyMatch(PortPurpose::reachedByPlayers)
            ? "connect_hint" : "connect_hint_clients");
    }
}
