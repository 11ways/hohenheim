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
import be.elevenways.hohenheim.server.security.IpLiterals;
import be.elevenways.hohenheim.server.task.CleanOrphanCertificates;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.tls.CommandDnsTxtPublisher;
import be.elevenways.hohenheim.server.upstream.kinds.DevNamespaceUpstreamKind;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.text.SlugText;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.cms.SubjectTag;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.ZenitPlacementSurface;
import be.elevenways.zenit.common.orm.RecordRef;
import be.elevenways.zenit.common.orm.behaviour.SoftDeleteBehaviour;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessChanged;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.zenit.server.operation.OperationTold;
import be.elevenways.zenit.server.http.HostPattern;
import be.elevenways.zenit.server.security.AccessChanges;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
 * the handle free, the base's zone either served here as primary (its wildcard address rows are written here,
 * because once _acme-challenge.<handle>.<base> exists a parent wildcard no longer answers below <handle>) or published
 * by the operator's DNS hook, and a zone served here needs the server's declared public address (HostModel's
 * public_ipv4/6, the one source every generated address row reads) unless a hand-written record already answers the
 * wildcard, and no foreign record may stand at its name. The writes run as the system (the person may not author sites
 * or domains), with the creation owner pinned to the person; the certificate is the existing DNS-01 order, placed
 * after the commit in the background, only while Let's Encrypt is on and no certificate covers the wildcard yet. What
 * the DNS ended as is told to the caller beside the result (OperationTold), never left silent.
 *
 * AIDEV-NOTE: a standing namespace's ensure publishes its address rows again (idempotent: nothing is written when they
 * stand as they should), so a namespace made before it had them is repaired by the next ensure, which the tunnel runs
 * on every registration of a personal key.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class DevNamespaces {

    /** One DNS label: what a handle and a claimed name each are. */
    private static final Pattern LABEL = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$");

    /** The address record type each declared public address of the server answers as. */
    private static final Map<String, StringField> DECLARED_ADDRESSES = declaredAddresses();

    private static volatile boolean installed;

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
     * Makes the person's namespace when it is missing or no longer matches his handle and the base, and answers it; a
     * standing one has its address rows published again.
     *
     * @throws DomainRefusal when the base is unset, the handle is not free, the base's zone is neither served here nor
     *                       published by the DNS hook, or its address rows cannot be published (planAddresses); nothing
     *                       is written then
     */
    public static @NonNull Namespace ensure(@NonNull UUID accountId) {
        String base = requireBase();
        Row handleRow = handleRowOf(accountId);
        String handle = handleRow != null ? Objects.requireNonNull(handleRow.get(DevHandleModel.HANDLE))
            : defaultHandle(accountId);
        Namespace standing = standing(handleRow, base);
        if (standing != null) {
            AddressPlan plan = planAddresses(standing.siteId(), handle, base);
            ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.DEV_NAMESPACE,
                () -> publishAddresses(standing.siteId(), plan));
            return standing;
        }
        Row stored = handleRow == null ? null : siteOf(handleRow);
        if (stored != null && !Boolean.TRUE.equals(stored.get(SiteModel.ENABLED))) {
            // An administrator switched the person's namespace off: it is not made again behind his back.
            throw new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "the person's namespace is disabled",
                HohenheimMicrocopy.DEV_SESSIONS.of("dev_namespace_disabled"));
        }
        String publisher = requirePublishable(handle, base);
        AddressPlan plan = planAddresses(stored == null ? null : stored.get(SiteModel.ID), handle, base);
        return ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.DEV_NAMESPACE,
            () -> write(accountId, handleRow, handle, base, publisher, plan));
    }

    /**
     * Changes the person's handle, moving his namespace when one stands: its site's name, its domain row, its DNS rows
     * and its certificate follow, the old wildcard's certificate is retired once nothing uses it, and the tunnels
     * served under the old handle close (the domain write asks them again).
     *
     * @throws DomainRefusal when the handle is no DNS label or is another person's, or a standing namespace cannot be
     *                       moved (no base, a zone neither served nor published, no address to publish, a foreign
     *                       record at the new name); nothing is written then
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
        Row site = handleRow == null ? null : siteOf(handleRow);
        if (site != null) {
            String required = requireBase();
            String publisher = requirePublishable(handle, required);
            int siteId = Objects.requireNonNull(site.get(SiteModel.ID));
            AddressPlan plan = planAddresses(siteId, handle, required);
            String leaving = wildcardOf(siteId);
            Namespace moved = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.DEV_NAMESPACE,
                () -> write(accountId, handleRow, handle, required, publisher, plan));
            if (leaving != null && !leaving.equals(moved.wildcard())) {
                retireCertificatesAfterCommit(leaving);
            }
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
                                            @NonNull String base, @NonNull String publisher,
                                            @NonNull AddressPlan plan) {
        Row handleRow = stored != null ? stored : newHandleRow(accountId);
        String previous = stored == null ? null : stored.get(DevHandleModel.HANDLE);
        handleRow.set(DevHandleModel.HANDLE, handle);
        Row site = stored == null ? null : siteOf(stored);
        Set<String> owner = Set.of(new SubjectTag(GrantSubjectType.USER, accountId).token());
        if (site == null) {
            Row made = Models.get(SiteModel.class).createEmptyRow();
            made.set(SiteModel.NAME, siteName(handle));
            made.set(SiteModel.SLUG, siteSlug(handle));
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
        } else if (previous != null && !previous.equals(handle)) {
            renameSite(site, previous, handle);
        }
        int siteId = Objects.requireNonNull(site.get(SiteModel.ID));
        Namespace namespace = new Namespace(siteId, handle, base);
        writeWildcardDomain(siteId, namespace.wildcard());
        publishAddresses(siteId, plan);
        handleRow.set(DevHandleModel.SITE_ID, siteId);
        Models.get(DevHandleModel.class).save(handleRow);
        orderCertificateAfterCommit(namespace, publisher);
        return namespace;
    }

    /** @return the name a namespace's site and its certificate carry */
    static @NonNull String siteName(@NonNull String handle) {
        return "Dev namespace " + handle;
    }

    private static @NonNull String siteSlug(@NonNull String handle) {
        return "dev-namespace-" + handle;
    }

    /** The site's name and slug follow the handle, each only while it is still the one the old handle gave it. */
    private static void renameSite(@NonNull Row site, @NonNull String previous, @NonNull String handle) {
        boolean renamed = false;
        if (siteName(previous).equals(site.get(SiteModel.NAME))) {
            site.set(SiteModel.NAME, siteName(handle));
            renamed = true;
        }
        if (siteSlug(previous).equals(site.get(SiteModel.SLUG))) {
            site.set(SiteModel.SLUG, siteSlug(handle));
            renamed = true;
        }
        if (renamed) {
            Models.get(SiteModel.class).save(site);
        }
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
     * The wildcard's address rows as they are to be, judged before any write: the server's declared public addresses
     * in the base's zone when this server is its primary, an identical hand-written row adopted, and the words saying
     * what the DNS ends as.
     *
     * @param siteId the namespace's site, null while it is still to be made
     * @throws DomainRefusal when the zone is served here and the server declares no public address while no
     *                       hand-written record answers the wildcard, or a record that is not the namespace's stands
     *                       at its name
     */
    private static @NonNull AddressPlan planAddresses(@Nullable Integer siteId, @NonNull String handle,
                                                      @NonNull String base) {
        String wildcard = new Namespace(0, handle, base).wildcard();
        Row zone = GameDomains.zoneFor(wildcard);
        String name = zone == null ? null : DnsNames.relative(zone.get(DnsZoneModel.ORIGIN), wildcard);
        if (zone == null || name == null) {
            return new AddressPlan(null, wildcard, Map.of(), Map.of(),
                List.of(HohenheimMicrocopy.DEV_SESSIONS.of("dev_dns_elsewhere").withArg("wildcard", wildcard)));
        }
        int zoneId = Objects.requireNonNull(zone.get(DnsZoneModel.ID));
        String origin = Objects.requireNonNull(zone.get(DnsZoneModel.ORIGIN));
        Row host = Models.get(HostModel.class).findById(HostModel.localHostId());
        Map<String, String> wanted = new LinkedHashMap<>();
        for (Map.Entry<String, StringField> declared : DECLARED_ADDRESSES.entrySet()) {
            String address = host == null ? "" : RawValues.trimmed(host.get(declared.getValue()));
            if (!address.isEmpty()) {
                wanted.put(declared.getKey(), address);
            }
        }
        String hostName = host == null ? "" : RawValues.trimmed(host.get(HostModel.NAME));
        Map<String, Row> adopted = new LinkedHashMap<>();
        boolean answeredByHand = false;
        for (Row record : foreignRowsAt(zoneId, name, siteId)) {
            String type = record.get(DnsRecordModel.TYPE);
            boolean byHand = record.get(DnsRecordModel.GENERATED_BY) == null;
            if (byHand && !adopted.containsKey(type)
                    && sameAddress(wanted.get(type), record.get(DnsRecordModel.VALUE))) {
                adopted.put(type, record);
            } else if (byHand && wanted.isEmpty()) {
                answeredByHand = true;
            } else {
                throw new DomainRefusal(ZenitRefusalReason.IN_USE,
                    "a record that is not the namespace's holds its name",
                    HohenheimMicrocopy.DEV_SESSIONS.of("dev_dns_conflict").withArg("zone", origin)
                        .withArg("record", recordText(record)));
            }
        }
        if (wanted.isEmpty()) {
            if (!answeredByHand) {
                throw new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE,
                    "the server declares no public address to publish the wildcard with",
                    HohenheimMicrocopy.DEV_SESSIONS.of("dev_dns_no_address").withArg("wildcard", wildcard)
                        .withArg("zone", origin).withArg("host", hostName));
            }
            return new AddressPlan(zoneId, name, Map.of(), Map.of(),
                List.of(HohenheimMicrocopy.DEV_SESSIONS.of("dev_dns_kept_by_hand").withArg("wildcard", wildcard)
                    .withArg("zone", origin).withArg("host", hostName)));
        }
        List<Microcopy> told = new ArrayList<>();
        for (Row record : adopted.values()) {
            told.add(HohenheimMicrocopy.DEV_SESSIONS.of("dev_dns_adopted").withArg("record", recordText(record))
                .withArg("zone", origin));
        }
        told.add(HohenheimMicrocopy.DEV_SESSIONS.of("dev_dns_published").withArg("wildcard", wildcard)
            .withArg("addresses", String.join(", ", wanted.values())).withArg("zone", origin));
        return new AddressPlan(zoneId, name, wanted, adopted, told);
    }

    /**
     * Writes the plan's address rows, attributed to the site, so a moved handle's old rows move and a trashed
     * namespace's go; rows already standing as planned are not written again, and the plan's words are told.
     */
    private static void publishAddresses(int siteId, @NonNull AddressPlan plan) {
        DnsRecordModel records = Models.get(DnsRecordModel.class);
        List<Row> leftover = new ArrayList<>(ownedAddressRows(siteId));
        List<Row> writes = new ArrayList<>();
        Set<Integer> touched = new LinkedHashSet<>();
        for (Map.Entry<String, String> want : plan.wanted().entrySet()) {
            Row row = plan.adopted().get(want.getKey());
            boolean adopting = row != null;
            if (row == null) {
                row = leftover.stream().filter(owned -> want.getKey().equals(owned.get(DnsRecordModel.TYPE)))
                    .findFirst().orElse(null);
                leftover.remove(row);
            }
            if (row == null) {
                row = records.createEmptyRow();
            } else if (!adopting && Objects.equals(plan.zoneId(), row.get(DnsRecordModel.ZONE_ID))
                    && plan.name().equals(row.get(DnsRecordModel.NAME))
                    && want.getValue().equals(row.get(DnsRecordModel.VALUE))
                    && Boolean.TRUE.equals(row.get(DnsRecordModel.ENABLED))) {
                continue;
            }
            if (row.get(DnsRecordModel.ZONE_ID) != null) {
                touched.add(row.get(DnsRecordModel.ZONE_ID));
            }
            if (adopting) {
                row.set(DnsRecordModel.GENERATED_AT, Now.instant());
            }
            row.set(DnsRecordModel.ZONE_ID, plan.zoneId());
            row.set(DnsRecordModel.NAME, plan.name());
            row.set(DnsRecordModel.TYPE, want.getKey());
            row.set(DnsRecordModel.VALUE, want.getValue());
            row.set(DnsRecordModel.ENABLED, true);
            writes.add(row);
            touched.add(plan.zoneId());
        }
        for (Row gone : leftover) {
            touched.add(gone.get(DnsRecordModel.ZONE_ID));
        }
        if (!writes.isEmpty() || !leftover.isEmpty()) {
            try {
                GeneratedDnsRecords.as(attributionOf(siteId), () -> {
                    for (Row row : writes) {
                        records.save(row);
                    }
                    for (Row gone : leftover) {
                        records.delete(gone.get(DnsRecordModel.ID));
                    }
                });
            } catch (RuntimeException failed) {
                throw failed;
            } catch (Exception failed) {
                throw new IllegalStateException("the dev namespace's DNS rows could not be written", failed);
            }
            bump(touched);
        }
        for (Microcopy line : plan.told()) {
            OperationTold.tell(line);
        }
    }

    /**
     * Takes a trashed namespace's address rows with it: their declaring site is gone, and a generated row is out of
     * the hostname release's reach (DnsClaimReleases).
     */
    public static synchronized void install() {
        if (installed) {
            return;
        }
        installed = true;
        SiteModel.SCHEMA.addBeforeWriteHook(context -> {
            Row row = context.getRow();
            Integer siteId = row == null || !row.has(SiteModel.ID.getName()) ? null : row.get(SiteModel.ID);
            if (siteId == null || !SoftDeleteBehaviour.isTrashing(context)) {
                return;
            }
            List<Row> owned = ownedAddressRows(siteId);
            if (owned.isEmpty()) {
                return;
            }
            DnsRecordModel records = Models.get(DnsRecordModel.class);
            Set<Integer> touched = new LinkedHashSet<>();
            GeneratedDnsRecords.sweeping(() -> {
                for (Row gone : owned) {
                    touched.add(gone.get(DnsRecordModel.ZONE_ID));
                    records.delete(gone.get(DnsRecordModel.ID));
                }
            });
            bump(touched);
        });
    }

    /** The wildcard's address rows as planned: the zone and owner name they sit at, by type, and the words. */
    private record AddressPlan(@Nullable Integer zoneId, @NonNull String name, @NonNull Map<String, String> wanted,
                               @NonNull Map<String, Row> adopted, @NonNull List<Microcopy> told) {
    }

    private static GeneratedDnsRecords.@NonNull Attribution attributionOf(int siteId) {
        return new GeneratedDnsRecords.Attribution(GeneratedDnsRecords.SOURCE_DEV_NAMESPACE,
            SiteModel.MODEL_ID.toString(), siteId);
    }

    /** @return the address rows attributed to the namespace's site, in any zone */
    private static @NonNull List<Row> ownedAddressRows(int siteId) {
        return Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.GENERATED_BY.eq(GeneratedDnsRecords.SOURCE_DEV_NAMESPACE))
            .where(DnsRecordModel.GENERATED_FOR_MODEL.eq(SiteModel.MODEL_ID.toString()))
            .where(DnsRecordModel.GENERATED_FOR_ID.eq(siteId))
            .all();
    }

    /** @return the enabled address or alias rows at the name that are not the site's own */
    private static @NonNull List<Row> foreignRowsAt(int zoneId, @NonNull String name, @Nullable Integer siteId) {
        List<Row> foreign = new ArrayList<>();
        for (Row record : Models.get(DnsRecordModel.class).find().where(DnsRecordModel.ZONE_ID.eq(zoneId)).all()) {
            String type = record.get(DnsRecordModel.TYPE);
            boolean answers = DECLARED_ADDRESSES.containsKey(type) || DnsRecordModel.TYPE_CNAME.equals(type);
            boolean owned = GeneratedDnsRecords.SOURCE_DEV_NAMESPACE.equals(record.get(DnsRecordModel.GENERATED_BY))
                && SiteModel.MODEL_ID.toString().equals(record.get(DnsRecordModel.GENERATED_FOR_MODEL))
                && Objects.equals(siteId, record.get(DnsRecordModel.GENERATED_FOR_ID));
            if (answers && !owned && Boolean.TRUE.equals(record.get(DnsRecordModel.ENABLED))
                    && name.equalsIgnoreCase(String.valueOf((Object) record.get(DnsRecordModel.NAME)))) {
                foreign.add(record);
            }
        }
        return foreign;
    }

    /** @return whether the stored value is the wanted address, compared as addresses, not spellings */
    private static boolean sameAddress(@Nullable String wanted, @Nullable String stored) {
        byte[] left = IpLiterals.parse(wanted);
        byte[] right = IpLiterals.parse(stored == null ? null : stored.trim());
        return left != null && Arrays.equals(left, right);
    }

    private static @NonNull String recordText(@NonNull Row record) {
        return record.get(DnsRecordModel.NAME) + " " + record.get(DnsRecordModel.TYPE) + " "
            + record.get(DnsRecordModel.VALUE);
    }

    private static @NonNull Map<String, StringField> declaredAddresses() {
        Map<String, StringField> declared = new LinkedHashMap<>();
        declared.put(DnsRecordModel.TYPE_A, HostModel.PUBLIC_IPV4);
        declared.put(DnsRecordModel.TYPE_AAAA, HostModel.PUBLIC_IPV6);
        return Collections.unmodifiableMap(declared);
    }

    private static void bump(@NonNull Set<Integer> zones) {
        for (Integer zoneId : zones) {
            if (zoneId != null) {
                DnsZoneStore.INSTANCE.bumpSerialAndReload(zoneId);
            }
        }
    }

    /**
     * Retires the left wildcard's certificates once the move commits, by the rule the daily orphan sweep applies
     * (CleanOrphanCertificates): one no live site's domain names any more goes.
     */
    private static void retireCertificatesAfterCommit(@NonNull String wildcard) {
        Models.get(SiteModel.class).getResolvedDatasource().afterCommit(() -> {
            try {
                ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.DEV_NAMESPACE,
                    () -> CleanOrphanCertificates.retireUnusedNaming(wildcard));
            } catch (RuntimeException unretired) {
                Blast.log("Dev namespace: the certificate of", wildcard, "was not retired:", unretired.getMessage());
            }
        });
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
                siteName(namespace.handle()), null, CertificateModel.CHALLENGE_DNS, publisher))));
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
