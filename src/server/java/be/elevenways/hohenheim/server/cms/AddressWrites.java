package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.CertCoverage;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.mcp.ToolArgumentWord;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.tls.CertificateOrderBudget;
import be.elevenways.hohenheim.server.tls.OrderPreCheck;
import be.elevenways.hohenheim.server.tls.RenewalFailure;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.resource.RowWriteCall;
import be.elevenways.zenit.cms.common.resource.RowWriter;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.EnumField;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordCodes;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A site's address created or changed by its settings as an assistant names them, through the address panel
 * resource's own create and save, so the route claims, the quarantine, the passthrough refusals and the tenant freeze
 * decide as they do for the panel's form.
 *
 * AIDEV-NOTE: the entries are the address form's own fields (DomainParts.adminFormSpec), the site and the pinned
 * certificate taken by their codes. Someone who is no administrator writes through the /manage twin, whose form takes
 * fewer fields: one it does not take is refused there, and TenantWrites freezes the rest on every writer anyway.
 *
 * AIDEV-NOTE: {@link #HTTPS}, the "Put online" wizard's certificate choice with its default, is an entry of the
 * operator's create form alone, so the tool and the panel take it through the same create ({@link #created}): the
 * certificate is ordered through the wizard's own orderer (PutOnlineHandlers.certificate) once the address is
 * committed, because the order reaches Let's Encrypt; a refused order is no refusal of the create. Certificates are
 * installation administration (CertificateOperationHandlers.adminRefusal), so the /manage twin orders none, as the
 * wizard gives a person who is no administrator no address at all. What happened is read back from the address and
 * its certificates ({@link #httpsSaid}), never carried from the create.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public final class AddressWrites {

    /** The argument naming the site a hostname belongs to, by the board's word for a site (FO137). */
    public static final String SITE = ToolArgumentWord.ADDRESS.word();

    /** The argument pinning the certificate an address serves. */
    public static final String CERTIFICATE = "certificate";

    /**
     * A new address's certificate: ordered now, or not yet; labelled as the order it places ("Get a certificate"), so it
     * never reads as the certificate picker beside it, with the wizard's words for its two choices and its default.
     */
    public static final EnumField HTTPS = EnumField.builder(PutOnline.HTTPS.getName())
        .label(CertificateOperations.REQUEST_FOR_DOMAIN.label())
        .help(HohenheimMicrocopy.HELP.of("address_https_order"))
        .value(HttpsChoice.AUTOMATIC.token(), HttpsChoice.AUTOMATIC.token(), HttpsChoice.AUTOMATIC.label())
        .value(HttpsChoice.LATER.token(), HttpsChoice.LATER.token(), HttpsChoice.LATER.label())
        .defaultValue(String.valueOf(PutOnline.HTTPS.getDefaultValue()))
        .keepsAValue()
        .visibleIn(EditView.CREATE)
        .build();

    /** Who reads what HTTPS gives a new address: how its certificate is named and who orders one. */
    public enum HttpsReader {

        /** An administrator's assistant: the certificate by its code, one ordered with certificate_order. */
        ASSISTANT,

        /** An administrator on the panel: the certificate by its name, one ordered from the address's row. */
        OPERATOR,

        /**
         * Anyone else, on the panel or through an assistant: no certificate named, one ordered by an administrator
         * unless the address is a subdomain of a domain whose subdomains they manage.
         */
        DELEGATED
    }

    /** What HTTPS gives an address now. */
    private enum Https { PASSTHROUGH, PATTERN, WORKS, WAITING, UNSERVED, EXCLUDED, NONE }

    /** The address's own settings, as its form names them. */
    private static final List<Field<?, ?>> SETTINGS = List.of(SiteDomainModel.HOSTNAME, SiteDomainModel.MATCH_TYPE,
        SiteDomainModel.PATH, SiteDomainModel.STRIP_PATH, SiteDomainModel.LISTEN_ON, SiteDomainModel.FORCE_SSL,
        SiteDomainModel.HSTS_ENABLED, SiteDomainModel.HSTS_SUBDOMAINS, SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT,
        SiteDomainModel.CUSTOM_HEADERS, SiteDomainModel.RESPONSE_HEADERS);

    private static final PanelRecordWrites WRITES = PanelRecordWrites.of("address", SiteDomainModel.MODEL_ID,
            CertificateOperations.DOMAIN, SiteDomainModel.ID, HohenheimSlugs.DOMAINS)
        .link(SITE, HohenheimMicrocopy.HELP.of("address_site"), SiteDomainModel.SITE_ID, SiteModel.MODEL_ID, true)
        .settings(SETTINGS)
        .link(CERTIFICATE, HohenheimMicrocopy.HELP.of("address_certificate"), SiteDomainModel.CERTIFICATE_ID,
            CertificateModel.MODEL_ID, false)
        .createOnly(List.of(HTTPS))
        // The order reaches Let's Encrypt once the address is committed, outside any transaction.
        .createsOutsideTransaction()
        .build();

    /** Adds an address to a site. */
    public static final Operation<Void, OperationInput.Values, Integer> CREATE = WRITES.create();

    /** Changes what the call sends of an address; every other setting stays as it is. */
    public static final Operation<Row, OperationInput.Values, String> CHANGE = WRITES.change();

    /** Removes an address from its site through the panel's own delete. */
    public static final Operation<Row, Void, Integer> DELETE = PanelRecordWrites.deletion("address",
        CertificateOperations.DOMAIN, HohenheimSlugs.DOMAINS);

    private AddressWrites() {
    }

    /** Installs the handlers; idempotent through the class initializer. */
    public static void init() {
    }

    /**
     * The operator's create of an address: the framework's own create without {@link #HTTPS}, no column of the
     * address, then the certificate ordered as chosen, else as the wizard's default, once the create is committed.
     */
    static @NonNull Object created(@NonNull RowWriteCall call, @NonNull RowWriter framework) {
        Map<String, Object> staged = new LinkedHashMap<>(call.values());
        Object chosen = staged.remove(HTTPS.getName());
        Object key = Objects.requireNonNull(framework.write(new RowWriteCall(call.verb(), null, staged,
            call.access())), "the create answers its key");
        orderOnceCommitted(Integer.parseInt(String.valueOf(key)), chosen, call.access());
        return key;
    }

    /**
     * Orders a new address's certificate as chosen, else as the wizard's default, once the write that made it is
     * committed: THE way every new address of the operator's Domains list gets its certificate by itself.
     *
     * AIDEV-TODO: the panel form's create runs as the framework's transactional mutation command, so the order runs
     * after that command, its writes acts of their own beside the create (a bare "changed" line, S5.6); a project's
     * address add runs its order in its act (an outside-transaction command). The same shape for this create needs
     * zenit-cms to run a row-lane create as an outside-transaction command: owning the envelope runs it bare, with no
     * command and no Undo at all.
     *
     * @param chosen the HTTPS choice's token, null for the default
     */
    public static void orderOnceCommitted(int addressId, @Nullable Object chosen, @NonNull AccessContext caller) {
        Models.get(SiteDomainModel.class).getResolvedDatasource()
            .afterCommit(() -> order(addressId, chosen, caller));
    }

    /**
     * Orders the address's certificate as chosen, else as the wizard's default, through the wizard's own orderer, now;
     * an address no certificate is ordered for (a pattern, one excluded from Let's Encrypt, one on a TLS passthrough
     * site) orders none, and neither does a caller who may not order it ({@link CertificateOperationHandlers
     * #mayOrderFor}: an administrator, and who manages the subdomains of its domain).
     *
     * AIDEV-NOTE: called inside an act that runs outside a transaction (CmsCommands.EXTERNAL, a project's address add)
     * the order's writes are that act's changes; ordered after a commit they are acts of their own, a bare "changed"
     * line among them (S5.6).
     *
     * @param chosen the HTTPS choice's token, null for the default; a caller who is no administrator has it ordered or not
     *               yet, whatever else it names
     */
    static void order(int addressId, @Nullable Object chosen, @NonNull AccessContext caller) {
        Row address = Models.get(SiteDomainModel.class).findById(addressId);
        if (address == null || !CertificateOperationHandlers.mayOrderFor(address, caller)
                || !CertificateOperationHandlers.certifiable(address)) return;
        HttpsChoice choice = HttpsChoice.ofToken(String.valueOf(chosen != null ? chosen : HTTPS.getDefaultValue()));
        if (choice != HttpsChoice.LATER && CertificateOperationHandlers.adminRefusal(caller) != null) {
            choice = HttpsChoice.AUTOMATIC;
        }
        PutOnlineHandlers.certificate(String.valueOf((Object) address.get(SiteDomainModel.HOSTNAME)),
            new PutOnline.HttpsAnswer(choice, null, null, null), caller);
    }

    /**
     * What HTTPS gives a new address, as an assistant's answer says it: to an administrator by the certificate's code
     * and the call that orders one, to anyone else without naming one, with that call when they may order it.
     *
     * @param code the address's code, which the call ordering a certificate names
     */
    public static @NonNull Microcopy httpsSaid(@NonNull Row address, @NonNull String code,
                                               @NonNull AccessContext access) {
        return httpsSaid(address, HohenheimAccess.isAdmin(access) ? HttpsReader.ASSISTANT : HttpsReader.DELEGATED,
            code, access);
    }

    /**
     * What the answer of a create that made the address says of its HTTPS: what HTTPS gives it now ({@link #httpsSaid},
     * the address by its code) and, to a caller whose create placed its order, what is left of the hour.
     */
    public static @NonNull List<Microcopy> httpsAnswered(@NonNull Row address, @NonNull AccessContext access) {
        String key = String.valueOf((Object) address.get(SiteDomainModel.ID));
        Microcopy said = httpsSaid(address, Objects.requireNonNullElse(RecordCodes.code(SiteDomainModel.MODEL_ID,
            key, access), key), access);
        return CertificateOperationHandlers.mayOrderFor(address, access)
            ? List.of(said, CertificateOrderBudget.standing(access))
            : List.of(said);
    }

    /** @return the toast of an address the panel's create form added: its name, then what HTTPS gives it */
    static @NonNull Microcopy added(@NonNull Row address, @NonNull HttpsReader reader,
                                    @NonNull AccessContext access) {
        return HohenheimMicrocopy.HOHENHEIM.of("address_added")
            .withArg("address", String.valueOf((Object) address.get(SiteDomainModel.HOSTNAME)))
            .withArg("https", httpsSaid(address, reader, null, access));
    }

    /**
     * What HTTPS gives the address now, in plain words: working, waiting to be issued, not served, or none yet and
     * why, with the way to order one; read from the address and its certificates as they stand.
     *
     * @param code   the address's code, for an assistant's call
     * @param access the reader: whose codes an assistant is shown, and whose orders of the hour may be spent
     */
    private static @NonNull Microcopy httpsSaid(@NonNull Row address, @NonNull HttpsReader reader,
                                                @Nullable String code, @NonNull AccessContext access) {
        String hostname = String.valueOf((Object) address.get(SiteDomainModel.HOSTNAME));
        boolean passthrough = SiteParts.tlsPassthrough(Models.get(SiteModel.class)
            .findById(address.get(SiteDomainModel.SITE_ID)));
        CertCoverage coverage = AppHealth.httpsOf(address, passthrough, AppHealth.workingNames());
        Row cert = coverage.hasCertificate() ? CertificateCoverage.coveringCertificate(hostname) : null;
        Https state = switch (coverage) {
            case NOT_USED -> Https.PASSTHROUGH;
            case PATTERN -> Https.PATTERN;
            case ACTIVE -> Https.WORKS;
            case PENDING -> Https.WAITING;
            // An error is a certificate the proxy does not serve, or none that works.
            case NONE, ERROR -> Boolean.TRUE.equals(address.get(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT))
                ? Https.EXCLUDED
                : cert != null && CertificateModel.STATUS_ACTIVE.equals(cert.get(CertificateModel.STATUS))
                ? Https.UNSERVED : Https.NONE;
        };
        // Who may order it is told why none was and how, as an administrator is; the certificate is named to neither.
        HttpsReader told = state == Https.NONE && reader == HttpsReader.DELEGATED
            && CertificateOperationHandlers.mayOrderFor(address, access)
            ? code == null ? HttpsReader.OPERATOR : HttpsReader.ASSISTANT : reader;
        Microcopy why = state == Https.NONE && told != HttpsReader.DELEGATED
            ? whyNone(hostname, cert, access) : null;
        // No certificate row means nothing was ordered: the reason says why none was.
        Microcopy said = said(key(told, state, why == null ? Because.NONE
            : cert == null ? Because.NOT_ORDERED : Because.FAILED));
        if (why != null) said = said.withArg("reason", why);
        Row named = reader == HttpsReader.DELEGATED ? null : cert;
        return switch (told) {
            case ASSISTANT -> said.withArg("address", Objects.requireNonNullElse(code, hostname))
                .withArg("certificate", named == null ? "" : Objects.requireNonNullElse(RecordCodes.code(
                    CertificateModel.MODEL_ID, String.valueOf((Object) named.get(CertificateModel.ID)), access),
                    name(named)));
            case OPERATOR -> said.withArg("certificate", named == null ? "" : name(named))
                .withArg("action", CertificateOperations.REQUEST_FOR_DOMAIN.label());
            case DELEGATED -> said;
        };
    }

    /** Why an address has no certificate, as far as its words go. */
    private enum Because { NONE, NOT_ORDERED, FAILED }

    /** @return the key of the sentence saying the state to the reader; a neutral sentence is shared */
    private static @NonNull String key(@NonNull HttpsReader reader, @NonNull Https state, @NonNull Because because) {
        return switch (state) {
            case PASSTHROUGH -> "mcp_address_https_passthrough";
            case WORKS -> switch (reader) {
                case ASSISTANT, OPERATOR -> "mcp_address_https_works";
                case DELEGATED -> "address_https_delegated_works";
            };
            case WAITING -> switch (reader) {
                case ASSISTANT, OPERATOR -> "mcp_address_https_waiting";
                case DELEGATED -> "address_https_delegated_waiting";
            };
            case UNSERVED -> switch (reader) {
                case ASSISTANT, OPERATOR -> "address_https_unserved";
                case DELEGATED -> "address_https_delegated_unserved";
            };
            case PATTERN -> switch (reader) {
                case ASSISTANT -> "mcp_address_https_pattern";
                case OPERATOR -> "address_https_pattern";
                case DELEGATED -> "address_https_delegated_pattern";
            };
            case EXCLUDED -> switch (reader) {
                case ASSISTANT -> "mcp_address_https_excluded";
                case OPERATOR -> "address_https_excluded";
                case DELEGATED -> "address_https_delegated_excluded";
            };
            case NONE -> switch (reader) {
                case ASSISTANT -> switch (because) {
                    case NONE -> "mcp_address_https_none";
                    case NOT_ORDERED -> "mcp_address_https_not_ordered";
                    case FAILED -> "mcp_address_https_none_because";
                };
                case OPERATOR -> switch (because) {
                    case NONE -> "address_https_none";
                    case NOT_ORDERED -> "address_https_not_ordered";
                    case FAILED -> "address_https_none_because";
                };
                case DELEGATED -> "address_https_delegated_none";
            };
        };
    }

    /** @return the certificate's name, as the panel shows it */
    private static @NonNull String name(@NonNull Row cert) {
        return String.valueOf((Object) cert.get(CertificateModel.NICE_NAME));
    }

    /**
     * Why an address without a working certificate has none, in the order a new address's own order meets the reasons
     * (CertificateOperationHandlers.order).
     *
     * AIDEV-NOTE: the answer to hostname_set names why its automatic order was not placed by reading things back as
     * they stand, never carried from the create: the pre-check is asked as for an order Hohenheim places by itself
     * (OrderPreCheck). It asks the name's nameservers, so this is said for one address (an answer, a toast), never per
     * row of a list. Without a proxy no order runs at all (proxy_unavailable comes first), so nothing is asked.
     *
     * @return Let's Encrypt off, its order refused (the certificate's stored failure), the reader's orders of the hour
     *     spent, or the pre-check's refusal; null for none of these (later was chosen and the name points here)
     */
    private static @Nullable Microcopy whyNone(@NonNull String hostname, @Nullable Row cert,
                                               @NonNull AccessContext access) {
        Microcopy off = CertificateOperationHandlers.letsEncryptUnavailable();
        if (off != null) return off;
        if (cert != null && CertificateModel.STATUS_ERROR.equals(cert.get(CertificateModel.STATUS))) {
            return RenewalFailure.sentenceFor(cert.get(CertificateModel.RENEWAL_ERROR));
        }
        Microcopy spent = CertificateOperationHandlers.orderBudgetSpent(access);
        if (spent != null) return spent;
        return ServerMain.getProxyServer() == null ? null
            : OrderPreCheck.refusal(List.of(hostname), OrderPreCheck.Placement.AUTOMATIC);
    }

    private static @NonNull Microcopy said(@NonNull String key) {
        return HohenheimMicrocopy.HOHENHEIM.of(key);
    }
}
