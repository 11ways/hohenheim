package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimActivityAction;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimRefusalReason;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.auth.SubdomainAuthority;
import be.elevenways.hohenheim.server.dns.InternalDnsTxtPublisher;
import be.elevenways.hohenheim.server.proxy.ProxyServer;
import be.elevenways.hohenheim.server.tls.RenewalFailure;
import be.elevenways.hohenheim.server.tls.AcmeService;
import be.elevenways.hohenheim.server.tls.CertificateAuthority;
import be.elevenways.hohenheim.server.tls.CommandDnsTxtPublisher;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.tls.CertificateOrderBudget;
import be.elevenways.hohenheim.server.tls.OrderPreCheck;
import be.elevenways.hohenheim.server.tls.SigningRequest;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.coerce.PrimitiveCoercion;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.validation.validator.Email;
import be.elevenways.zenit.common.validation.ValidationContext;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.History;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.common.orm.query.KeyedRows;
import be.elevenways.zenit.server.operation.Applicability;
import be.elevenways.zenit.server.operation.Authorizer;
import be.elevenways.zenit.server.operation.OperationHandlers;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * The certificate operations' handlers: every Let's Encrypt order the admin places goes through {@link #order}, every
 * order from a requester's own signing request through {@link #orderFromSigningRequest} and
 * {@link #reorderFromSigningRequest}.
 *
 * AIDEV-NOTE: the order of checks is the old request handler's, kept on purpose: input first (email, names, the
 * wildcard rule), then whether Let's Encrypt may be used, then operational state (hosted DNS, hook, proxy), then the
 * reach pre-check, and only then the CA. Who may obtain which name is CertificateAuthority's decision inside
 * AcmeService, never this class's; the operator-only gate here is the admin surface's.
 */
public final class CertificateOperationHandlers {

    static {
        OperationHandlers.attach(CertificateOperations.REQUEST).authorize(admin())
            .availability((none, access) -> letsEncryptUnavailable())
            .handle(call -> order(require(call.input()), call.subjectAccess(), null, OrderPreCheck.Placement.ASKED));
        OperationHandlers.attach(CertificateOperations.REQUEST_FOR_DOMAIN)
            .authorize((domain, order, access) -> orderRefusal(domain, order == null ? null : order.hostnames(), access))
            .applies(Applicability.batch((domains, access, source) -> certifiable(domains)))
            .availability((domain, access) -> letsEncryptUnavailable())
            .patchBase((domain, access) -> CertificateOperations.prefilledOrder(Objects.requireNonNull(domain)))
            .handle(call -> {
                CertificateOperations.Order order = require(call.input());
                refuseAdministratorsChoices(order, call.subjectAccess());
                return order(order, call.subjectAccess(), null, OrderPreCheck.Placement.ASKED);
            });
        OperationHandlers.attach(CertificateOperations.REQUEST_FOR_SUBDOMAIN)
            // Whose name and whose address it is reads the domains and the grants, so it is judged once over the page.
            .applies(Applicability.batch((domains, access, source) -> subdomainsToOrder(domains, access)))
            .availability((domain, access) -> letsEncryptUnavailable())
            .handle(call -> order(new CertificateOperations.Order(
                    List.of(String.valueOf((Object) call.subject().get(SiteDomainModel.HOSTNAME))), null, null,
                    CertificateModel.CHALLENGE_HTTP, null), call.subjectAccess(), null,
                OrderPreCheck.Placement.ASKED));
        OperationHandlers.attach(CertificateOperations.REISSUE).authorize(admin())
            // A requester-held certificate re-orders only from a new signing request of its requester's.
            .applies(cert -> CertificateModel.PROVIDER_LETSENCRYPT.equals(cert.get(CertificateModel.PROVIDER))
                && CertificateModel.keyHeldHere(cert))
            .availability((cert, access) -> letsEncryptUnavailable())
            .patchBase((cert, access) -> CertificateOperations.reorderOf(Objects.requireNonNull(cert)))
            .handle(call -> order(require(call.input()), call.subjectAccess(), call.subject(),
                OrderPreCheck.Placement.ASKED));
        OperationHandlers.attach(CertificateOperations.CONTINUE_DNS).authorize(admin())
            .applies(cert -> {
                ProxyServer proxy = ServerMain.getProxyServer();
                return proxy != null && proxy.getAcmeService()
                        .manualDnsRequestFor(cert.get(CertificateModel.ID)) != null;
            })
            .handle(call -> finishManual(call.subject(), call.subjectAccess()));
        OperationHandlers.attach(CertificateOperations.RENEW).authorize(admin())
            .applies(cert -> CertificateModel.PROVIDER_LETSENCRYPT.equals(cert.get(CertificateModel.PROVIDER)))
            .availability((cert, access) -> letsEncryptUnavailable())
            .handle(call -> renewNow(call.subject(), call.subjectAccess()));
        OperationHandlers.attach(CertificateOperations.SIGN).handle(call -> {
            OperationInput.Values input = Objects.requireNonNull(call.input(), "a signing request is the input");
            return KindSettingsWrites.speaking(() -> orderFromSigningRequest(
                (String) input.get(CertificateOperations.SIGNING_REQUEST),
                PrimitiveCoercion.toTrimmedTextList(input.get(CertificateOperations.DOMAINS)),
                (String) input.get(CertificateOperations.NICE_NAME),
                Objects.requireNonNull(call.access(), "an order has its requester")).certificateId(), renamed());
        });
        OperationHandlers.attach(CertificateOperations.RESIGN).handle(call -> {
            OperationInput.Values input = Objects.requireNonNull(call.input(), "a signing request is the input");
            return KindSettingsWrites.speaking(() -> {
                reorderFromSigningRequest(call.subject(), (String) input.get(CertificateOperations.SIGNING_REQUEST),
                    PrimitiveCoercion.toTrimmedTextList(input.get(CertificateOperations.DOMAINS)),
                    Objects.requireNonNull(call.access(), "an order has its requester"));
                return call.subject().get(CertificateModel.ID);
            }, renamed());
        });
    }

    private CertificateOperationHandlers() {
    }

    /** @return a signing-request order's refusals named by the operation's input, never by the API's csr */
    private static @NonNull Map<String, String> renamed() {
        return Map.of(SIGNING_REQUEST_FIELD, CertificateOperations.SIGNING_REQUEST.getName());
    }

    static void init() {
    }

    /** @return the reason no order may be placed now, or null */
    static @Nullable Microcopy letsEncryptUnavailable() {
        return HohenheimSettings.isOn(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED)
            ? null : HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("letsencrypt_disabled");
    }

    /** @return why the caller may place no order now and when the next is possible ({@link #order}), or null */
    static @Nullable Microcopy orderBudgetSpent(@NonNull AccessContext access) {
        return CertificateOrderBudget.spent(access);
    }

    /** Refuses at once, taking nothing, when the caller's orders are spent ({@link #order}). */
    private static void refuseSpentBudget(@NonNull AccessContext access) {
        if (CertificateOrderBudget.spent(access) != null) spendBudget(access);
    }

    /**
     * Spends one of the caller's orders of the hour, right before the CA is asked, through THE spend
     * ({@link CertificateAuthority.Requester#spendOrder}) the orders placed through AcmeService take too.
     *
     * @throws DomainRefusal {@link ZenitRefusalReason#RATE_LIMITED} when they are spent
     */
    private static void spendBudget(@NonNull AccessContext access) {
        CertificateAuthority.Requester.of(access).spendOrder();
    }

    /**
     * A hostname a certificate can be ordered for: one exact name on a site this proxy terminates TLS for. The sites of
     * a page of hostnames are read once for the page.
     *
     * @return one verdict per domain, in domain order
     */
    private static @NonNull List<Boolean> certifiable(@NonNull List<? extends Row> domains) {
        Map<Integer, List<Row>> sites = KeyedRows.byAsked(Models.get(SiteModel.class).find(), SiteModel.ID,
            domains.stream().filter(CertificateOperationHandlers::exactAndIncluded)
                .map(domain -> domain.get(SiteDomainModel.SITE_ID)).filter(Objects::nonNull).toList());
        List<Boolean> verdicts = new ArrayList<>(domains.size());
        for (Row domain : domains) {
            Integer siteId = domain.get(SiteDomainModel.SITE_ID);
            List<Row> site = siteId == null ? List.of() : sites.getOrDefault(siteId, List.of());
            verdicts.add(exactAndIncluded(domain) && !site.isEmpty()
                && !SiteModel.UPSTREAM_TLS_PASSTHROUGH.equals(site.get(0).get(SiteModel.UPSTREAM_KIND)));
        }
        return verdicts;
    }

    /** @return whether a certificate can be ordered for this one address, the request-for-address action's rule */
    static boolean certifiable(@NonNull Row domain) {
        return certifiable(List.of(domain)).get(0);
    }

    private static boolean exactAndIncluded(@NonNull Row domain) {
        return SiteDomainModel.MATCH_EXACT.equals(domain.get(SiteDomainModel.MATCH_TYPE))
            && !Boolean.TRUE.equals(domain.get(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT));
    }

    /**
     * @return per address whether a certificate can be ordered for it by who manages it and the subdomains of its domain
     */
    private static @NonNull List<Boolean> subdomainsToOrder(@NonNull List<? extends Row> domains,
                                                            @Nullable AccessContext access) {
        Set<String> theirs = access == null ? Set.of() : SubdomainAuthority.subdomainsAmong(access, domains.stream()
            .map(domain -> domain.get(SiteDomainModel.HOSTNAME)).filter(Objects::nonNull).toList());
        if (theirs.isEmpty()) {
            return domains.stream().map(domain -> false).toList();
        }
        List<Boolean> certifiable = certifiable(domains);
        List<Boolean> verdicts = new ArrayList<>(domains.size());
        for (int at = 0; at < domains.size(); at++) {
            Row domain = domains.get(at);
            verdicts.add(certifiable.get(at) && theirs.contains(domain.get(SiteDomainModel.HOSTNAME))
                && HohenheimAccess.reachesRecord(access, SiteModel.MODEL_ID, domain.get(SiteDomainModel.SITE_ID),
                    HohenheimCapabilities.MANAGE));
        }
        return verdicts;
    }

    /**
     * Whether the caller orders the address's certificate: an administrator any, and who manages an address and the
     * subdomains of its domain that one ("Manage subdomains").
     */
    static boolean mayOrderFor(@NonNull Row domain, @NonNull AccessContext access) {
        return orderRefusal(domain, null, access) == null;
    }

    /** @param names the names asked for, null for the address's own */
    private static @Nullable DomainRefusal orderRefusal(@Nullable Row domain, @Nullable List<String> names,
                                                        @NonNull AccessContext access) {
        DomainRefusal refusal = adminRefusal(access);
        if (refusal == null || domain == null) {
            return refusal;
        }
        Integer siteId = domain.get(SiteDomainModel.SITE_ID);
        List<String> asked = names == null ? List.of(String.valueOf((Object) domain.get(SiteDomainModel.HOSTNAME)))
            : names;
        return siteId != null && HohenheimAccess.canManageSite(access, siteId)
            && SubdomainAuthority.subdomainsAmong(access, asked).containsAll(asked) ? null : refusal;
    }

    /** Refuses what only an administrator chooses: another Let's Encrypt account, and records published by hand. */
    private static void refuseAdministratorsChoices(CertificateOperations.@NonNull Order order,
                                                    @NonNull AccessContext access) {
        boolean byHand = CertificateModel.CHALLENGE_DNS.equals(order.challenge())
            && !CertificateModel.DNS_PUBLISHER_INTERNAL.equals(order.publisher());
        if (adminRefusal(access) != null && (byHand || !trimmed(order.email()).isEmpty())) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("administrators_choices"));
        }
    }

    /**
     * Places one order, new or written back into {@code reissue}, spending one of the caller's orders.
     *
     * AIDEV-NOTE: the order budget (CertificateOrderBudget) of every order with a key held here: the certificate
     * list's and an address row's request, a re-issue, the "Put online" wizard and an address's own create all come
     * here, so they
     * share one budget, and a create that orders nothing spends nothing. A spent budget refuses at once, before the
     * input is judged; the order is SPENT by AcmeService only once every check has passed and the CA is about to be
     * asked ({@link CertificateAuthority.Requester#spendOrder}), so an order refused here (its email, its names, Let's
     * Encrypt switched off, a zone not hosted) or a replay costs nothing: the budget guards the CA's quota, not the
     * form (an assistant learning a tool's arguments spent a migration's whole hour on refusals, 2026-11-28).
     * Renewals and a manual DNS order's finish spend the same budget the same way ({@link #renewNow},
     * {@link #finishManual}), and so do the signing-request orders and their HTTP API routes, whose route limit
     * (hh_certificate_order) only bounds how often they are asked.
     *
     * @param placement who places it: a person's order, or Hohenheim's own for a new address ({@link OrderPreCheck})
     * @return the certificate row the order wrote
     * @throws Violations a refusal the input form shows, the typed values kept
     * @throws DomainRefusal {@link ZenitRefusalReason#RATE_LIMITED} when the caller's orders of the hour are spent
     */
    static int order(CertificateOperations.@NonNull Order order, @NonNull AccessContext access,
                     @Nullable Row reissue, OrderPreCheck.@NonNull Placement placement) {
        try {
            return orderChecked(order, access, reissue, placement);
        } catch (Violations refused) {
            // A person's refused order says what is left of the hour's orders, as a placed one does (the tool's
            // description promises it; rehearsal R17B N1): the count standing now, after whatever the refused call
            // spent asking the CA.
            if (placement == OrderPreCheck.Placement.ASKED) {
                refused.addAll(Violations.ofForm(CertificateOrderBudget.standing(access)));
            }
            throw refused;
        }
    }

    private static int orderChecked(CertificateOperations.@NonNull Order order, @NonNull AccessContext access,
                                    @Nullable Row reissue, OrderPreCheck.@NonNull Placement placement) {
        refuseSpentBudget(access);
        String email = trimmed(order.email());
        if (!Email.instance().validate(email, ValidationContext.of("email")).isValid()) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("invalid_email").withArg("email", email));
        }
        List<String> hostnames = order.hostnames();
        if (hostnames.isEmpty()) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("domain_required"));
        }
        String niceName = order.niceName() == null || order.niceName().isBlank() ? hostnames.get(0) : order.niceName();
        boolean dns = CertificateModel.CHALLENGE_DNS.equals(order.challenge());
        String publisher = dns ? (order.publisher() == null ? CertificateModel.DNS_PUBLISHER_MANUAL : order.publisher())
            : null;
        if (!dns && hostnames.stream().anyMatch(name -> AcmeService.wildcardSanBase(name) != null)) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("wildcard_requires_dns"));
        }
        List<String> invalid = AcmeService.invalidHostnames(hostnames, dns);
        if (!invalid.isEmpty()) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("invalid_hostnames")
                .withArg("hostnames", String.join(", ", invalid)));
        }
        Microcopy unavailable = letsEncryptUnavailable();
        if (unavailable != null) {
            throw refused(unavailable);
        }
        if (reissue != null && CertificateModel.DNS_PUBLISHER_MANUAL.equals(publisher)) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("reissue_manual_unsupported"));
        }
        if (reissue != null && !CertificateModel.keyHeldHere(reissue)) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("reissue_requester_key"));
        }
        if (CertificateModel.DNS_PUBLISHER_INTERNAL.equals(publisher)) {
            refuseUnhostedZones(hostnames);
        } else if (CertificateModel.DNS_PUBLISHER_COMMAND.equals(publisher) && !CommandDnsTxtPublisher.isConfigured()) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("hook_not_configured"));
        }
        ProxyServer proxy = ServerMain.getProxyServer();
        if (proxy == null) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("proxy_unavailable"));
        }
        if (!dns) {
            refuseUnreachable(hostnames, placement);
        }

        var requester = CertificateAuthority.Requester.of(access);
        AcmeService acme = proxy.getAcmeService();
        try {
            if (CertificateModel.DNS_PUBLISHER_MANUAL.equals(publisher)) {
                // The order waits for its TXT records: the certificate page shows them with "Verify DNS and finish".
                return acme.prepareManualDnsCertificate(hostnames, niceName, email.isEmpty() ? null : email, requester)
                    .certificateId();
            }
            if (reissue != null) {
                int certId = reissue.get(CertificateModel.ID);
                String previous = String.valueOf((Object) reissue.get(CertificateModel.DOMAIN_NAMES_TEXT));
                AcmeService.ReissueResult outcome = acme.reissueCertificate(reissue, hostnames,
                    email.isEmpty() ? null : email, order.challenge(), publisher, requester);
                if (!outcome.issued()) {
                    throw refused(RenewalFailure.sentenceFor(outcome.failureReason()));
                }
                // The names are the point of the entry; no key material is ever logged.
                History.event(Models.get(CertificateModel.class), certId, Change.fact(HohenheimActivityAction.REISSUED,
                    Map.of(HohenheimActivityAction.HOSTNAMES_KEY, List.copyOf(hostnames),
                        HohenheimActivityAction.PREVIOUS_KEY, previous)));
                return certId;
            }
            AcmeService.RequestOutcome outcome = acme.requestCertificate(hostnames, niceName,
                email.isEmpty() ? null : email, order.challenge(), publisher, requester);
            Integer certId = outcome.certificateId();
            if (!outcome.issued() || certId == null) {
                Row failed = Models.get(CertificateModel.class).findById(certId);
                throw refused(RenewalFailure.sentenceFor(failed != null
                        ? failed.get(CertificateModel.RENEWAL_ERROR) : null));
            }
            History.event(Models.get(CertificateModel.class), certId, Change.fact(HohenheimActivityAction.REQUESTED));
            return certId;
        } catch (CertificateAuthority.Refused refusal) {
            throw refused(refusal.sentence());
        } catch (Violations violations) {
            throw violations;
        } catch (Exception failure) {
            Blast.log("ACME: order for", String.join(", ", hostnames), "failed:", failure.getMessage());
            throw refused(RenewalFailure.sentenceFor(failure.getMessage()));
        }
    }

    /**
     * Renews a certificate now, exactly as the renewal sweep would; a failure is stored as the sweep stores one and
     * refused in its plain words.
     */
    private static int renewNow(@NonNull Row cert, @NonNull AccessContext access) {
        ProxyServer proxy = ServerMain.getProxyServer();
        if (proxy == null) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("proxy_unavailable"));
        }
        spendBudget(access);
        int certId = cert.get(CertificateModel.ID);
        if (!proxy.getAcmeService().renewCertificate(cert, Models.get(CertificateModel.class))) {
            Row failed = Models.get(CertificateModel.class).findById(certId);
            throw refused(RenewalFailure.sentenceFor(failed != null
                ? failed.get(CertificateModel.RENEWAL_ERROR) : null));
        }
        return certId;
    }

    /** Finishes a manual DNS-01 order whose records the operator says are published. */
    private static int finishManual(@NonNull Row cert, @NonNull AccessContext access) {
        ProxyServer proxy = ServerMain.getProxyServer();
        AcmeService.ManualDnsRequest pending = proxy == null ? null
            : proxy.getAcmeService().manualDnsRequestFor(cert.get(CertificateModel.ID));
        if (pending == null) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("manual_expired"));
        }
        spendBudget(access);
        int certId = proxy.getAcmeService().completeManualDnsCertificate(pending.token());
        if (certId < 0) {
            Row failed = Models.get(CertificateModel.class).findById(cert.get(CertificateModel.ID));
            throw refused(RenewalFailure.sentenceFor(failed != null
                ? failed.get(CertificateModel.RENEWAL_ERROR) : null));
        }
        History.event(Models.get(CertificateModel.class), certId, Change.fact(HohenheimActivityAction.REQUESTED,
            Map.of(HohenheimActivityAction.MANUAL_KEY, true)));
        return certId;
    }

    /**
     * Orders a certificate from a requester's own signing request: the requester keeps the key, Hohenheim stores the
     * request and the chain and renews from the same request. The challenge is chosen for the caller
     * ({@link #automaticChallenge}).
     *
     * AIDEV-NOTE: the names are authorized FIRST, before this lane says anything else about them (their syntax, their
     * zone, where they resolve, the request's own names), so a caller that does not answer for a name learns only the
     * one neutral refusal. AcmeService decides again where every lane reaches the CA; this early answer only moves the
     * refusal in front of the checks that would otherwise tell.
     *
     * @param signingRequestPem the requester's PKCS#10 in PEM, refused on the {@code csr} field when it does not read
     * @return the row the order wrote, issued or failed (a failed row renews like every other: the sweep retries it),
     *         or the requester's existing certificate this request replays, unchanged
     * @throws Violations a refusal before any row was written
     * @throws DomainRefusal {@link HohenheimRefusalReason#CERTIFICATE_NAMES_HELD} when the requester holds a
     *                       certificate for exactly these names from another key: that one is rotated instead
     */
    public static AcmeService.@NonNull RequestOutcome orderFromSigningRequest(@Nullable String signingRequestPem,
                                                                            @NonNull List<String> hostnames,
                                                                            @Nullable String niceName,
                                                                            @NonNull AccessContext access) {
        var requester = CertificateAuthority.Requester.of(access);
        Prepared prepared = prepare(signingRequestPem, hostnames, requester);
        String name = niceName == null || niceName.isBlank() ? hostnames.get(0) : niceName.trim();
        AcmeService.RequestOutcome outcome;
        try {
            outcome = prepared.acme().requestFromSigningRequest(prepared.request(), hostnames, name,
                prepared.challenge().type(), prepared.challenge().publisher(), requester);
        } catch (CertificateAuthority.Refused refusal) {
            throw refused(refusal.sentence());
        }
        Integer certId = outcome.certificateId();
        if (certId == null) {
            throw refused(RenewalFailure.sentenceFor(null));
        }
        if (outcome.issued()) {
            History.event(Models.get(CertificateModel.class), certId, Change.fact(HohenheimActivityAction.REQUESTED));
        }
        return outcome;
    }

    /**
     * Re-orders a requester-held certificate from a NEW signing request onto the same row: the one way its key
     * changes. The row is touched only when the new certificate is issued.
     *
     * @param hostnames the names to order; empty re-orders the names the certificate covers now
     * @throws Violations a refusal; the certificate is unchanged
     * @throws DomainRefusal {@link HohenheimRefusalReason#CERTIFICATE_NAMES_HELD} when the requester holds another
     *                       certificate for exactly these names; the certificate is unchanged
     */
    public static void reorderFromSigningRequest(@NonNull Row cert, @Nullable String signingRequestPem,
                                                 @NonNull List<String> hostnames, @NonNull AccessContext access) {
        if (!CertificateModel.keyHeldByRequester(cert)) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("signing_request_key_held_here"));
        }
        List<String> names = hostnames.isEmpty() ? CertificateCoverage.namesOf(cert) : hostnames;
        var requester = CertificateAuthority.Requester.of(access);
        Prepared prepared = prepare(signingRequestPem, names, requester);
        int certId = cert.get(CertificateModel.ID);
        String previous = String.valueOf((Object) cert.get(CertificateModel.DOMAIN_NAMES_TEXT));
        AcmeService.ReissueResult outcome;
        try {
            outcome = prepared.acme().reissueFromSigningRequest(cert, prepared.request(), names,
                prepared.challenge().type(), prepared.challenge().publisher(), requester);
        } catch (CertificateAuthority.Refused refusal) {
            throw refused(refusal.sentence());
        }
        if (!outcome.issued()) {
            throw refused(RenewalFailure.sentenceFor(outcome.failureReason()));
        }
        History.event(Models.get(CertificateModel.class), certId, Change.fact(HohenheimActivityAction.REISSUED,
            Map.of(HohenheimActivityAction.HOSTNAMES_KEY, List.copyOf(names),
                HohenheimActivityAction.PREVIOUS_KEY, previous)));
    }

    /** A signing-request order's checked inputs: the judged request, the chosen challenge and the service to order on. */
    private record Prepared(@NonNull SigningRequest request, @NonNull Challenge challenge, @NonNull AcmeService acme) {}

    /** The checks a signing-request order passes before the CA, in {@link #orderFromSigningRequest}'s order. */
    private static @NonNull Prepared prepare(@Nullable String signingRequestPem, @NonNull List<String> hostnames,
                                             CertificateAuthority.@NonNull Requester requester) {
        if (hostnames.isEmpty()) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("domain_required"));
        }
        try {
            CertificateAuthority.authorize(requester, hostnames);
        } catch (CertificateAuthority.Refused refusal) {
            throw refused(refusal.sentence());
        }
        Microcopy unavailable = letsEncryptUnavailable();
        if (unavailable != null) {
            throw refused(unavailable);
        }
        ProxyServer proxy = ServerMain.getProxyServer();
        if (proxy == null) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("proxy_unavailable"));
        }
        Challenge challenge = automaticChallenge(hostnames);
        boolean dns = CertificateModel.CHALLENGE_DNS.equals(challenge.type());
        if (!dns && hostnames.stream().anyMatch(name -> AcmeService.wildcardSanBase(name) != null)) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("wildcard_requires_dns"));
        }
        List<String> invalid = AcmeService.invalidHostnames(hostnames, dns);
        if (!invalid.isEmpty()) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("invalid_hostnames")
                .withArg("hostnames", String.join(", ", invalid)));
        }
        SigningRequest request;
        try {
            request = SigningRequest.read(signingRequestPem, hostnames);
        } catch (SigningRequest.Refused refusal) {
            throw Violations.ofField(SIGNING_REQUEST_FIELD, null, refusal.sentence());
        }
        if (!dns) {
            refuseUnreachable(hostnames, OrderPreCheck.Placement.ASKED);
        }
        return new Prepared(request, challenge, proxy.getAcmeService());
    }

    /** The request field a signing-request order reads its PEM from, and names in a refusal of it. */
    public static final String SIGNING_REQUEST_FIELD = "csr";

    /** A challenge and, for DNS-01, its publisher. */
    record Challenge(@NonNull String type, @Nullable String publisher) {}

    /**
     * THE challenge of an order nobody chose one for: DNS-01 through the internal publisher when it may publish into
     * the zone of every name, a zone of this server's own needing this server's DNS server running, else HTTP-01.
     *
     * AIDEV-NOTE: DNS-01 first because it needs no route: a name served by a stream only (a mail host's MX name) has
     * no HTTPS site, and while the proxy answers an HTTP-01 challenge for ANY Host before routing (SiteDispatcher), that
     * still needs the name to resolve to this proxy's port 80. A zone hosted here needs neither, and neither does a
     * zone a server this one is linked with is the primary of (LinkedZones): that server writes and serves the record.
     */
    static @NonNull Challenge automaticChallenge(@NonNull List<String> hostnames) {
        ZoneReach reach = zoneReach(hostnames);
        if (reach.refusal() == null && (!reach.fromHere() || dnsServerRunning())) {
            return new Challenge(CertificateModel.CHALLENGE_DNS, CertificateModel.DNS_PUBLISHER_INTERNAL);
        }
        return new Challenge(CertificateModel.CHALLENGE_HTTP, null);
    }

    /**
     * Why this server cannot order a certificate for the names by itself: Let's Encrypt is off, or the automatic
     * challenge is no DNS-01 into zones this server or a server it is linked with answers as their primary, so the
     * names would have to reach it.
     *
     * @return the reason in words, null when it can
     */
    public static @Nullable Microcopy whyNotByItself(@NonNull List<String> hostnames) {
        Microcopy unavailable = letsEncryptUnavailable();
        if (unavailable != null) {
            return unavailable;
        }
        ZoneReach reach = zoneReach(hostnames);
        if (reach.refusal() != null) {
            return reach.refusal();
        }
        return reach.fromHere() && !dnsServerRunning()
            ? HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("dns_server_disabled") : null;
    }

    /**
     * Places Hohenheim's own order for the names ({@link #whyNotByItself}) through {@link #order}, on the automatic
     * challenge, spending the caller's orders as every order does.
     *
     * @return the issued certificate's id
     * @throws Violations the order's refusal or failure, in words
     * @throws DomainRefusal {@link ZenitRefusalReason#RATE_LIMITED} when the caller's orders of the hour are spent
     */
    public static int orderByItself(@NonNull List<String> hostnames, @NonNull AccessContext access) {
        Challenge challenge = automaticChallenge(hostnames);
        return order(new CertificateOperations.Order(hostnames, null, null, challenge.type(), challenge.publisher()),
            access, null, OrderPreCheck.Placement.AUTOMATIC);
    }

    /**
     * Where the internal publisher may write each name's challenge record.
     *
     * @param refusal  why it cannot for the first name it cannot, in words naming every name refused alike; null when
     *                 it can for all
     * @param fromHere whether a name's record is written from this server (its own zone, or a replica's primary over
     *                 the peer channel), which needs this server's DNS server running
     */
    private record ZoneReach(@Nullable Microcopy refusal, boolean fromHere) {
    }

    /**
     * AIDEV-NOTE: a name of a zone no server here holds asks the linked servers over the network (LinkedZones), once
     * per name: an order names a handful.
     */
    private static @NonNull ZoneReach zoneReach(@NonNull List<String> hostnames) {
        InternalDnsTxtPublisher internal = new InternalDnsTxtPublisher();
        InternalDnsTxtPublisher.Refusal first = null;
        List<String> refused = new ArrayList<>();
        boolean fromHere = false;
        for (String hostname : hostnames) {
            String wildcardBase = AcmeService.wildcardSanBase(hostname);
            String base = wildcardBase != null ? wildcardBase : hostname;
            String challenge = "_acme-challenge." + base;
            InternalDnsTxtPublisher.Refusal refusal = internal.refusalFor(challenge);
            if (refusal == null) {
                fromHere |= internal.writtenFromHere(challenge);
                continue;
            }
            if (first == null) {
                first = refusal;
            }
            if (first.key().equals(refusal.key())) {
                refused.add(base);
            }
        }
        if (first == null) {
            return new ZoneReach(null, fromHere);
        }
        Microcopy words = HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of(first.key())
            .withArg("hostnames", String.join(", ", refused));
        return new ZoneReach(first.peer() == null ? words : words.withArg("peer", first.peer()), fromHere);
    }

    /** @return whether this server's own DNS server runs: hosted DNS-01 publishing needs it, whatever zones it holds */
    public static boolean dnsServerRunning() {
        var dnsServer = ServerMain.getDnsServer();
        return dnsServer != null && dnsServer.isRunning();
    }

    /**
     * Hosted DNS publishes only into zones this server or a server it is linked with is the primary of; one of its own
     * needs its DNS server running.
     */
    private static void refuseUnhostedZones(@NonNull List<String> hostnames) {
        ZoneReach reach = zoneReach(hostnames);
        // Without a running DNS server here, the server says so first unless a linked server takes every name: what
        // it said before linked servers took challenges.
        if (!dnsServerRunning() && (reach.refusal() != null || reach.fromHere())) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("dns_server_disabled"));
        }
        if (reach.refusal() != null) {
            throw refused(reach.refusal());
        }
    }

    /**
     * HTTP-01 needs each name to reach this proxy: refuse before an order a name the pre-check ({@link OrderPreCheck})
     * does not let through. Nothing is spent: the order budget is spent only once the CA is asked.
     *
     * AIDEV-NOTE: the name's OWN nameservers are asked (HostnameReach.atSource), never the host's caching resolver:
     * on Feeny (2026-12-02) a name both nameservers already answered with Feeny's address was refused for the old one
     * its resolver kept for the record's TTL.
     */
    private static void refuseUnreachable(@NonNull List<String> hostnames,
                                          OrderPreCheck.@NonNull Placement placement) {
        Microcopy unreachable = OrderPreCheck.refusal(hostnames, placement);
        if (unreachable != null) {
            throw refused(unreachable);
        }
    }

    private static CertificateOperations.@NonNull Order require(CertificateOperations.@Nullable Order order) {
        if (order == null) {
            throw refused(HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("domain_required"));
        }
        return order;
    }

    private static @NonNull Violations refused(@NonNull Microcopy message) {
        return Violations.ofForm(message);
    }

    private static <S, I> @NonNull Authorizer<S, I> admin() {
        return (subject, input, access) -> adminRefusal(access);
    }

    /**
     * What every certificate operation refuses a caller who is no installation admin, whatever it names: what a route
     * asks before it looks a subject up, so a refused caller is told the same for a known and an unknown one.
     *
     * @return the refusal, or null for an admin
     */
    public static @Nullable DomainRefusal adminRefusal(@NonNull AccessContext access) {
        return HohenheimAccess.isAdmin(access) ? null
            : new DomainRefusal(ZenitRefusalReason.FORBIDDEN, "certificates are installation administration");
    }
}
