package be.elevenways.hohenheim.server.devtunnel;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.DevHandleModel;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.HandlerSupport;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cms.CertificateOperations;
import be.elevenways.hohenheim.server.dns.DnsNames;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.hohenheim.server.cms.CertificateOperationHandlers;
import be.elevenways.hohenheim.server.dns.GeneratedDnsRecords;
import be.elevenways.hohenheim.server.dns.InternalDnsTxtPublisher;
import be.elevenways.hohenheim.server.game.GameDomains;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.tls.CommandDnsTxtPublisher;
import be.elevenways.hohenheim.server.upstream.kinds.DevNamespaceUpstreamKind;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.orm.RecordRef;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessChanged;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.http.HostPattern;
import be.elevenways.zenit.server.security.AccessChanges;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * THE home of personal dev namespaces: a person's handle, the dev-namespace site his projects are served under
 * ({@code <project>.<handle>.<dev.base_domain>}), the DNS rows its wildcard needs and its certificate order.
 *
 * AIDEV-NOTE: the namespace is an ordinary dev-namespace site whose MANAGE grant the person holds and whose one
 * domain row is {@code *.<handle>.<base>}, so the proxy routes it exactly as an unowned namespace (one label under the
 * wildcard) and an admin sees it in the sites list. Every refusal comes BEFORE the first write: the base must be set,
 * the handle free, and the base's zone either served here as primary (its wildcard address rows are written here,
 * because once _acme-challenge.<handle>.<base> exists a parent wildcard no longer answers below <handle>) or published
 * by the operator's DNS hook. The writes run as the system (the person may not author sites or domains), with the
 * creation owner pinned to the person; the certificate is the existing DNS-01 order, placed after the commit in the
 * background, only while Let's Encrypt is on and no certificate covers the wildcard yet.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DevNamespaces {

    /** One DNS label: what a handle and a claimed name each are. */
    private static final Pattern LABEL = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$");

    private DevNamespaces() {
    }

    /** A person's namespace as it stands: its site, its handle and the base it sits under. */
    public record Namespace(int siteId, @NonNull String handle, @NonNull String baseDomain) {

        /** @return the wildcard domain the site serves, {@code *.<handle>.<base>} */
        public @NonNull String wildcard() {
            return HostPattern.oneLabelUnder(this.handle + "." + this.baseDomain, null).text();
        }

        /** @return the public origin a project registered under {@code name} is served at */
        public @NonNull String originOf(@NonNull String name) {
            return "https://" + name + "." + this.handle + "." + this.baseDomain;
        }
    }

    /** One live name of a person's namespace: what it is called, where it is served, since when and from where. */
    public record LiveName(@NonNull String name, @NonNull String origin, @NonNull Instant since, @NonNull String from) {
    }

    /** A person's live names and the cap on them; the namespace is null while none was made. */
    public record LiveNames(@Nullable Namespace namespace, @NonNull List<LiveName> names, int cap) {
    }

    /** @return whether the text is one lowercase DNS label */
    public static boolean isLabel(@Nullable String text) {
        return text != null && LABEL.matcher(text).matches();
    }

    /** @return the configured base domain, lower case, null while unset */
    public static @Nullable String baseDomain() {
        String base = RawValues.trimmed(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Dev.BASE_DOMAIN));
        while (base.startsWith(".")) base = base.substring(1);
        while (base.endsWith(".")) base = base.substring(0, base.length() - 1);
        return base.isEmpty() ? null : base.toLowerCase(Locale.ROOT);
    }

    /** @return how many names one person's namespace may serve at once */
    public static int cap() {
        return HohenheimSettings.positiveOrDefault(HohenheimSettings.Dev.NAMES_PER_ACCOUNT);
    }

    /** @return the person's namespace as it stands now, null while none stands under the current base */
    public static @Nullable Namespace current(@NonNull UUID accountId) {
        String base = baseDomain();
        return base == null ? null : standing(handleRowOf(accountId), base);
    }

    /**
     * Makes the person's namespace when it is missing or no longer matches his handle and the base, and answers it.
     *
     * @throws DomainRefusal when the base is unset, the handle is not free, or the base's zone is neither served here
     *                       nor published by the DNS hook; nothing is written then
     */
    public static @NonNull Namespace ensure(@NonNull UUID accountId) {
        String base = requireBase();
        Row handleRow = handleRowOf(accountId);
        String handle = handleRow != null ? Objects.requireNonNull(handleRow.get(DevHandleModel.HANDLE))
            : defaultHandle(accountId);
        Namespace standing = standing(handleRow, base);
        if (standing != null) {
            return standing;
        }
        Row stored = handleRow == null ? null : siteOf(handleRow);
        if (stored != null && !Boolean.TRUE.equals(stored.get(SiteModel.ENABLED))) {
            // An administrator switched the person's namespace off: it is not made again behind his back.
            throw new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "the person's namespace is disabled",
                HohenheimMicrocopy.DEV_SESSIONS.of("dev_namespace_disabled"));
        }
        String publisher = requirePublishable(handle, base);
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.DEV_NAMESPACE,
            () -> write(accountId, handleRow, handle, base, publisher));
    }

    /**
     * Changes the person's handle, moving his namespace when one stands: its domain row, its DNS rows and its
     * certificate follow, and the tunnels served under the old handle close (the domain write asks them again).
     *
     * @throws DomainRefusal when the handle is no DNS label or is another person's, or a standing namespace cannot be
     *                       moved (no base, a zone neither served nor published); nothing is written then
     */
    public static @NonNull Microcopy changeHandle(@NonNull UUID accountId, @Nullable String requested) {
        String handle = requested == null ? "" : requested.trim().toLowerCase(Locale.ROOT);
        if (!isLabel(handle)) {
            throw new DomainRefusal(ZenitRefusalReason.BAD_REQUEST, "a dev handle is one DNS label", "handle",
                HohenheimMicrocopy.DEV_SESSIONS.of("dev_handle_not_a_label").withArg("handle", handle));
        }
        requireFree(handle, accountId);
        Row handleRow = handleRowOf(accountId);
        String base = baseDomain();
        boolean moves = handleRow != null && siteOf(handleRow) != null;
        if (moves) {
            String required = requireBase();
            String publisher = requirePublishable(handle, required);
            ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.DEV_NAMESPACE,
                () -> write(accountId, handleRow, handle, required, publisher));
        } else {
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.DEV_NAMESPACE, () -> {
                Row row = handleRow != null ? handleRow : newHandleRow(accountId);
                row.set(DevHandleModel.HANDLE, handle);
                Models.get(DevHandleModel.class).save(row);
            });
        }
        return HohenheimMicrocopy.DEV_SESSIONS.of("dev_handle_changed").withArg("handle", handle)
            .withArg("wildcard", base == null ? "" : new Namespace(0, handle, base).wildcard());
    }

    /** @return the person's live names, newest registration last, and the cap */
    public static @NonNull LiveNames liveNames(@NonNull UUID accountId) {
        String base = baseDomain();
        Row handleRow = handleRowOf(accountId);
        Namespace namespace = base == null ? null : standing(handleRow, base);
        List<LiveName> names = new ArrayList<>();
        if (namespace != null) {
            for (DevLease lease : DevLeases.forSite(namespace.siteId())) {
                names.add(new LiveName(lease.getName(), lease.getOrigin(), lease.getRegisteredAt(),
                    lease.getRemoteDescription()));
            }
        }
        return new LiveNames(namespace, names, cap());
    }

    /**
     * Lets one of the person's live names go: its tunnel is told it was released and closes, so the client stops.
     *
     * @throws DomainRefusal when the person's namespace serves no such name
     */
    public static @NonNull Microcopy release(@NonNull UUID accountId, @Nullable String name) {
        String base = baseDomain();
        Namespace namespace = base == null ? null : standing(handleRowOf(accountId), base);
        DevLease lease = namespace == null || name == null ? null : DevLeases.find(namespace.siteId(), name);
        if (lease == null) {
            throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "the person's namespace serves no such name",
                "name", HohenheimMicrocopy.DEV_SESSIONS.of("dev_name_not_live").withArg("name", String.valueOf(name)));
        }
        lease.getHandler().releasedByOwner();
        return HohenheimMicrocopy.DEV_SESSIONS.of("dev_name_released").withArg("name", lease.getName())
            .withArg("origin", lease.getOrigin());
    }

    /**
     * The person's namespace as stored, when it still matches: the handle row names a live dev-namespace site whose
     * wildcard is {@code *.<handle>.<base>}.
     *
     * @return the namespace, null when it has to be made (again)
     */
    static @Nullable Namespace standing(@Nullable Row handleRow, @NonNull String base) {
        Row site = handleRow == null ? null : siteOf(handleRow);
        if (site == null) {
            return null;
        }
        String handle = Objects.requireNonNull(handleRow.get(DevHandleModel.HANDLE));
        Namespace namespace = new Namespace(site.get(SiteModel.ID), handle, base);
        return Boolean.TRUE.equals(site.get(SiteModel.ENABLED))
            && namespace.wildcard().equals(wildcardOf(namespace.siteId())) ? namespace : null;
    }

    /** @return the person's handle row, null while he has none */
    static @Nullable Row handleRowOf(@NonNull UUID accountId) {
        return Models.get(DevHandleModel.class).find().where(DevHandleModel.ACCOUNT_ID.eq(accountId)).first();
    }

    /** @return whether the site is a person's namespace, under which only its owner's key registers */
    static boolean isPersonal(int siteId) {
        return Models.get(DevHandleModel.class).find().where(DevHandleModel.SITE_ID.eq(siteId)).count() > 0;
    }

    /**
     * The base domain changed: every tunnel a person's key registered is asked again at once, through the record its
     * connection declared it reads (its namespace site), and closes when its name is no longer served as it was.
     */
    static void baseChanged() {
        Set<RecordRef> sites = new LinkedHashSet<>();
        for (Integer siteId : DevLeases.personalSites()) {
            sites.add(AccessChanged.recordOf(SiteModel.MODEL_ID, siteId));
        }
        if (!sites.isEmpty()) {
            AccessChanges.announce(Models.get(SiteModel.class).getResolvedDatasource(),
                new AccessChanged(Set.of(), sites, false));
        }
    }

    /** @return the handle row's site while it is a live, enabled dev-namespace site; null otherwise */
    private static @Nullable Row siteOf(@NonNull Row handleRow) {
        Integer siteId = handleRow.get(DevHandleModel.SITE_ID);
        Row site = siteId == null ? null : Models.get(SiteModel.class).findById(siteId);
        return site != null && site.get(SiteModel.DELETED_AT) == null
            && DevNamespaceUpstreamKind.ID.toString().equals(site.get(SiteModel.UPSTREAM_KIND)) ? site : null;
    }

    /** @return the site's own wildcard domain row's hostname, null when it has none */
    private static @Nullable String wildcardOf(int siteId) {
        for (Row domain : Models.get(SiteDomainModel.class).findBySiteId(siteId)) {
            if (SiteDomainModel.MATCH_WILDCARD.equals(domain.get(SiteDomainModel.MATCH_TYPE))) {
                return domain.get(SiteDomainModel.HOSTNAME);
            }
        }
        return null;
    }

    private static @NonNull String requireBase() {
        String base = baseDomain();
        if (base == null) {
            throw new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "dev.base_domain is unset",
                HohenheimMicrocopy.DEV_SESSIONS.of("dev_no_base_domain"));
        }
        return base;
    }

    /**
     * The handle a person gets when he has none: his name through the slug fold.
     *
     * @throws DomainRefusal when his name folds to no label, or the label is another person's handle
     */
    private static @NonNull String defaultHandle(@NonNull UUID accountId) {
        Row user = Models.get(UserModel.class).findById(accountId);
        String name = user == null ? "" : UserModel.personName(user);
        String handle = SlugText.slugify(name);
        if (!isLabel(handle)) {
            throw new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "the account's name makes no handle",
                HohenheimMicrocopy.DEV_SESSIONS.of("dev_no_default_handle").withArg("name", name));
        }
        requireFree(handle, accountId);
        return handle;
    }

    /** @throws DomainRefusal naming the handle when another person holds it */
    private static void requireFree(@NonNull String handle, @NonNull UUID accountId) {
        Row holder = Models.get(DevHandleModel.class).find().where(DevHandleModel.HANDLE.eq(handle)).first();
        if (holder != null && !accountId.equals(holder.get(DevHandleModel.ACCOUNT_ID))) {
            throw new DomainRefusal(ZenitRefusalReason.IN_USE, "the dev handle is another person's", "handle",
                HohenheimMicrocopy.DEV_SESSIONS.of("dev_handle_taken").withArg("handle", handle));
        }
    }

    /**
     * Who publishes the namespace's DNS: this server, as primary of the base's zone while its DNS server runs (what the
     * certificate order itself demands, CertificateOperationHandlers.dnsServerRunning), else the operator's DNS hook.
     *
     * @return the certificate order's DNS-01 publisher
     * @throws DomainRefusal naming the zone and the hook when neither can
     */
    private static @NonNull String requirePublishable(@NonNull String handle, @NonNull String base) {
        if (CertificateOperationHandlers.dnsServerRunning()
                && new InternalDnsTxtPublisher().refusalFor("_acme-challenge." + handle + "." + base) == null) {
            return CertificateModel.DNS_PUBLISHER_INTERNAL;
        }
        if (CommandDnsTxtPublisher.isConfigured()) {
            return CertificateModel.DNS_PUBLISHER_COMMAND;
        }
        throw new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE,
            "the dev base's zone is neither served here nor published by the DNS hook",
            HohenheimMicrocopy.DEV_SESSIONS.of("dev_zone_not_served").withArg("zone", base));
    }

    private static @NonNull Row newHandleRow(@NonNull UUID accountId) {
        Row row = Models.get(DevHandleModel.class).createEmptyRow();
        row.set(DevHandleModel.ACCOUNT_ID, accountId);
        return row;
    }

    /** The writes, as the system: the handle row, the site the person owns, its domain row, its DNS rows. */
    private static @NonNull Namespace write(@NonNull UUID accountId, @Nullable Row stored, @NonNull String handle,
                                            @NonNull String base, @NonNull String publisher) {
        Row handleRow = stored != null ? stored : newHandleRow(accountId);
        handleRow.set(DevHandleModel.HANDLE, handle);
        Row site = stored == null ? null : siteOf(stored);
        Set<String> owner = Set.of(new SubjectTag(GrantSubjectType.USER, accountId).token());
        if (site == null) {
            Row made = Models.get(SiteModel.class).createEmptyRow();
            made.set(SiteModel.NAME, "Dev namespace " + handle);
            made.set(SiteModel.SLUG, "dev-namespace-" + handle);
            made.set(SiteModel.UPSTREAM_KIND, DevNamespaceUpstreamKind.ID.toString());
            made.set(SiteModel.SETTINGS, new LinkedHashMap<String, Object>());
            made.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
            made.set(SiteModel.ENABLED, true);
            HohenheimAccess.withCreationOwner(owner, () -> {
                Models.get(SiteModel.class).save(made);
                HohenheimAccess.grantCreatorManage(SiteModel.MODEL_ID, Objects.requireNonNull(made.get(SiteModel.ID)),
                    null);
            });
            site = made;
        }
        int siteId = Objects.requireNonNull(site.get(SiteModel.ID));
        Namespace namespace = new Namespace(siteId, handle, base);
        writeWildcardDomain(siteId, namespace.wildcard());
        writeDnsRows(siteId, handle, base);
        handleRow.set(DevHandleModel.SITE_ID, siteId);
        Models.get(DevHandleModel.class).save(handleRow);
        orderCertificateAfterCommit(namespace, publisher);
        return namespace;
    }

    /** Keeps exactly one wildcard row on the site, {@code *.<handle>.<base>}; a moved one is rewritten. */
    private static void writeWildcardDomain(int siteId, @NonNull String wildcard) {
        SiteDomainModel domains = Models.get(SiteDomainModel.class);
        Row keep = null;
        for (Row domain : domains.findBySiteId(siteId)) {
            if (!SiteDomainModel.MATCH_WILDCARD.equals(domain.get(SiteDomainModel.MATCH_TYPE))) {
                continue;
            }
            if (keep == null) {
                keep = domain;
            } else {
                domains.delete(domain.get(SiteDomainModel.ID));
            }
        }
        if (keep != null && wildcard.equals(keep.get(SiteDomainModel.HOSTNAME))) {
            return;
        }
        Row domain = keep != null ? keep : domains.createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, siteId);
        domain.set(SiteDomainModel.HOSTNAME, wildcard);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_WILDCARD);
        // TLS rides the namespace's own wildcard certificate (ordered below); a wildcard row is never ordered per name
        // (only exact rows are), and opting it out of Let's Encrypt would refuse that very wildcard order.
        domain.set(SiteDomainModel.FORCE_SSL, false);
        domain.set(SiteDomainModel.FORCE_SSL_AUTO, false);
        domain.set(SiteDomainModel.EXCLUDE_FROM_LETSENCRYPT, false);
        domains.save(domain);
    }

    /**
     * The wildcard's address rows in the base's zone when this server is its primary, attributed to the site, so a
     * moved handle's old rows go; none when the zone is the operator's (his DNS answers the wildcard).
     */
    private static void writeDnsRows(int siteId, @NonNull String handle, @NonNull String base) {
        DnsRecordModel records = Models.get(DnsRecordModel.class);
        List<Row> owned = records.find()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_DEV_NAMESPACE))
            .where(DnsRecordModel.GENERATED_FOR_MODEL.eq(SiteModel.MODEL_ID.toString()))
            .where(DnsRecordModel.GENERATED_FOR_ID.eq(siteId))
            .all();
        String wildcard = new Namespace(siteId, handle, base).wildcard();
        Row zone = GameDomains.zoneFor(wildcard);
        Row host = Models.get(HostModel.class).findById(HostModel.localHostId());
        Map<String, String> wanted = new LinkedHashMap<>();
        String relative = zone == null ? null : DnsNames.relative(zone.get(DnsZoneModel.ORIGIN), wildcard);
        if (relative != null && host != null) {
            String v4 = RawValues.trimmed(host.get(HostModel.PUBLIC_IPV4));
            String v6 = RawValues.trimmed(host.get(HostModel.PUBLIC_IPV6));
            if (!v4.isEmpty()) wanted.put(DnsRecordModel.TYPE_A, v4);
            if (!v6.isEmpty()) wanted.put(DnsRecordModel.TYPE_AAAA, v6);
        }
        Set<Integer> touched = new LinkedHashSet<>();
        try {
            GeneratedDnsRecords.as(new GeneratedDnsRecords.Attribution(GeneratedDnsRecords.SOURCE_DEV_NAMESPACE,
                SiteModel.MODEL_ID.toString(), siteId), () -> {
                    for (Row row : owned) {
                        touched.add(row.get(DnsRecordModel.ZONE_ID));
                        records.delete(row.get(DnsRecordModel.ID));
                    }
                    for (Map.Entry<String, String> record : wanted.entrySet()) {
                        Row row = records.createEmptyRow();
                        row.set(DnsRecordModel.ZONE_ID, zone.get(DnsZoneModel.ID));
                        row.set(DnsRecordModel.NAME, relative);
                        row.set(DnsRecordModel.TYPE, record.getKey());
                        row.set(DnsRecordModel.VALUE, record.getValue());
                        row.set(DnsRecordModel.ENABLED, true);
                        records.save(row);
                        touched.add(zone.get(DnsZoneModel.ID));
                    }
                });
        } catch (RuntimeException failed) {
            throw failed;
        } catch (Exception failed) {
            throw new IllegalStateException("the dev namespace's DNS rows could not be written", failed);
        }
        for (Integer zoneId : touched) {
            if (zoneId != null) DnsZoneStore.INSTANCE.bumpSerialAndReload(zoneId);
        }
    }

    /**
     * Places the existing certificate order (DNS-01) for the namespace's wildcard once the writes commit, in the
     * background, as the system: the order waits on the CA. An order the CA fails stays on the certificate row it
     * wrote; one refused before the CA writes no row (AcmeService's rule) and is only logged.
     */
    private static void orderCertificateAfterCommit(@NonNull Namespace namespace, @NonNull String publisher) {
        if (!HohenheimSettings.isOn(HohenheimSettings.Ssl.LETSENCRYPT_ENABLED)
                || CertificateCoverage.coveringCertificate(namespace.wildcard()) != null) {
            return;
        }
        Runnable order = () -> HandlerSupport.inBackgroundLogged("Dev namespace certificate for "
            + namespace.wildcard(), () -> OperationPipeline.invoke(OperationRequest.of(CertificateOperations.REQUEST,
                ZenitPlacementSurface.HTTP_API)
            .asSystem(ExecutionIdentity.system(HohenheimSystemPurposes.DEV_NAMESPACE), null)
            .preset(new CertificateOperations.Order(List.of(namespace.wildcard()),
                "Dev namespace " + namespace.handle(), null, CertificateModel.CHALLENGE_DNS, publisher))));
        Models.get(SiteModel.class).getResolvedDatasource().afterCommit(() -> {
            try {
                order.run();
            } catch (RuntimeException unscheduled) {
                Blast.log("Dev namespace: the certificate order for", namespace.wildcard(), "was not placed:",
                    unscheduled.getMessage());
            }
        });
    }
}
