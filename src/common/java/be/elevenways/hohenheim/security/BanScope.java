package be.elevenways.hohenheim.security;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.common.ui.BadgeColor;
import be.elevenways.zenit.common.ui.ColorHue;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * WHICH traffic a ban refuses: THE declaring home of that vocabulary, so the stored
 * token, the enum label, the nftables set choice and the event-type mapping can never
 * be three different lists.
 *
 * AIDEV-NOTE: who is behind an address decides how wide its ban is (Jelle, 2026-12-28: "Every bit of packet from that
 * ip should be dropped"). Over what only a program does it is {@link #EVERYTHING}, wherever it was seen. Over what a
 * person could have done it stays at the place it was seen: a password forgotten at a website never closes SSH, and one
 * forgotten at SSH never closes a website (the unscoped-fail2ban-jail incident), so each of those has kernel sets of
 * its own behind rules that name ports. The scope is a FACT on the ban row, decided once at creation, and every
 * enforcement tier switches on it exhaustively.
 *
 * @author Jelle De Loecker
 * @since  0.3.0
 */
public enum BanScope {

    /**
     * Traffic to the proxy, HTTP, TLS and relayed TCP streams alike: the app-level ban cache, plus the web nftables
     * sets on the ports {@code security.nftables_ports} names.
     */
    WEB("web", "Web", "globe", ColorHue.BLUE),

    /** SSH traffic only: the ssh nftables sets, and deliberately NOT the proxy's ban cache. */
    SSH("ssh", "SSH", "terminal", ColorHue.PURPLE),

    /**
     * Every packet, to this server and to what stands behind it: the nftables sets whose rules name no port, and the
     * proxy's ban cache.
     */
    EVERYTHING("everything", "Everything", "ban", ColorHue.RED);

    /**
     * What a server reports of an address it banned from its SSH over what only a program does.
     *
     * AIDEV-NOTE: a type of its own beside core's {@link SecurityEventTypes#ATTACKER_BANNED}, never that one with a
     * detail: a Hohenheim that does not know the difference bans the address of THAT one from every site.
     */
    public static final String SSH_ATTACKER_BANNED = "ssh.attacker_banned";

    /**
     * What a server reports of one connection to its own SSH that failed to sign in under a name that exists, however
     * many lines sshd wrote of it.
     */
    public static final String SSH_SERVER_LOGIN_FAILED = "ssh.server_login_failed";

    /** What a server reports of one connection to its own SSH or its SFTP that asked for a user name nobody has. */
    public static final String SSH_UNKNOWN_NAME = "ssh.unknown_name";

    /**
     * What a server reports of one connection to its own SSH that tried a password, for a name that exists, while it
     * asks for one and accepts none (SshPasswords).
     */
    public static final String SSH_PASSWORD_TRIED = "ssh.password_tried";

    /** @return whether an event type is one failed login that is counted, not scored */
    public static boolean isLoginTry(@Nullable String eventType) {
        return SSH_SERVER_LOGIN_FAILED.equals(eventType) || SSH_UNKNOWN_NAME.equals(eventType)
            || SSH_PASSWORD_TRIED.equals(eventType);
    }

    /**
     * The event types whose crossing means the actor was attacking SSH, derived from core's
     * own constants rather than re-spelled here.
     */
    private static final Set<String> SSH_EVENT_TYPES = Set.of(
        SecurityEventTypes.SSH_INVALID_USER,
        SecurityEventTypes.SSH_PASSWORD_FAILED,
        SecurityEventTypes.SSH_PUBLICKEY_FAILED,
        SecurityEventTypes.SSH_PREAUTH_ABORT,
        SecurityEventTypes.SSH_MAX_ATTEMPTS,
        SecurityEventTypes.SSH_PROTOCOL_ABUSE,
        SSH_SERVER_LOGIN_FAILED,
        SSH_UNKNOWN_NAME,
        SSH_PASSWORD_TRIED,
        SSH_ATTACKER_BANNED);

    /** What a server reports of an address it banned over what only a program does, by where that was seen. */
    private static final List<String> VERDICT_TYPES = List.of(SecurityEventTypes.ATTACKER_BANNED, SSH_ATTACKER_BANNED);

    private final String token;
    private final String displayName;
    private final String icon;
    private final BadgeColor color;

    BanScope(String token, String displayName, String icon, BadgeColor color) {
        this.token = token;
        this.displayName = displayName;
        this.icon = icon;
        this.color = color;
    }

    /** The stored column value. */
    public @NonNull String token() {
        return this.token;
    }

    /** The English display name the stored field declares beside its label. */
    public @NonNull String displayName() {
        return this.displayName;
    }

    /** The badge icon name. */
    public @NonNull String icon() {
        return this.icon;
    }

    /** The badge color. */
    public @NonNull BadgeColor color() {
        return this.color;
    }

    /** The localized label an operator reads. */
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.BAN_SCOPE.of(this.token);
    }

    /** @return whether a ban of this scope refuses everything one of the other refuses */
    public boolean covers(@NonNull BanScope other) {
        return this == EVERYTHING || this == other;
    }

    /** @return whether some traffic is refused by a ban of either scope */
    public boolean overlaps(@NonNull BanScope other) {
        return this.covers(other) || other.covers(this);
    }

    /** @return the event types whose verdicts a lift of a ban in this scope takes back */
    public @NonNull List<String> verdictTypes() {
        return switch (this) {
            case WEB, SSH -> List.of(verdictTypeAt(this));
            case EVERYTHING -> VERDICT_TYPES;
        };
    }

    /**
     * @param eventType what earned the ban
     * @return the event type the ban is told to the other servers with, by where it was earned
     */
    public static @NonNull String verdictTypeOver(@Nullable String eventType) {
        return verdictTypeAt(forEventType(eventType));
    }

    private static @NonNull String verdictTypeAt(@NonNull BanScope place) {
        return place == SSH ? SSH_ATTACKER_BANNED : SecurityEventTypes.ATTACKER_BANNED;
    }

    /** @return where another server's verdict was earned, null for one this build does not know: it bans nowhere */
    public static @Nullable BanScope ofVerdict(@NonNull String eventType) {
        return VERDICT_TYPES.contains(eventType) ? forEventType(eventType) : null;
    }

    /** Every token, in declaration order, for surfaces that enumerate the vocabulary. */
    public static @NonNull List<String> tokens() {
        List<String> tokens = new ArrayList<>();
        for (BanScope scope : values()) {
            tokens.add(scope.token);
        }
        return List.copyOf(tokens);
    }

    /**
     * The scope of a stored token.
     *
     * @return the scope, or null when the token is neither absent nor one this build knows --
     *         enforcement then programs the row NOWHERE and says so, because there is no
     *         safe superset to guess (a null/blank token is a pre-scope row and is WEB)
     */
    public static @Nullable BanScope fromToken(@Nullable String token) {
        if (token == null || token.isBlank()) {
            return WEB;
        }
        return StoredEnum.fromStored(values(), scope -> scope.token, token.trim(), "ban scope", "a ban");
    }

    /**
     * Where an event of this type is seen: the scope of an automatic ban over it that a person may have earned.
     *
     * AIDEV-NOTE: the CROSSING event decides, and one actor doing both hostname scanning
     * and SSH brute force therefore lands in whichever scope its threshold-crossing event
     * came from. That is deliberate: the scorer keeps ONE score per actor (the whole point
     * of weighted scoring across signals), and splitting it per scope would make each half
     * take twice as long to trip.
     *
     * @return SSH for the sshd family, WEB for everything else including a null type
     */
    public static @NonNull BanScope forEventType(@Nullable String eventType) {
        return eventType != null && SSH_EVENT_TYPES.contains(eventType) ? SSH : WEB;
    }
}
