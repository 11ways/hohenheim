package be.elevenways.hohenheim.server.tls;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.CertificateHandOverModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.HostnameAuthority;
import be.elevenways.hohenheim.server.cms.HohenheimPanel;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.Principal;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.security.StoredPrincipalResolver;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * THE answer to "may this caller obtain a certificate for these names".
 *
 * AIDEV-NOTE: {@code requiresPermission(hohenheim.admin.access)} on the request endpoint
 * checked nothing about the REQUEST -- it is a control that looks like authorization while
 * the hostname list stayed free-form, so an admin could mint a certificate for a hostname
 * this installation does not serve at all, and any future delegation would have made that a
 * cross-tenant hole on day one. Two independent halves answer here, and both are decided
 * from stored state, never from the submitted form:
 *
 * SERVING -- every requested name must be COVERED by a domain row of a site that still
 * exists (a soft-deleted site owns nothing, exactly as its grants do not survive its
 * delete). This half binds EVERYONE, admins included; there is no legitimate reason to hold
 * a certificate for a name this installation cannot serve.
 * The one other way an installation serves a name: an administrator handed a certificate for it to an app
 * ({@link CertificateHandOverModel}), which answers the name itself on its own ports. Such a name is served for an
 * administrator (and the unattended and stored-administrator lanes that renew it) alone: a person managing sites
 * learns only the neutral refusal for it, and the order's challenge records are attributed to the hand-over.
 *
 * AUTHORITY -- the caller must hold {@link HohenheimCapabilities#MANAGE} on the site of every
 * row that DECIDES the name ({@link HostnameAuthority.Snapshot#deciding}: the most specific
 * covering tier, exactly as routing resolves it, so an operator's catch-all wildcard never
 * outvotes a tenant's own exact row), with the installation-wide admin permission as the
 * bypass. Within that tier it is all of them, not one: a name two rows of equal specificity
 * claim is a name two owners both answer for.
 *
 * Coverage is {@link HostnamePatterns#covers}, never string equality and never
 * {@code intersect}: a tenant serving {@code a.example.com} asking for
 * {@code *.example.com} holds an intersecting claim and no covering one, and issuing on the
 * intersection would hand it every sibling host under the parent.
 *
 * @author Jelle De Loecker
 */
public final class CertificateAuthority {

    private CertificateAuthority() {
    }

    /** Why a request was refused; the identity a caller reports, never a parsed message. */
    public enum Refusal {

        /** No live domain row covers the name -- this installation does not serve it. Told to admins only. */
        NOT_SERVED,

        /** A covering row belongs to a site the caller may not manage. Told to admins only. */
        NOT_MANAGED,

        /** A covering row the caller answers for opted out of Let's Encrypt. */
        EXCLUDED,

        /**
         * The ONE answer a caller without the admin permission gets for a name that is not served, served by a site it
         * may not manage, or opted out by a row it does not answer for: the existence of a name is never told.
         */
        UNAVAILABLE
    }

    /**
     * A refused certificate request.
     *
     * AIDEV-NOTE: the distinct refusal identities are an existence oracle for hostnames configured on this
     * installation, so only an admin (and unattended system work) is told them. Every other caller -- an API key of a
     * tenant, a stored tenant requester at renewal -- is refused {@link Refusal#UNAVAILABLE} in
     * {@link HostnameAuthority#HOSTNAME_UNAVAILABLE}'s neutral words, the same answer whether the name is unknown,
     * foreign or opted out by somebody else, so probing names through an order enumerates nothing.
     */
    public static final class Refused extends RuntimeException {

        /** {@link #Refused}'s message shape, read back by {@link #storedIn}. */
        private static final Pattern STORED = Pattern.compile("Certificate request refused \\((\\w+)\\) for (\\S+)");

        private final Refusal refusal;
        private final String hostname;

        Refused(@NonNull Refusal refusal, @NonNull String hostname) {
            super("Certificate request refused (" + refusal + ") for " + hostname);
            this.refusal = refusal;
            this.hostname = hostname;
        }

        public @NonNull Refusal refusal() {
            return this.refusal;
        }

        /** @return the requested name that was refused, canonicalized */
        public @NonNull String hostname() {
            return this.hostname;
        }

        /** @return the refusal in the caller's words: the refused hostname named to an admin, nothing told otherwise */
        public @NonNull Microcopy sentence() {
            return switch (this.refusal) {
                case NOT_SERVED -> named("hostname_not_served");
                case NOT_MANAGED -> named("hostname_not_managed");
                case EXCLUDED -> named("excluded_hostnames");
                case UNAVAILABLE -> HohenheimMicrocopy.VIOLATIONS.of(HostnameAuthority.HOSTNAME_UNAVAILABLE);
            };
        }

        private @NonNull Microcopy named(@NonNull String key) {
            return HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of(key).withArg("hostnames", this.hostname);
        }

        /**
         * The refusal a stored failure text carries, read back from this class's own message shape.
         *
         * @return the refusal, null when the text names none (an ACME problem, or nothing stored)
         */
        public static @Nullable Refused storedIn(@Nullable String failure) {
            Matcher found = failure == null ? null : STORED.matcher(failure);
            if (found == null || !found.find()) {
                return null;
            }
            Refusal refusal = StoredEnum.fromStored(Refusal.values(), Refusal::name, found.group(1),
                "certificate refusal", "a certificate's stored failure");
            return refusal == null ? null : new Refused(refusal, found.group(2));
        }
    }

    /**
     * The identity a certificate order acts as, in the three shapes that exist: a live
     * request (conduit-backed context), a renewal re-check (the stored requester, revived
     * as a principal) and unattended system work.
     */
    public static final class Requester {

        /**
         * Unattended work. It passes the AUTHORITY half by definition and is still bound by
         * the SERVING half, so a system order for a name nobody serves is refused too.
         */
        public static final Requester SYSTEM = new Requester(null, null, true);

        private final @Nullable AccessContext context;
        private final @Nullable Principal principal;
        private final boolean system;

        private Requester(@Nullable AccessContext context, @Nullable Principal principal,
                          boolean system) {
            this.context = context;
            this.principal = principal;
            this.system = system;
        }

        /**
         * The requester a live order acts as.
         *
         * AIDEV-NOTE: the context of declared system work ({@link AccessContext#systemIdentity}, what the operation
         * pipeline hands a handler invoked {@code asSystem(identity, null)}: system authority, its authorization
         * skipped) IS unattended work, so it is {@link #SYSTEM}. As a plain context it held no permission and no grant
         * (a purpose carries no admin permission), so every name was refused NOT_MANAGED and told as the neutral
         * UNAVAILABLE: a dev namespace's wildcard order (2026-12-01) was refused that way every time.
         */
        public static @NonNull Requester of(@NonNull AccessContext context) {
            return context.systemIdentity() != null ? SYSTEM : new Requester(context, null, false);
        }

        /**
         * The renewal lane: authority is re-derived from the stored subject, never from a
         * snapshot taken at issuance time.
         *
         * AIDEV-NOTE: an API-key request stores its OWNING user (ApiKeyPrincipal's reference is
         * the human), so a renewal re-checks the owner's authority and not the key's scope
         * narrowing. That is deliberate -- the key may be long gone while the certificate
         * is not -- but it does mean a renewal can succeed on authority a scope-narrowed
         * key could no longer request fresh.
         *
         * AIDEV-NOTE: the account is resolved through the installed {@link StoredPrincipalResolver}, as every stored
         * intent is: a deleted or disabled account resolves to nothing and is refused every name, since disabling an
         * account revokes its sessions but not its grants. The resolved principal is stored intent, never an
         * interactive session.
         *
         * @param subject the stored requester; null, a non-account subject or an account that is gone or disabled is
         *                refused every name
         */
        public static @NonNull Requester ofSubject(@Nullable PrincipalRef subject) {
            // A stored subject that is no account holds nothing here: it never falls back to SYSTEM.
            StoredPrincipalResolver resolver = Zenit.getStoredPrincipalResolver();
            Principal principal = subject != null && subject.kind().account() && resolver != null
                ? resolver.resolveStoredPrincipal(subject.id()) : null;
            return new Requester(null, principal, false);
        }

        /**
         * Spends one of a live requester's orders ({@link CertificateOrderBudget}), right before the CA is asked; a
         * renewal re-check and unattended work spend none, as nobody's request reaches the CA there.
         *
         * AIDEV-NOTE: THE spend of the order budget: every lane that orders from a live request calls it once, after
         * every check of Hohenheim's own (the names' authority, the requester-key name-set rule and its replay), so a
         * refused or replayed call costs nothing; the budget guards the CA's quota, not the form.
         * Refuses RATE_LIMITED once they are spent, saying when the next order is possible.
         */
        public void spendOrder() {
            if (this.context != null) {
                CertificateOrderBudget.spend(this.context);
            }
        }

        boolean isAdmin() {
            if (this.system) {
                return true;
            }
            if (this.context != null) {
                return HohenheimAccess.isAdmin(this.context);
            }
            return this.principal != null
                && AccessContext.detached(this.principal).hasPermission(HohenheimPanel.ACCESS);
        }

        boolean canManageSite(int siteId) {
            if (this.system) {
                return true;
            }
            if (this.context != null) {
                return HohenheimAccess.canManageSite(this.context, siteId);
            }
            return this.principal != null && HohenheimAccess.canManageSite(this.principal, siteId);
        }

        /**
         * @return the account to store as the certificate's requester, or null for system and
         *         non-account work (nothing to re-authorize against later)
         */
        public @Nullable PrincipalRef subject() {
            UUID id = this.context != null ? this.context.accountId() : null;
            if (id != null) {
                return PrincipalRef.account(id);
            }
            PrincipalRef reference = this.principal != null ? this.principal.reference() : null;
            return reference != null && reference.kind().account() ? reference : null;
        }
    }

    /**
     * The record that declares a requested name served, the one its generated challenge record is attributed to.
     *
     * @param model the declaring record's model: a site's domain row, or a certificate hand-over
     * @param id    its primary key
     */
    public record Declared(@NonNull Identifier model, int id) {
    }

    /**
     * Decide the whole hostname list, or refuse the first name that fails.
     *
     * @return every requested name (canonicalized) mapped to the record that DECLARES it
     * @throws Refused on the first name the caller may not obtain a certificate for
     */
    public static @NonNull Map<String, Declared> authorize(@NonNull Requester requester,
                                                           @NonNull List<String> hostnames) {
        // AIDEV-NOTE: the covering-rows walk lives in HostnameAuthority.Snapshot -- a tenant
        // DNS write asks the SAME question and two copies of it would be two answers. Only
        // the certificate-specific halves (LE exclusion, TLS passthrough) stay here.
        HostnameAuthority.Snapshot snapshot = HostnameAuthority.Snapshot.load();

        boolean admin = requester.isAdmin();
        Map<String, Declared> declaring = new LinkedHashMap<>();

        for (String raw : hostnames) {
            String hostname = BlastString.lower(trimmed(raw));
            List<Row> covering = snapshot.covering(hostname);

            if (covering.isEmpty()) {
                Row handedOver = admin ? Models.get(CertificateHandOverModel.class).findNamed(hostname) : null;
                if (handedOver == null) {
                    throw refused(admin, Refusal.NOT_SERVED, hostname);
                }
                declaring.put(hostname, new Declared(CertificateHandOverModel.MODEL_ID,
                    handedOver.get(CertificateHandOverModel.ID)));
                continue;
            }
            // The AUTHORITY half asks the deciding tier only -- the SAME rows a tenant DNS
            // write is judged on, so the two lanes can never disagree about a name.
            List<Row> deciding = snapshot.deciding(hostname);
            if (!admin) {
                for (Row domain : deciding) {
                    Integer siteId = domain.get(SiteDomainModel.SITE_ID);
                    if (siteId == null || !requester.canManageSite(siteId)) {
                        throw refused(false, Refusal.NOT_MANAGED, hostname);
                    }
                }
            }
            // ANY covering row opting out is enough: the flag is a declaration that this
            // hostname must not appear on a Let's Encrypt certificate, and a wildcard row
            // covering it cannot overrule the exact row that said so -- which is why this
            // half deliberately walks EVERY covering row, not just the deciding tier. A
            // TLS-passthrough site is checked beside the flag rather than through it: the
            // model hook forces the flag on WRITE, so only rows written since then carry it.
            // A non-admin is told the opt-out only for a row it answers for itself: another
            // site's covering row is no fact of its own to learn.
            for (Row domain : covering) {
                Row site = snapshot.siteOf(domain);
                if (Boolean.TRUE.equals(domain.get(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT))
                        || site != null && SiteModel.UPSTREAM_TLS_PASSTHROUGH
                            .equals(site.get(SiteModel.UPSTREAM_KIND))) {
                    Integer siteId = domain.get(SiteDomainModel.SITE_ID);
                    throw refused(admin || siteId != null && requester.canManageSite(siteId), Refusal.EXCLUDED,
                        hostname);
                }
            }
            // Attributed to the row that ROUTES the name, never to a broader wildcard that
            // happens to be listed first.
            declaring.put(hostname, new Declared(SiteDomainModel.MODEL_ID, deciding.get(0).get(SiteDomainModel.ID)));
        }

        return declaring;
    }

    /** @return the refusal as {@code told} may learn it: the precise one, or {@link Refusal#UNAVAILABLE} */
    private static @NonNull Refused refused(boolean told, @NonNull Refusal precise, @NonNull String hostname) {
        return new Refused(told ? precise : Refusal.UNAVAILABLE, hostname);
    }
}
