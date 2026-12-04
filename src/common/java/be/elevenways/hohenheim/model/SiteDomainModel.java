package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.operation.AssistantNoun;
import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.net.Hostnames;
import be.elevenways.hohenheim.net.OwnRequestHeaders;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.model.relation.BelongsTo;
import be.elevenways.zenit.common.peer.SharedWithPeersBehaviour;
import java.util.List;
import java.util.Map;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.ui.ColorHue;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import be.elevenways.zenit.common.validation.Violations;

public class SiteDomainModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("site_domain");
    /** The site domain model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<SiteDomainModel> REF = ModelRef.of(SiteDomainModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** A linked master keeps a stored record of these rows (docs/cluster.md says which kinds and why). */
    public static final SharedWithPeersBehaviour KEPT_BY_MASTER =
        SCHEMA.addBehaviour(SharedWithPeersBehaviour.of(MODEL_ID).servedWhile(SiteModel.MODEL_ID,
            () -> SiteModel.ofLiveSite(SiteDomainModel.SITE)));

    /** THE short code a site's hostname is named by in an assistant's tools: "D12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "D"));

    static {
        // A hostname to an assistant; "address" now names the site (board FO137), so the word it had before is retired:
        // address_set is refused with a pointer to hostname_set, never run as either (Jelle, 01-12).
        AssistantNoun.declare(MODEL_ID, SiteDomainModel.class, "hostname");
        AssistantNoun.retire(MODEL_ID, SiteDomainModel.class, "address");
    }

    /** {@link #MATCH_TYPE} value for an exact hostname match. */
    public static final String MATCH_EXACT = "exact";

    /** {@link #MATCH_TYPE} value for a glob-style wildcard hostname match. */
    public static final String MATCH_WILDCARD = "wildcard";

    /**
     * {@link #MATCH_TYPE} value for a regex hostname match. Matching is case-INSENSITIVE
     * (request hostnames are pre-folded to lowercase; see HostnameRegex); the pattern
     * SOURCE keeps its case in storage, and RouteClaims folds the claim KEY.
     */
    public static final String MATCH_REGEX = "regex";

    /** @return a header map's entries: the header's name and its value, empty to remove the header */
    private static @NonNull MapEntries headerEntries() {
        return MapEntries.keyedBy("name", HohenheimMicrocopy.HELP.of("header_entry_name"))
            .value("value", HohenheimMicrocopy.HELP.of("header_entry_value"));
    }

    /**
     * THE domain match-type vocabulary, declared ONCE for every column that stores it:
     * {@link #MATCH_TYPE} here and {@link ReleasedRouteClaimModel#MATCH_TYPE} (a released
     * claim's match type IS a domain match type). Facets ride the members, so list cells
     * render pills and form selects derive without a resource-side option list; adding a
     * member is this one edit.
     */
    public static EnumField.Builder matchTypeField() {
        return EnumField.builder("match_type")
            .value(MATCH_EXACT, v -> v.displayName("Exact")
                .label(HohenheimMicrocopy.DOMAIN_MATCH.of("exact"))
                .icon("check").color(ColorHue.GREEN))
            .value(MATCH_WILDCARD, v -> v.displayName("Wildcard")
                .label(HohenheimMicrocopy.DOMAIN_MATCH.of("wildcard"))
                .icon("sitemap").color(ColorHue.ORANGE))
            .value(MATCH_REGEX, v -> v.displayName("Regex")
                .label(HohenheimMicrocopy.DOMAIN_MATCH.of("regex"))
                .icon("code").color(ColorHue.PURPLE));
    }

    /**
     * THE stored/canonical hostname form, shared by the beforeValidate hook, the
     * route-identity check and the dispatcher: trimmed, lowercased and stripped of the FQDN
     * root dot, except for regex sources (lowercasing pattern TEXT would flip class escapes
     * like {@code \S} into {@code \s}, and a trailing {@code .} is a metacharacter there
     * rather than the root label -- case-insensitive matching and the case-folded claim key
     * live in HostnameRegex and RouteClaims respectively).
     *
     * AIDEV-NOTE: the root-dot fold is load-bearing, not cosmetic. Without it
     * {@code victim.test.} and {@code victim.test} spelled two claim keys that
     * {@link be.elevenways.hohenheim.server.proxy.HostnamePatterns} could not intersect
     * either (a trailing empty label matches nothing), so both the conflict scan and the
     * release quarantine let a second tenant claim the dotted spelling of a name the first
     * one serves -- and TLS then answered it with the FIRST tenant's certificate, because
     * SNI cannot carry the dot at all. Fold here and the two spellings are one claim
     * everywhere at once.
     */
    public static @Nullable String canonicalHostname(@Nullable String hostname, @Nullable String matchType) {
        if (hostname == null) {
            return null;
        }
        String trimmed = hostname.trim();
        return MATCH_REGEX.equals(matchType)
            ? trimmed : Hostnames.stripTrailingDots(BlastString.lower(trimmed));
    }

    /**
     * THE routing tier a row lands in, which is NOT simply its {@link #MATCH_TYPE} column:
     * a hostname carrying glob characters routes as a wildcard whatever the column says.
     *
     * AIDEV-NOTE: every consumer that asks "what tier is this row" must come here --
     * the dispatcher's route-table build, the write-time overlap scan, the certificate
     * coverage walk and the tenant refusal. A policy that reasons about the COLUMN while a
     * consumer derives the same fact from the CONTENT is the bug shape this repo keeps
     * paying for: {@code TenantWrites} refused {@code match_type=wildcard} and happily
     * stored {@code hostname=*.victim.test, match_type=exact}, which the dispatcher then
     * routed as a wildcard and {@code HostnameAuthority} read as authority over every
     * sibling name under the victim's domain.
     *
     * @return one of the {@code MATCH_*} constants
     */
    public static @NonNull String effectiveMatchType(@Nullable String hostname,
                                                     @Nullable String matchType) {
        if (MATCH_REGEX.equals(matchType)) {
            return MATCH_REGEX;
        }
        if (MATCH_WILDCARD.equals(matchType) || Hostnames.hasGlobCharacters(hostname)) {
            return MATCH_WILDCARD;
        }
        return MATCH_EXACT;
    }

    /**
     * Refuse a hostname whose SPELLING is not a name of the tier it will route in.
     *
     * AIDEV-NOTE: judged on the EFFECTIVE tier, so a glob-shaped hostname is held to the
     * glob grammar even when its column says exact -- refusing it as an invalid exact name
     * would be the column-versus-content split all over again. Absence is deliberately not
     * a syntax question: an empty hostname is answered by SiteDomainRouteInvariant's
     * {@code hostname_required}, which is the refusal an operator can act on.
     *
     * @throws Violations anchored on the hostname field
     */
    public static void validateHostnameSyntax(@Nullable String hostname, @Nullable String matchType) {
        if (hostname == null || hostname.isBlank()) {
            return;
        }
        String tier = effectiveMatchType(hostname, matchType);
        boolean valid = switch (tier) {
            // A regex source is not a name, so the only thing decidable about it here is
            // that it can occupy one field of a route tuple. A pattern that does not
            // compile routes nothing (SiteDispatcher drops it).
            case MATCH_REGEX -> Hostnames.isSingleLine(hostname);
            case MATCH_WILDCARD -> Hostnames.isValidGlob(hostname);
            default -> Hostnames.isValidLabelSequence(hostname);
        };
        if (!valid) {
            throw Violations.ofField(HOSTNAME.getName(), hostname,
                HohenheimMicrocopy.VIOLATIONS.of("hostname_invalid"));
        }
    }

    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final IntegerField SITE_ID = SCHEMA.addField(IntegerField.builder().name("site_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("site")).build());

    /**
     * The owning site, declared so a query can ask about it (a correlated EXISTS) rather
     * than materializing site ids -- the admin surfaces scope on the site's soft-delete
     * state through it.
     */
    public static final BelongsTo<SiteModel> SITE = SCHEMA.addRelation(
        BelongsTo.to(SiteModel.class)
            .name("site")
            .localKey(SITE_ID)
            .remoteKey(SiteModel.ID)
            .build());

    public static final StringField HOSTNAME = SCHEMA.addField(StringField.builder().name("hostname")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("hostname"))
        .help(HohenheimMicrocopy.HELP.of("hostname"))
        .placeholder("example.com")
        .build());
    public static final EnumField MATCH_TYPE = SCHEMA.addField(matchTypeField()
        .defaultValue(MATCH_EXACT)
        .inputName("match")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("match_type"))
        .help(HohenheimMicrocopy.HELP.of("match_type"))
        .build());
    public static final StringField LISTEN_ON = SCHEMA.addField(StringField.builder().name("listen_on")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("listen_on"))
        .help(HohenheimMicrocopy.HELP.of("listen_on"))
        .build());
    public static final StringField PATH = SCHEMA.addField(StringField.builder().name("path")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("path_prefix"))
        .help(HohenheimMicrocopy.HELP.of("path_prefix"))
        .placeholder("/")
        .build());
    public static final BooleanField STRIP_PATH = SCHEMA.addField(BooleanField.builder("strip_path")
        .defaultValue(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("strip_path"))
        .help(HohenheimMicrocopy.HELP.of("strip_path"))
        .build());
    /**
     * Whether plain HTTP is refused for this hostname (a redirect while HTTPS terminates, a 503 while it does not).
     *
     * AIDEV-NOTE: a NEW row starts OFF and armed through {@link #FORCE_SSL_AUTO}: forcing HTTPS on a name no
     * certificate covers yet sent every visitor to an error page behind a green badge. The column default in
     * M001_HohenheimBaseline stays true (frozen), so a raw insert keeps the old meaning; the ORM default is what new rows
     * get.
     */
    public static final BooleanField FORCE_SSL = SCHEMA.addField(BooleanField.builder("force_ssl")
        .defaultValue(false)
        .inputName("force_https")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("force_ssl"))
        .help(HohenheimMicrocopy.HELP.of("force_ssl"))
        .build());

    /**
     * Armed latch: {@link #FORCE_SSL} switches on by itself, once, when a working certificate first covers this
     * hostname (ForceSslLatch), and the latch clears. An operator's own choice of {@link #FORCE_SSL} disarms it, so
     * the system never overrules an explicit "off". Stored rows from before the latch read false: their stored
     * force_ssl is kept as it is.
     */
    public static final BooleanField FORCE_SSL_AUTO = SCHEMA.addField(BooleanField.builder("force_ssl_auto")
        .defaultValue(true)
        .filterable(false)
        .build());
    public static final IntegerField CERTIFICATE_ID = SCHEMA.addField(IntegerField.builder().name("certificate_id")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("certificate"))
        .help(HohenheimMicrocopy.HELP.of("certificate"))
        .build());

    /**
     * The pinned certificate, declared so a certificate delete can release every row that
     * pins it in one correlated statement (CertificateCascades); null = platform selection.
     */
    public static final BelongsTo<CertificateModel> CERTIFICATE = SCHEMA.addRelation(
        BelongsTo.to(CertificateModel.class)
            .name("certificate")
            .localKey(CERTIFICATE_ID)
            .remoteKey(CertificateModel.ID)
            .build());
    public static final BooleanField HSTS_ENABLED = SCHEMA.addField(BooleanField.builder("hsts_enabled")
        .defaultValue(false)
        .inputName("hsts")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("hsts_enabled"))
        .help(HohenheimMicrocopy.HELP.of("hsts_enabled"))
        .build());
    public static final BooleanField HSTS_SUBDOMAINS = SCHEMA.addField(BooleanField.builder("hsts_subdomains")
        .defaultValue(false)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("hsts_subdomains"))
        .help(HohenheimMicrocopy.HELP.of("hsts_subdomains"))
        .build());
    // Ordered header-name -> value maps (empty value = delete the header on forward).
    public static final StringMapField CUSTOM_HEADERS = SCHEMA.addField(StringMapField.builder("custom_headers")
        .inputName("request_headers")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("custom_headers"))
        .help(HohenheimMicrocopy.HELP.of("custom_headers"))
        .entries(headerEntries())
        .build());
    public static final StringMapField RESPONSE_HEADERS = SCHEMA.addField(StringMapField.builder("response_headers")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("response_headers"))
        .help(HohenheimMicrocopy.HELP.of("response_headers"))
        .entries(headerEntries())
        .build());
    public static final BooleanField EXCLUDE_FROM_LETSENCRYPT =
            SCHEMA.addField(BooleanField.builder("exclude_from_letsencrypt")
        .defaultValue(false)
        // Named for what it does: the address is left out of the certificates Hohenheim orders by itself.
        .inputName("exclude_from_automatic_certificates")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("exclude_from_letsencrypt"))
        .help(HohenheimMicrocopy.HELP.of("exclude_from_letsencrypt"))
        .build());
    /** The answer time above which a check from outside counts an answer as slow, in milliseconds; none is 500. */
    public static final IntegerField SLOW_MILLIS = SCHEMA.addField(IntegerField.builder().name("slow_millis")
        .label(HohenheimMicrocopy.SITE_DOMAINS.of("address_slow_millis"))
        .help(HohenheimMicrocopy.SITE_DOMAINS.of("address_slow_millis_help")).build());
    /**
     * The canonical route tuple this row claims while its site is LIVE, or null when it
     * claims nothing (disabled site, soft-deleted site, or a row that lost a heal pass).
     *
     * AIDEV-NOTE: derived, never operator-editable, and backed by a UNIQUE index
     * (M045_SiteDomainRouteClaims). Concurrency is handled by the serialized write
     * transaction that this model's save() declares (see RouteClaims): the conflict scan
     * in SiteDomainRouteInvariant runs inside the same transaction as the claim write, after
     * the claim space's lease, so it cannot go stale on either engine, and it is what refuses
     * OVERLAPPING listener sets whose keys
     * differ; the index refuses identical keys even for writers that dodge the
     * transaction. NULL means "no claim", so staged duplicates on disabled sites stay
     * legal and a soft-deleted site owns nothing. Backend note: this rides
     * NULLs-are-distinct unique-index semantics (SQLite and PostgreSQL, hohenheim's two
     * engines, plus MySQL/Firebird); MongoDB would need a partial index for the same
     * shape.
     */
    public static final StringField LIVE_ROUTE_KEY = SCHEMA.addField(
        StringField.builder().name("live_route_key").filterable(false).build());

    /**
     * GeneratedRows attribution (the DnsRecordModel discipline): DERIVED inside the
     * system scope, refused when a caller supplies them, and the reclaim anchor -- a
     * preview's generated hostname row is removed by exact attribution only, so a
     * hand-authored row with the same hostname is never adopted or deleted.
     */
    public static final StringField GENERATED_BY = SCHEMA.addField(
        StringField.builder().name("generated_by").filterable(false).build());

    public static final StringField GENERATED_FOR_MODEL = SCHEMA.addField(
        StringField.builder().name("generated_for_model").filterable(false).build());

    public static final IntegerField GENERATED_FOR_ID = SCHEMA.addField(
        IntegerField.builder().name("generated_for_id").build());

    public static final DateTimeField GENERATED_AT = SCHEMA.addField(
        DateTimeField.builder().name("generated_at").build());

    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at").build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());

    static {
        // Every domain save is ONE write transaction: the route-conflict scan
        // (beforeValidate), the live-route claim stamp (beforeWrite) and the row write
        // commit or fail together.
        //
        // AIDEV-NOTE: this transaction IS the route invariant for overlapping listener
        // sets -- see RouteClaims. Without it the scan is a read-then-write with a window,
        // and this declaration is what makes Model.save open the transaction. Do not remove.
        SCHEMA.saveAtomically();
        // The hostname is the human title (breadcrumbs, relation pickers) instead of "SiteDomain #id".
        SCHEMA.setDisplayFields(HOSTNAME);
        // A tool argument naming a hostname takes its name as well as its code (game_address_set hostname).
        SCHEMA.setArgumentNameField(HOSTNAME);
        SCHEMA.addBeforeValidateHook(context -> {
            Row row = context.getRow();
            if (row == null) return;
            Row stored = StoredRows.of(Models.get(SiteDomainModel.class), row);
            String hostname = row.afterWrite(HOSTNAME, stored);
            String matchType = row.afterWrite(MATCH_TYPE, stored);
            if (hostname != null) {
                String canonical = canonicalHostname(hostname, matchType);
                row.set(HOSTNAME, canonical);
                validateHostnameSyntax(canonical, matchType);
                // AIDEV-NOTE: the COLUMN is normalized to the tier the row actually routes
                // in, so the two can never disagree in storage at all. Validating the tier
                // without writing it back would leave a glob-under-exact row storable by an
                // operator, and a whole set of consumers read this column RAW to decide
                // real things -- the certificate request operation and ManagePanel gate certificate
                // orders on `MATCH_EXACT.equals(column)`, InstanceDeploymentsPage queries on it,
                // TlsPassthroughRoutes builds SNI routes from it. Each of those would have
                // to re-derive the tier, which is exactly the duplication that produced the
                // takeover. One write here makes every raw reader correct by construction.
                row.set(MATCH_TYPE, effectiveMatchType(canonical, matchType));
            }
            // Hohenheim's own header family is never an operator's: refused on every lane that saves (form, API, MCP)
            // when the write states the rules, so a write that leaves them alone (a route heal) never trips on old ones.
            if (row.has(CUSTOM_HEADERS.getName())) {
                refuseOwnRequestHeaders(row.get(CUSTOM_HEADERS.getName()));
            }
            disarmOnExplicitChoice(row, stored);
            // AIDEV-NOTE: the write half of fixedTlsSwitches, THE home of a TLS passthrough site's HTTPS switches:
            // stored on every write of every lane (form, API, MCP, jobs), read off the written site_id. The create
            // form previews the same answer (DomainParts); it never decides it.
            Map<BooleanField, Boolean> fixed =
                fixedTlsSwitches(StoredRows.byId(Models.get(SiteModel.class), row.afterWrite(SITE_ID, stored)));
            if (fixed.isEmpty()) return;
            fixed.forEach((field, value) -> row.set(field, value));
            validateTlsPassthroughValues(row, stored);
        });
    }

    /**
     * The HTTPS switches a domain under {@code site} is stored with whatever its write states, empty when the site
     * fixes none; a TLS passthrough site terminates no TLS here, so forcing and its latch are off and ACME excluded.
     *
     * @param site the domain's site, null for none
     */
    public static @NonNull Map<BooleanField, Boolean> fixedTlsSwitches(@Nullable Row site) {
        if (site == null || !SiteModel.UPSTREAM_TLS_PASSTHROUGH.equals(site.get(SiteModel.UPSTREAM_KIND))) {
            return Map.of();
        }
        return Map.of(FORCE_SSL, false, FORCE_SSL_AUTO, false, EXCLUDE_FROM_LETSENCRYPT, true);
    }

    /**
     * Disarms the {@link #FORCE_SSL_AUTO} latch when a write states force_ssl itself: switched on at create, or
     * changed on an update. A create carrying the default off keeps the latch armed.
     */
    private static void disarmOnExplicitChoice(@NonNull Row row, @Nullable Row stored) {
        if (!row.has(FORCE_SSL.getName())) {
            return;
        }
        Object staged = row.get(FORCE_SSL.getName());
        boolean explicit = stored == null
            ? Boolean.TRUE.equals(staged)
            : Boolean.TRUE.equals(staged) != Boolean.TRUE.equals(stored.get(FORCE_SSL));
        if (explicit) {
            row.set(FORCE_SSL_AUTO, false);
        }
    }

    /**
     * Enforces the model-level invariants of an encrypted, pre-HTTP route.
     *
     * @param stored the persisted row of a pending write, null on a create or when {@code row} is itself stored
     */
    public static void validateTlsPassthroughValues(@NonNull Row row, @Nullable Row stored) {
        String path = row.afterWrite(PATH, stored);
        if (path != null && !path.isBlank() && !"/".equals(path.trim())) {
            throw Violations.ofField("path", path, HohenheimMicrocopy.VIOLATIONS.of("tls_passthrough_no_path"));
        }
        if (Boolean.TRUE.equals(row.afterWrite(STRIP_PATH, stored))) {
            throw Violations.ofField("strip_path", true,
                HohenheimMicrocopy.VIOLATIONS.of("tls_passthrough_no_http_options"));
        }
        Object certificateId = row.afterWrite(CERTIFICATE_ID, stored);
        if (certificateId != null) {
            throw Violations.ofField("certificate_id", certificateId,
                HohenheimMicrocopy.VIOLATIONS.of("tls_passthrough_backend_certificate"));
        }
        Object hsts = row.afterWrite(HSTS_ENABLED, stored);
        if (Boolean.TRUE.equals(hsts) || Boolean.TRUE.equals(row.afterWrite(HSTS_SUBDOMAINS, stored))) {
            throw Violations.ofField("hsts_enabled", hsts,
                HohenheimMicrocopy.VIOLATIONS.of("tls_passthrough_no_http_options"));
        }
        Object customHeaders = row.afterWrite(CUSTOM_HEADERS, stored);
        if (hasValues(customHeaders) || hasValues(row.afterWrite(RESPONSE_HEADERS, stored))) {
            throw Violations.ofField("custom_headers", customHeaders,
                HohenheimMicrocopy.VIOLATIONS.of("tls_passthrough_no_http_options"));
        }
    }

    private static boolean hasValues(Object value) {
        return value instanceof java.util.Map<?, ?> map && !map.isEmpty();
    }

    /** @throws RuntimeException the violation naming the first rule that names one of Hohenheim's own headers */
    private static void refuseOwnRequestHeaders(@Nullable Object headers) {
        if (!(headers instanceof Map<?, ?> rules)) {
            return;
        }
        for (Object name : rules.keySet()) {
            if (name != null && OwnRequestHeaders.isOwn(String.valueOf(name).strip())) {
                throw Violations.ofField("custom_headers", name, HohenheimMicrocopy.VIOLATIONS.of("request_header_own")
                    .withArg("header", String.valueOf(name)));
            }
        }
    }



    /** The domains a site answers on. */
    public List<Row> findBySiteId(int siteId) {
        return findAll(SITE_ID, siteId);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("site domain", "site domains", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("sitedomein", "sitedomeinen", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "SiteDomain"; }

    @Override
    public String getTableName() { return "site_domains"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /**
     * A domain's change is filed on its site, and always recorded: it is a part of its site, whose history is required,
     * so a change made by a tool or the panel is never missing from either.
     */
    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.required().changes()
        .filedOn(SiteModel.class, row -> row.get(SITE_ID)));
}
