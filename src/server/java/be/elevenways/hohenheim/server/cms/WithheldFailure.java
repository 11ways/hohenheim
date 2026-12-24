package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.panel.PanelRequest;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.refusal.StoredRefusalWords;
import be.elevenways.zenit.common.routing.RouteScope;
import be.elevenways.zenit.common.security.AccessContext;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.function.Function;

/**
 * THE rule for what a reader of the rendering panel may see of a failure reason the daemon or the
 * transport worded.
 *
 * AIDEV-NOTE: failure reasons across the instance tier (a release's failure_reason and step log, a
 * build's failure_reason, a snapshot's or backup's error) are stamped with the daemon's and
 * transport's OWN text, which names image registries, socket paths, host paths, instance ids and ssh
 * failures. The delegated panel is told THAT it failed, which is the fact a tenant can act on; the
 * operator reads the reason on /admin -- the InstanceOverview install_error shape. The question
 * is about the SURFACE (CmsSupport.isDelegatedPanel), never about the viewer, so an operator opening
 * /manage sees exactly what a tenant sees there. Off every panel (an assistant's tool) the WORK decides, as it does
 * for a live exception. Three shapes of the one rule: a stored reason read at render time (of + shown), the same read
 * off a panel (ofWork + shown) and a live exception worded at write time (operatorDetail).
 *
 * @author Jelle De Loecker
 * @since 0.1.0
 */
public final class WithheldFailure {

    private final boolean delegated;
    private final @NonNull String withheld;
    private final @NonNull Function<Microcopy, String> words;

    private WithheldFailure(boolean delegated, @NonNull String withheld, @NonNull Function<Microcopy, String> words) {
        this.delegated = delegated;
        this.withheld = withheld;
        this.words = words;
    }

    /**
     * A daemon's or transport's OWN failure text, for the operator surface only.
     *
     * AIDEV-NOTE: an exception message names image registries, socket paths, host paths and
     * peer addresses -- operator inventory. On the delegated panel this answers null and the
     * caller words a tenant-safe refusal instead (the InstanceOverview install_error rule);
     * the operator still reads the reason on /admin or in the record's stored failure reason.
     * Off the delegated panel the WORK decides (TenantWrites.actsAsOperator): declared system work
     * or an operator caller reads it; a tenant's API request, a tenant's scheduled job and work
     * with no identity at all never do -- "no request" is never the operator lane.
     *
     * @return the failure's message (its class name when it carries none), or null on /manage and
     *         for work that does not act as the operator
     */
    public static @Nullable String operatorDetail(@NonNull Throwable failure) {
        if (!showsDetail(RouteScope.currentConduit())) {
            return null;
        }
        String message = failure.getMessage();
        return message != null && !message.isBlank() ? message : failure.getClass().getSimpleName();
    }

    /** @return whether a reader on {@code conduit} reads the operator's detail: never on /manage, else as work acts */
    static boolean showsDetail(@Nullable Conduit conduit) {
        if (conduit != null && CmsSupport.isDelegatedPanel(conduit)) {
            return false;
        }
        return TenantWrites.actsAsOperator();
    }

    /** The rule for the panel this conduit is rendering. */
    static @NonNull WithheldFailure of(@NonNull Conduit conduit) {
        return of(CmsSupport.isDelegatedPanel(conduit), conduit);
    }

    /** The rule for the panel a request draws, its own or the one a live part re-reads (never the conduit's route). */
    static @NonNull WithheldFailure of(@NonNull PanelRequest request) {
        return of(HohenheimSlugs.MANAGE.equals(request.panelSlug()), request.conduit());
    }

    private static @NonNull WithheldFailure of(boolean delegated, @NonNull Conduit conduit) {
        String withheld = delegated
            ? HohenheimMicrocopy.DELEGATED.of("failure_withheld")
                .asString(conduit)
            : "";
        return new WithheldFailure(delegated, withheld, words -> words.asString(conduit));
    }

    /**
     * The rule off every panel: the work decides ({@link TenantWrites#actsAsOperator}), as {@link #operatorDetail}
     * does, so declared system work and an operator read the stored text and a tenant's key the tenant-safe sentence.
     */
    public static @NonNull WithheldFailure ofWork(@NonNull AccessContext access) {
        boolean withholds = !TenantWrites.actsAsOperator();
        return new WithheldFailure(withholds,
            withholds ? access.text(HohenheimMicrocopy.DELEGATED.of("failure_withheld")) : "", access::text);
    }

    /** @return whether this render withholds daemon-worded text */
    boolean delegated() {
        return this.delegated;
    }

    /**
     * @return the reason as this panel may show it, in its reader's words where it was stored as words: blank stays
     *         blank, a delegated reader gets the tenant-safe sentence
     */
    @NonNull String shown(@Nullable String reason) {
        if (reason == null || reason.isBlank()) {
            return "";
        }
        return this.delegated ? this.withheld : this.words.apply(HohenheimViolations.storedMessage(reason));
    }

    /**
     * @param sharedWords the failure in words that name no server, as an operation stored them
     *                    ({@code StoredRefusalWords}); null when it stored none
     * @return the reason as {@link #shown(String)} gives it, except that a withholding reader reads the shared words,
     *         in their own words, where the operation stored them
     */
    public @NonNull String shown(@Nullable String reason, @Nullable String sharedWords) {
        Microcopy shared = this.delegated ? StoredRefusalWords.read(sharedWords) : null;
        return shared != null ? this.words.apply(shared) : this.shown(reason);
    }

    /**
     * @return a failure as this panel may show it: the product's words it ended in, in this reader's language, else
     *         its stored reason as {@link #shown(String)} gives it; a delegated reader gets the tenant-safe sentence
     */
    @NonNull String shown(@Nullable Microcopy words, @Nullable String reason) {
        if (words == null) {
            return this.shown(reason);
        }
        return this.delegated ? this.withheld : this.words.apply(words);
    }

    /** @return an operator-only text (a step log) as this panel may show it, null when withheld */
    @Nullable String operatorOnly(@Nullable String text) {
        return this.delegated ? null : text;
    }
}
