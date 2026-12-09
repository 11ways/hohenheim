package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.host.ServerGlassView;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.FormEntry;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One kind of what a server's own screen shows (its console, a picture of Hohenheim, an outside address, nothing):
 * a member of THE vocabulary {@link ScreenShowsKinds} holds by token, each saying how it is chosen, said and drawn.
 *
 * AIDEV-NOTE: an interface, not an enum: Hohenheim's pictures are pages it makes without a sign-in (Traffic, the
 * screen of an app today), and each further one (the dashboard, an app's console) joins as a member of its own once
 * it has such a page. Its stored spelling is {@code <token>} or {@code <token>:<value>} ({@link ServerScreens}).
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface ScreenShows {

    /** What the server's privileged helper is asked to do for it: its arm's own three words. */
    enum Helper {

        /** The unit stops: the kernel's console shows, and takes the keyboard. */
        CONSOLE,

        /** One kiosk browser full screen opens the screen's page (or an outside address it names). */
        PAGE,

        /** The compositor holds the display with every output switched off. */
        NOTHING;

        /** @return the word the helper's screen-show arm takes and its screen read prints */
        public @NonNull String word() {
            return this.name().toLowerCase(Locale.ROOT);
        }
    }

    /** @return its stored token, the word a tool gives for it where it takes no value */
    @NonNull String token();

    /** @return what the helper is asked to do while it is chosen */
    @NonNull Helper helper();

    /** @return its line in the choice: "Its console", "Traffic, live" */
    @NonNull Microcopy label();

    /** @return the quiet words beside it in the choice */
    @NonNull Microcopy lead();

    /** @return the entries of its own the choice's form takes beside the choice itself, shown while it is chosen */
    default @NonNull List<FormEntry> entries() {
        return List.of();
    }

    /**
     * @return the value its entries name for the chosen screen, null where it takes none
     * @throws Violations naming its entry when they name nothing it shows
     */
    default @Nullable String valueFrom(OperationInput.@NonNull Values values, @NonNull AccessContext caller) {
        return null;
    }

    /**
     * @return what a tool's text names of this kind (its value, or "" for none), null when the text names no choice
     *         of this kind
     */
    @Nullable String takes(@NonNull String text, @NonNull AccessContext caller);

    /** @return what it shows, in words: "its console", "Traffic of every site", "status.example.org" */
    @NonNull Microcopy words(@NonNull String server, @Nullable String value);

    /**
     * What the screen's page draws for it now, never a value of the database's past: what is drawn (a key the page
     * compares with what it drew) and the outside address the browser opens itself instead, if any. A kind that shows
     * no page draws its token alone, which no page is opened for.
     *
     * @param asked the server's last ask of an outside address
     */
    default @NonNull Drawn drawn(@NonNull Row server, @Nullable String value, ServerScreens.@NonNull Asked asked) {
        return new Drawn(this.token(), null);
    }

    /**
     * @return whether what it draws says the machine's own address on its local network, which the minute's keep of the
     *         local networks then reads where no fresh read holds it (LocalNetworks#keep)
     */
    default boolean readsLocalNetwork() {
        return false;
    }

    /**
     * @param holder the screen link's holder, the page's reader
     * @param token  the screen link's token, the credential the page's own re-reads present
     * @return the template that draws it and its variables
     * @throws IllegalStateException for a kind that shows no page ({@link #helper} other than PAGE)
     */
    default @NonNull Picture picture(@NonNull Row server, @Nullable String value, @NonNull Drawn drawn,
                                     @NonNull AccessContext holder, @NonNull String token) {
        throw new IllegalStateException(this.token() + " shows no page");
    }

    /**
     * What the open page redraws in place as the reads it shows change, without drawing itself again: the server
     * itself, its figures and apps (board FO163). A picture that is drawn whole answers null.
     *
     * @param reader the page's reader, whose words it is in
     */
    default @Nullable ServerGlassView inPlace(@NonNull Row server, @Nullable String value,
                                              @NonNull AccessContext reader) {
        return null;
    }

    /**
     * What the page draws.
     *
     * @param key   what is drawn, as the page and its live state compare it
     * @param opens the outside address the browser opens itself instead of the page, null for none
     */
    record Drawn(@NonNull String key, @Nullable String opens) {
    }

    /** The template that draws a picture, and its variables beside the page's own. */
    record Picture(@NonNull Identifier template, @NonNull Map<String, Object> vars) {
    }
}
