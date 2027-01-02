package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.http.HttpMethod;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.data.DataPage;
import be.elevenways.zenit.common.routing.Endpoint;
import be.elevenways.zenit.common.routing.EndpointRoute;
import be.elevenways.zenit.common.routing.MalformedQuery;
import be.elevenways.zenit.common.routing.PageEndpoint;
import be.elevenways.zenit.common.routing.ParameterDefinition;
import be.elevenways.zenit.common.routing.RateLimitPolicy;
import be.elevenways.zenit.common.routing.ResponseCachePolicy;
import be.elevenways.zenit.common.result.ErrorResponse;
import be.elevenways.zenit.common.routing.WebSocketEndpoint;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;

/**
 * Host-declared endpoints that complement the zenit-cms panel routes: file
 * downloads/uploads, process control, the terminal WebSocket, the settings
 * write path, and the health check. Regular admin CRUD is owned by zenit-cms.
 */
public class HohenheimEndpoints {

    // --- Parameters ---
    public static final ParameterDefinition<Integer> SITE_ID = ParameterDefinition.builder(Integer.class)
        .name("siteId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> CERT_ID = ParameterDefinition.builder(Integer.class)
        .name("certId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<String> DATABASE_NAME = ParameterDefinition.builder(String.class)
        .name("databaseName")
        .stringResolver(value -> value)
        .build();

    /** The managed-database record id; the automation API addresses records by id, never by name. */
    public static final ParameterDefinition<Integer> DATABASE_ID = ParameterDefinition.builder(Integer.class)
        .name("databaseId")
        .stringResolver(Integer::parseInt)
        .build();

    /** The shared database-engine record id. */
    public static final ParameterDefinition<Integer> DB_ENGINE_ID = ParameterDefinition.builder(Integer.class)
        .name("dbEngineId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> ZONE_ID = ParameterDefinition.builder(Integer.class)
        .name("zoneId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<String> DNS_ORIGIN = ParameterDefinition.builder(String.class)
        .name("dnsOrigin")
        .stringResolver(value -> value)
        .build();

    public static final ParameterDefinition<Integer> DNS_RECORD_ID = ParameterDefinition.builder(Integer.class)
        .name("dnsRecordId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> DOMAIN_ID = ParameterDefinition.builder(Integer.class)
        .name("domainId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> TEMPLATE_ID = ParameterDefinition.builder(Integer.class)
        .name("templateId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> INSTANCE_ID = ParameterDefinition.builder(Integer.class)
        .name("instanceId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> PROVIDER_ID = ParameterDefinition.builder(Integer.class)
        .name("providerId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> HOST_ID = ParameterDefinition.builder(Integer.class)
        .name("serverId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> PROJECT_ID = ParameterDefinition.builder(Integer.class)
        .name("projectId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> ENVIRONMENT_ID = ParameterDefinition.builder(Integer.class)
        .name("environmentId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> DEPLOYMENT_ID = ParameterDefinition.builder(Integer.class)
        .name("deploymentId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> RELEASE_ID = ParameterDefinition.builder(Integer.class)
        .name("releaseId")
        .stringResolver(Integer::parseInt)
        .build();

    public static final ParameterDefinition<Integer> BUILD_ID = ParameterDefinition.builder(Integer.class)
        .name("buildId")
        .stringResolver(Integer::parseInt)
        .build();

    // --- Rate limits: expensive or upstream-quota-bound operations. ---
    // Db dump/restore stream whole databases; deploys spawn builds. Keyed per principal (per IP for anonymous
    // rejects) so one runaway client cannot starve the rest. The certificate order budget lives with the orders
    // (server tls CertificateOrderBudget), where who the caller is decides it.

    private static final RateLimitPolicy DOWNLOAD_LIMIT =
        RateLimitPolicy.of(30, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_download");

    /** The hh_db_io budget: database dumps, restores and password changes (engine execs) and install media transfers. */
    public static final RateLimitPolicy DATABASE_IO_LIMIT =
        RateLimitPolicy.of(5, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_db_io");

    /**
     * The deploy lane's budget: the PaaS deploy and rollback routes and the placed panel operations (the instance's
     * deploy and rollback, the site's rollback) all spend the one hh_deploy bucket per caller.
     */
    public static final RateLimitPolicy DEPLOY_LIMIT =
        RateLimitPolicy.of(10, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_deploy");

    // The dyndns endpoint is public (token in HTTP Basic auth); keyed per IP so a
    // credential-guessing client cannot grind tokens. Routers poll every few
    // minutes, so a generous per-minute budget still leaves ample headroom.
    private static final RateLimitPolicy DYNDNS_LIMIT =
        RateLimitPolicy.of(30, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.IP)
            .named("hh_dyndns");

    // A job reports in a few times an hour at most; keyed per IP so nobody grinds tokens.
    /** The two requests of a line that connects a computer: a code of an hour is not found at this rate. */
    private static final RateLimitPolicy CONNECT_LIMIT =
        RateLimitPolicy.of(20, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.IP)
            .named("hh_connect");

    private static final RateLimitPolicy REPORT_IN_LIMIT =
        RateLimitPolicy.of(30, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.IP)
            .named("hh_report_in");

    // --- Tenant instance surface: a container start pulls images and burns host CPU,
    //     a backup/snapshot moves gigabytes, and a create provisions a workload. Every
    //     one of them is a resource-amplification lever in tenant hands, so each rides
    //     its own budget keyed per principal (per IP for anonymous rejects). Reads are
    //     generous enough for a polling dashboard and still bounded.
    private static final RateLimitPolicy INSTANCE_READ_LIMIT =
        RateLimitPolicy.of(120, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_instance_read");

    private static final RateLimitPolicy INSTANCE_POWER_LIMIT =
        RateLimitPolicy.of(20, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_instance_power");

    private static final RateLimitPolicy INSTANCE_ARTIFACT_LIMIT =
        RateLimitPolicy.of(5, Duration.ofMinutes(10))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_instance_artifact");

    /**
     * THE instance-create budget: the API create and delete endpoints and the from-template operation draw from one
     * named family, so one principal's creates across every surface share it.
     */
    public static final RateLimitPolicy INSTANCE_CREATE_LIMIT =
        RateLimitPolicy.of(10, Duration.ofMinutes(10))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_instance_create");

    // File operations AMPLIFY: one listing is an exec in a container, one download moves a
    // capped-but-real payload off a volume, and both are cheap to issue in a loop. Browsing
    // is interactive so its budget is generous; writes move bytes INTO a workload and are
    // tighter. Keyed per principal (per IP for anonymous rejects), like every other tenant
    // budget here.
    private static final RateLimitPolicy INSTANCE_FILES_READ_LIMIT =
        RateLimitPolicy.of(120, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_instance_files_read");

    private static final RateLimitPolicy INSTANCE_FILES_WRITE_LIMIT =
        RateLimitPolicy.of(30, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_instance_files_write");

    // The PaaS surface: reads are generous enough for a polling CI job and still
    // bounded; variable writes mutate deploy inputs and are tighter. Deploy and
    // rollback ride the existing DEPLOY_LIMIT -- they spawn builds either way.
    private static final RateLimitPolicy PAAS_READ_LIMIT =
        RateLimitPolicy.of(120, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_paas_read");

    private static final RateLimitPolicy PAAS_WRITE_LIMIT =
        RateLimitPolicy.of(30, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_paas_write");

    // Route writes (a site, a domain row) spawn nothing and are what an import of a
    // whole old installation drives in a burst, so they get their own, wider bucket.
    private static final RateLimitPolicy ROUTE_WRITE_LIMIT =
        RateLimitPolicy.of(120, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_paas_route_write");

    // --- Instance templates: export download, import paste, create-from-template ---

    /**
     * The template catalog export, deliberately NOT {@code requiresInteractiveLogin()}.
     *
     * AIDEV-NOTE: the line this endpoint sits on the safe side of, stated so the next
     * reader does not "harden" it by reflex or copy its stance onto the next download.
     * The DECIDING question is whether the response body is a CREDENTIAL -- something
     * that outlives the request and grants authority somewhere else. This document is
     * operator-authored catalog content (name, scripts, config files, variable
     * DECLARATIONS with their non-secret defaults, {@code TemplatePortability.export});
     * an admin-scoped key already reads every one of those fields off the template
     * resource, which is the accepted residual. {@code CERTIFICATES_DOWNLOAD} is the
     * opposite answer under the same question and carries the note that says so.
     */
    public static final Endpoint<Object> INSTANCE_TEMPLATES_EXPORT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("instance_templates_export"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic(HohenheimSlugs.ADMIN).addDelimiter().addStatic(HohenheimSlugs.INSTANCE_TEMPLATES).addDelimiter()
            .addParameter(TEMPLATE_ID).addDelimiter().addStatic("export").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .build();

    public static final Endpoint<Object> INSTANCE_TEMPLATES_IMPORT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("instance_templates_import"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic(HohenheimSlugs.ADMIN).addDelimiter().addStatic(HohenheimSlugs.INSTANCE_TEMPLATES_IMPORT).build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .build();

    // --- Git provider repository/branch selection (admin pickers + automation) ---
    private static final RateLimitPolicy PROVIDER_BROWSE_LIMIT =
        RateLimitPolicy.of(30, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_provider_browse");

    /** Optional search text for the provider browse endpoints (query param). */
    public static final ParameterDefinition<String> PROVIDER_TEXT = ParameterDefinition.builder(String.class)
        .name("text")
        .stringResolver(s -> s)
        .build();

    /** Repository the branch listing addresses (query param -- paths carry slashes). */
    public static final ParameterDefinition<String> PROVIDER_REPOSITORY = ParameterDefinition.builder(String.class)
        .name("repository")
        .stringResolver(s -> s)
        .build();

    // Typed DataPage answers, so the admin picker's DataProviders ride
    // Endpoint.call directly (the RecordSourceEndpoints shape).
    //
    // AIDEV-NOTE: deliberately NOT requiresInteractiveLogin(), unlike
    // CERTIFICATES_DOWNLOAD. Both answers are read-only ENUMERATIONS of the operator's
    // own provider (repository paths, branch names) -- no token, no clone URL with
    // credentials in it, nothing that grants authority elsewhere; the stored provider
    // credential never leaves the controller. Automation is a DECLARED consumer here
    // (the docblock on the handlers says so), and closing an enumeration to it would buy
    // nothing the admin permission does not already decide.
    public static final Endpoint<DataPage> GIT_PROVIDER_REPOSITORIES = Endpoint.<DataPage>builder()
        .identifier(HohenheimIds.id("git_provider_repositories"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic(HohenheimSlugs.ADMIN).addDelimiter().addStatic(HohenheimSlugs.GIT_PROVIDERS).addDelimiter()
            .addParameter(PROVIDER_ID).addDelimiter().addStatic("repositories").build())
        .query(MalformedQuery.ABSENT, PROVIDER_TEXT)
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(PROVIDER_BROWSE_LIMIT)
        .build();

    /** What a network's apps can be given to reach over the VPN, asked of the VPN as the picker opens. */
    public static final Endpoint<DataPage> VPN_REACH_CHOICES = Endpoint.<DataPage>builder()
        .identifier(HohenheimIds.id("vpn_reach_choices"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic(HohenheimSlugs.ADMIN).addDelimiter().addStatic(HohenheimSlugs.VPN).addDelimiter()
            .addStatic("networks").addDelimiter().addStatic("choices").build())
        .query(MalformedQuery.ABSENT, PROVIDER_TEXT)
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(PROVIDER_BROWSE_LIMIT)
        .build();

    public static final Endpoint<DataPage> GIT_PROVIDER_BRANCHES = Endpoint.<DataPage>builder()
        .identifier(HohenheimIds.id("git_provider_branches"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic(HohenheimSlugs.ADMIN).addDelimiter().addStatic(HohenheimSlugs.GIT_PROVIDERS).addDelimiter()
            .addParameter(PROVIDER_ID).addDelimiter().addStatic("branches").build())
        .query(MalformedQuery.ABSENT, PROVIDER_TEXT, PROVIDER_REPOSITORY)
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(PROVIDER_BROWSE_LIMIT)
        .build();

    /** The access list an automation API request reads or writes. */
    public static final ParameterDefinition<Integer> ACCESS_LIST_ID = ParameterDefinition.builder(Integer.class)
        .name("accessListId")
        .stringResolver(Integer::parseInt)
        .build();

    /** The protected path an automation API request makes a signed link to. */
    public static final ParameterDefinition<Integer> PROTECTED_PATH_ID = ParameterDefinition.builder(Integer.class)
        .name("protectedPathId")
        .stringResolver(Integer::parseInt)
        .build();

    // --- DNS zone-file import (POST for the CMS zone-file tab) ---
    public static final Endpoint<Object> DNS_ZONE_IMPORT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("dns_zone_import"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic(HohenheimSlugs.ADMIN).addDelimiter().addStatic(HohenheimSlugs.DNS_ZONES).addDelimiter()
            .addParameter(ZONE_ID).addDelimiter().addStatic("zonefile").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .build();

    // --- PaaS API v1: DNS zones (list, create, zone-file import) ---
    //
    // The migration lane's DNS half: a primary zone created through the SAME resource
    // pipeline the admin form runs (zenit-cms ResourceWrites over DnsZoneResource, so the
    // declared nameservers are seeded exactly as for a form save), and the zone-file import
    // the Zone-file tab posts, reached with an API key. Admin-only like site create.

    public static final Endpoint<Object> API_V1_DNS_ZONES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_dns_zones"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("dns").addDelimiter().addStatic("zones").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_DNS_ZONE_CREATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_dns_zone_create"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("dns").addDelimiter().addStatic("zones").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_DNS_ZONE_IMPORT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_dns_zone_import"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("dns").addDelimiter().addStatic("zones").addDelimiter()
            .addParameter(ZONE_ID).addDelimiter().addStatic("import").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    // --- Certificate PEM bundle download ---

    /**
     * The certificate bundle download: certificate AND private key, so INTERACTIVE only.
     *
     * AIDEV-NOTE: the accepted residual of the admin permission is that a long-lived
     * non-interactive credential can READ admin surfaces. A response body that IS a
     * credential is past that line: this bundle carries {@code PRIVATE_KEY_PEM}, which
     * outlives the request and impersonates the TLS host anywhere. Being a GET, no CSRF
     * layer stands between an API key and it either, so the endpoint declaration is the
     * only gate there can be. Read this note before adding the next download: the
     * question is not "is it admin-gated", it is "is the body a credential"
     * ({@code INSTANCE_TEMPLATES_EXPORT} carries the same question's other answer).
     */
    public static final Endpoint<Object> CERTIFICATES_DOWNLOAD = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("certificates_download"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("certificates").addDelimiter().addParameter(CERT_ID)
            .addDelimiter().addStatic("download").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .requiresInteractiveLogin()
        .rateLimit(DOWNLOAD_LIMIT)
        .build();

    /**
     * A certificate's public chain alone (its CERTIFICATE blocks, never the key), so not interactive-only: the body is
     * no credential, the {@link #CERTIFICATES_DOWNLOAD} note's question answered the other way.
     */
    public static final Endpoint<Object> CERTIFICATES_CHAIN_DOWNLOAD = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("certificates_chain_download"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("certificates").addDelimiter().addParameter(CERT_ID)
            .addDelimiter().addStatic("chain").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(DOWNLOAD_LIMIT)
        .build();

    // --- Certificate API v1 (znit_ bearer keys via zenit-auth): an order from the caller's own signing request ---
    //
    // The caller keeps its key; Hohenheim orders, renews from the stored request and serves the chain. No
    // requiresPermission: who may order a name is CertificateAuthority's answer (HostnameAuthority over every name),
    // and who may read a certificate is the record walk (its requester owns it) -- the /manage certificate scope. The
    // handlers refuse every principal that is not an API key, which is what makes csrfExempt safe.

    /** Each order reaches the CA and may publish challenge records: one principal's orders share one bounded budget. */
    private static final RateLimitPolicy CERTIFICATE_ORDER_LIMIT =
        RateLimitPolicy.of(20, Duration.ofMinutes(10))
            .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
            .named("hh_certificate_order");

    /** The certificates this key may read, each as its status projection. */
    public static final Endpoint<Object> API_CERTIFICATES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_certificates"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("certificates").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /**
     * Orders a certificate from the caller's PEM signing request ({@code csr}) for exactly {@code hostnames}.
     * csrfExempt is safe: the handler refuses non-API-key principals.
     */
    public static final Endpoint<Object> API_CERTIFICATE_CREATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_certificate_create"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("certificates").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(CERTIFICATE_ORDER_LIMIT)
        .build();

    /** One certificate's status: names, expiry, who holds the key, the pinned public key and the last failure. */
    public static final Endpoint<Object> API_CERTIFICATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_certificate"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("certificates").addDelimiter().addParameter(CERT_ID).build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** One certificate's public chain: what {@link #CERTIFICATES_CHAIN_DOWNLOAD} serves, read by the key. */
    public static final Endpoint<Object> API_CERTIFICATE_CHAIN = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_certificate_chain"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("certificates").addDelimiter().addParameter(CERT_ID)
            .addDelimiter().addStatic("chain").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /**
     * Re-orders a requester-held certificate from a NEW signing request, the only way its key changes.
     * csrfExempt is safe: the handler refuses non-API-key principals.
     */
    public static final Endpoint<Object> API_CERTIFICATE_SIGNING_REQUEST = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_certificate_signing_request"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("certificates").addDelimiter().addParameter(CERT_ID)
            .addDelimiter().addStatic("signing-request").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(CERTIFICATE_ORDER_LIMIT)
        .build();

    // --- Managed database dump download / restore upload ---
    public static final Endpoint<Object> DATABASES_BACKUP = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("databases_backup"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("databases").addDelimiter().addParameter(DATABASE_NAME)
            .addDelimiter().addStatic("backup").build())
        // requiresLogin, NOT the admin permission: a delegated tenant holding the
        // `backups` capability on their own database reaches this. The gate moved onto
        // the SERVICE (DatabaseService.backupStream -> requireDatabaseCapability), so
        // the /manage row action, this URL and any later caller answer to one policy;
        // the handler renders both "no such database" and "not yours" as one 404.
        .requiresLogin()
        .rateLimit(DATABASE_IO_LIMIT)
        .build();

    public static final Endpoint<Object> DATABASES_RESTORE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("databases_restore"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("databases").addDelimiter().addParameter(DATABASE_NAME)
            .addDelimiter().addStatic("restore").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(DATABASE_IO_LIMIT)
        .build();

    // --- Install media on an Incus host (forms on the server Install media tab) ---

    /**
     * Fetch an ISO from an operator-supplied URL into the host's own image pool as an
     * ISO volume. MEDIA_MANAGE rather than the admin permission because media
     * provenance is arbitrary bootable code and the fetch makes the CONTROLLER an
     * outbound HTTP client of an arbitrary origin: who may do that is its own answer.
     */
    public static final Endpoint<Object> HOST_MEDIA_FETCH = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("servers_media_fetch"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("servers").addDelimiter().addParameter(HOST_ID)
            .addDelimiter().addStatic("media").addDelimiter().addStatic("fetch").build())
        .requiresPermission(HohenheimSources.MEDIA_MANAGE)
        .rateLimit(DATABASE_IO_LIMIT)
        .build();

    /**
     * Upload an ISO from the operator's own machine: the body IS the image, streamed to
     * disk and never buffered, so this route carries no form at all (the name travels in
     * the query string). The counterpart to FETCH for media that has no public URL.
     */
    public static final Endpoint<Object> HOST_MEDIA_UPLOAD = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("servers_media_upload"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("servers").addDelimiter().addParameter(HOST_ID)
            .addDelimiter().addStatic("media").addDelimiter().addStatic("upload").build())
        .requiresPermission(HohenheimSources.MEDIA_MANAGE)
        .rateLimit(DATABASE_IO_LIMIT)
        .build();

    public static final Endpoint<Object> HOST_MEDIA_DELETE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("servers_media_delete"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("servers").addDelimiter().addParameter(HOST_ID)
            .addDelimiter().addStatic("media").addDelimiter().addStatic("delete").build())
        .requiresPermission(HohenheimSources.MEDIA_MANAGE)
        .rateLimit(DATABASE_IO_LIMIT)
        .build();

    // --- Automation API (znit_ bearer keys via zenit-auth) ---
    public static final Endpoint<Object> API_SITES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_sites"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("sites").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .build();

    /**
     * csrfExempt is safe: the handler refuses non-API-key principals, so an ambient session cookie can never act here.
     */
    public static final Endpoint<Object> API_SITES_DEPLOY = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_sites_deploy"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("sites")
            .addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("deploy").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .rateLimit(DEPLOY_LIMIT)
        .build();

    // --- Tenant instance API v1 (znit_ bearer keys via zenit-auth) ---
    //
    // A SEPARATE, VERSIONED surface from the HTML routes, and NOT a wider door than
    // them: authorization is the same record-capability walk the /manage panel rides,
    // enforced inside InstanceService/InstanceSnapshots/InstanceBackups rather than in
    // these handlers, and creation goes through the same
    // InstanceTemplates.createFromTemplate funnel the create page posts to.
    //
    // No requiresPermission: a record capability is not a permission, and demanding a
    // type-level one here would either lock tenants out or hand them everything. The
    // handlers refuse any principal that is not an API key (a browser session belongs on
    // the HTML surface), which is what makes csrfExempt safe. requiresLogin still
    // rejects anonymous callers before a handler runs.
    //
    // JSON, not DRY: this is an external interchange edge for third-party automation
    // (the protoblast doctrine's stated exception), and it matches the existing
    // /api/sites and /api/dns surfaces. Request bodies are ordinary form encoding so the
    // create call feeds the SAME raw-values map the HTML form does -- one coercion and
    // validation pipeline, not a parallel one.

    public static final Endpoint<Object> API_INSTANCES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instances"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").build())
        .requiresLogin()
        .rateLimit(INSTANCE_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_INSTANCE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID).build())
        .requiresLogin()
        .rateLimit(INSTANCE_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_POWER = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_power"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("power").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(INSTANCE_POWER_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_COMMAND = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_command"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("command").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(INSTANCE_POWER_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_BACKUP = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_backup"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("backup").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(INSTANCE_ARTIFACT_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_SNAPSHOT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_snapshot"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("snapshot").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(INSTANCE_ARTIFACT_LIMIT)
        .build();

    /**
     * Create one instance. TWO lanes behind one URL, discriminated by whether the body
     * carries a {@code template_id}: with one, the tenant's approved-template funnel;
     * without, the admin form's own pipeline over the admin instance entry (the migration lane).
     *
     * csrfExempt is safe: the handler refuses non-API-key principals.
     */
    public static final Endpoint<Object> API_INSTANCE_CREATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_create"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(INSTANCE_CREATE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_DELETE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_delete"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("delete").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(INSTANCE_CREATE_LIMIT)
        .build();

    // --- Tenant instance FILE API v1 ---
    //
    // The same rule as every other endpoint here: no authorization decision lives in a
    // handler. The read lane asks InstanceFiles for files.read and the write lane for
    // files.write, both inside the service, so this surface and the Files tab can never
    // hold different policies. The path always travels as the `path` QUERY PARAMETER and
    // never as a route segment: a route segment would be split on '/' and reassembled,
    // which is a second decode, and a second decode is how a normalized traversal slips in.

    public static final Endpoint<Object> API_INSTANCE_FILES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_files"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("files").build())
        .requiresLogin()
        .rateLimit(INSTANCE_FILES_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_INSTANCE_FILE_CONTENT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_file_content"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("content").build())
        .requiresLogin()
        .rateLimit(INSTANCE_FILES_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_FILE_WRITE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_file_write"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("content").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(INSTANCE_FILES_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_FILE_ACTION = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_file_action"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("action").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(INSTANCE_FILES_WRITE_LIMIT)
        .build();

    // --- PaaS API v1 (znit_ bearer keys via zenit-auth) ---
    //
    // The operator-facing automation seam over the machinery that already exists:
    // projects/environments, git-sourced deployments, health-gated releases with
    // digest-pinned rollback, per-deployment logs and the table-backed variable
    // mechanism. Same three rules as the instance lane above: no authorization
    // decision in a handler beyond the shared visibility walk, no existence oracle
    // (one byte-identical 404), no field that was not enumerated. Handlers refuse
    // non-API-key principals, which is what makes every csrfExempt below safe.

    public static final Endpoint<Object> API_PROJECTS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_projects"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("projects").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_PROJECT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_project"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("projects").addDelimiter().addParameter(PROJECT_ID).build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_SITES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_sites"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_SITE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID).build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_SITE_DEPLOY = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_deploy"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("deploy").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(DEPLOY_LIMIT)
        .build();

    /** Raw JAR upload; handler requires both site manage and application CONFIG.
     * csrfExempt is safe: non-API-key principals are refused. */
    public static final Endpoint<Object> API_V1_SITE_ARTIFACT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_artifact"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("artifact").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(DEPLOY_LIMIT)
        .build();

    public static final ParameterDefinition<Integer> ARTIFACT_OPERATION_ID =
        ParameterDefinition.builder(Integer.class).name("operation_id").stringResolver(Integer::parseInt).build();

    public static final Endpoint<Object> API_V1_SITE_ARTIFACT_OPERATION = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_artifact_operation"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("artifact").addDelimiter().addParameter(ARTIFACT_OPERATION_ID).build())
        .requiresLogin().rateLimit(PAAS_READ_LIMIT).build();

    public static final Endpoint<Object> API_V1_SITE_ARTIFACT_CURRENT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_artifact_current"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("artifact").build())
        .requiresLogin().rateLimit(PAAS_READ_LIMIT).build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_SITE_ROLLBACK = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_rollback"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("rollback").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(DEPLOY_LIMIT)
        .build();

    // --- PaaS API v1: site and domain writes ---
    //
    // The programmatic front door of the proxy tier: a site row and its domain rows,
    // created and deleted through the SAME resource pipeline the admin form runs
    // (zenit-cms ResourceWrites over the admin site and domain resources), so the route
    // claim, hostname canonicalization, tenant column freeze and proxy reload hooks all
    // fire exactly as they do for a form save. Mutations are POST like every other
    // write here (delete is a POST to `.../delete`, the DNS record lane's spelling).

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_SITE_CREATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_create"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_SITE_DELETE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_delete"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("delete").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_SITE_DOMAINS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_domains"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("domains").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_SITE_DOMAIN_CREATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_domain_create"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("domains").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_SITE_DOMAIN_DELETE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_domain_delete"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("domains").addDelimiter().addParameter(DOMAIN_ID)
            .addDelimiter().addStatic("delete").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    /**
     * Orders a certificate whose key Hohenheim holds for one address of the site: the address row's "Get a
     * certificate", the same operation and its own authority. csrfExempt is safe: the handler refuses non-API-key
     * principals.
     */
    public static final Endpoint<Object> API_V1_SITE_DOMAIN_CERTIFICATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_domain_certificate"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("domains").addDelimiter().addParameter(DOMAIN_ID)
            .addDelimiter().addStatic("certificate").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(CERTIFICATE_ORDER_LIMIT)
        .build();

    // --- PaaS API v1: access lists and their rule tree ---
    //
    // The other half of the proxy tier's write lane, added for the same migration: a
    // legacy installation's htpasswd folders and IP allow-lists convert to a list plus
    // one call per rule. Both panels create access lists (the /manage access-list twin is
    // creatable and plants the creator's ownership grant), so these verbs demand no
    // permission of their own -- the resource pipeline and TenantWrites are the gate,
    // and the resource CHOSEN mirrors which panel the caller would have used.

    public static final Endpoint<Object> API_V1_ACCESS_LISTS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_access_lists"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("access-lists").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_ACCESS_LIST = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_access_list"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("access-lists").addDelimiter().addParameter(ACCESS_LIST_ID).build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_ACCESS_LIST_CREATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_access_list_create"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("access-lists").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_ACCESS_LIST_DELETE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_access_list_delete"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("access-lists").addDelimiter().addParameter(ACCESS_LIST_ID)
            .addDelimiter().addStatic("delete").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_ACCESS_LIST_RULE_CREATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_access_list_rule_create"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("access-lists").addDelimiter().addParameter(ACCESS_LIST_ID)
            .addDelimiter().addStatic("rules").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    /**
     * One signed link to a file under a path protected with one, for a customer's own script holding an API key.
     * csrfExempt is safe: the handler refuses non-API-key principals.
     */
    public static final Endpoint<Object> API_V1_PROTECTED_PATH_LINK = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_protected_path_link"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("protected-paths").addDelimiter().addParameter(PROTECTED_PATH_ID)
            .addDelimiter().addStatic("links").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_SITE_DEPLOYMENTS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_deployments"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("deployments").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_SITE_DEPLOYMENT_LOG = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_deployment_log"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("deployments").addDelimiter().addParameter(DEPLOYMENT_ID)
            .addDelimiter().addStatic("log").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_SITE_RELEASES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_releases"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("releases").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_SITE_RELEASE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_release"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("releases").addDelimiter().addParameter(RELEASE_ID).build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_SITE_BUILDS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_builds"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("builds").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_SITE_BUILD_LOG = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_site_build_log"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("builds").addDelimiter().addParameter(BUILD_ID)
            .addDelimiter().addStatic("log").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_INSTANCE_LOGS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_logs"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("logs").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_INSTANCE_VARIABLES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_variables"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("variables").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_VARIABLE_SET = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_variable_set"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("variables").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_VARIABLE_DELETE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_variable_delete"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("variables").addDelimiter().addStatic("delete").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    public static final Endpoint<Object> API_INSTANCE_DEVICES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_devices"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("devices").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_DEVICE_ATTACH = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_device_attach"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("devices").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_DEVICE_RESIZE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_device_resize"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("devices").addDelimiter().addStatic("resize").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_DEVICE_DETACH = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_device_detach"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("devices").addDelimiter().addStatic("detach").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    // An app's volumes: the Volumes tab's declare, redeclare and delete operations, whose own gates ask the admin
    // permission and the app's config capability. The volume is named in the body (`name`), as a device is.

    public static final Endpoint<Object> API_INSTANCE_VOLUMES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_volumes"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("volumes").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_VOLUME_DECLARE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_volume_declare"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("volumes").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_VOLUME_REDECLARE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_volume_redeclare"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("volumes").addDelimiter().addStatic("update").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    /** Deletes the volume WITH its data. csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_INSTANCE_VOLUME_DESTROY = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_volume_destroy"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("volumes").addDelimiter().addStatic("delete").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    /**
     * Puts one file into a declared volume, the raw body streamed to disk; {@code name} and {@code path} travel as
     * query parameters, as every file route's path does. csrfExempt is safe: the handler refuses non-API-key
     * principals.
     */
    public static final Endpoint<Object> API_INSTANCE_VOLUME_PUT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_instance_volume_put"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("volumes").addDelimiter().addStatic("put").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(INSTANCE_FILES_WRITE_LIMIT)
        .build();

    public static final Endpoint<Object> API_ENVIRONMENT_VARIABLES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_environment_variables"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("environments").addDelimiter().addParameter(ENVIRONMENT_ID)
            .addDelimiter().addStatic("variables").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_ENVIRONMENT_VARIABLE_SET = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_environment_variable_set"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("environments").addDelimiter().addParameter(ENVIRONMENT_ID)
            .addDelimiter().addStatic("variables").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_ENVIRONMENT_VARIABLE_DELETE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_environment_variable_delete"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("environments").addDelimiter().addParameter(ENVIRONMENT_ID)
            .addDelimiter().addStatic("variables").addDelimiter().addStatic("delete").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    // --- Managed database API v1 (znit_ bearer keys via zenit-auth) ---
    //
    // The tier that had NO automation surface at all until 2026-09-02: teardown and the
    // move onto a shared engine were browser-only, so an operator scripting a migration
    // had to drive the panel by hand. Same three rules as the instance lane (no
    // authorization decision in a handler beyond the shared visibility walk, no existence
    // oracle, no field that was not enumerated), and the DOORS are the panels' own:
    //
    // - the list is scoped by the `view` capability, exactly like the /manage databases,
    //   and projects the DELEGATED columns for a non-admin (a shared engine's name is
    //   another tenant's neighbour list);
    // - the move is ADMIN-ONLY, because only the admin panel offers the row action
    //   (the /manage twin has none), and its eligibility is DatabaseService's own
    //   moveRefusal -- the single declaration the row action reads too;
    // - the delete is the delete_database operation the panel runs, so `destroy` on the
    //   record and the in-use refusal are the operation's, never this file's;
    // - the engine list is ADMIN-ONLY: an engine row exists on the admin panel alone.

    public static final Endpoint<Object> API_DATABASES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_databases"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("databases").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /**
     * Move one dedicated database onto its host's shared engine, in the background.
     *
     * csrfExempt is safe: the handler refuses non-API-key principals. The dump and
     * restore stream a whole database, so it rides the database I/O bucket rather than
     * the ordinary write one.
     */
    public static final Endpoint<Object> API_DATABASE_MOVE_SHARED = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_database_move_shared"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("databases").addDelimiter().addParameter(DATABASE_ID)
            .addDelimiter().addStatic("move-shared").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .rateLimit(DATABASE_IO_LIMIT)
        .build();

    /** csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_DATABASE_DELETE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_database_delete"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("databases").addDelimiter().addParameter(DATABASE_ID)
            .addDelimiter().addStatic("delete").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(PAAS_WRITE_LIMIT)
        .build();

    /** One managed database, the shape a watcher polls while a move or a provision runs. */
    public static final Endpoint<Object> API_DATABASE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_database"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("databases").addDelimiter().addParameter(DATABASE_ID).build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_DATABASE_ENGINES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_database_engines"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("engines").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** One shared engine with the logical databases living on it (ADMIN-ONLY). */
    public static final Endpoint<Object> API_DATABASE_ENGINE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_database_engine"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("engines").addDelimiter().addParameter(DB_ENGINE_ID).build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    // --- PaaS API v1: hosts ---
    //
    // The capacity picture the admin panel's host overview renders, as data: the memory
    // budget, what is booked against it and what each workload holds. ADMIN-ONLY -- a
    // host row exists on the operator panel alone, and the per-workload list is every
    // tenant's workload on that machine.

    public static final Endpoint<Object> API_V1_HOSTS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_hosts"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("hosts").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    public static final Endpoint<Object> API_V1_HOST = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_host"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("hosts").addDelimiter().addParameter(HOST_ID).build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    // --- Instance file manager, HTML lane (the Files tab posts here) ---

    /** Download one file from an instance volume, streamed whatever its size (FileDownloads). */
    public static final Endpoint<Object> INSTANCE_FILE_DOWNLOAD = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("instance_file_download"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("download").build())
        .requiresLogin()
        .rateLimit(INSTANCE_FILES_READ_LIMIT)
        .build();

    /** Every mutating file action of the Files tab (save, upload, mkdir, rename, delete). */
    public static final Endpoint<Object> INSTANCE_FILE_ACTION = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("instance_file_action"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("instances").addDelimiter().addParameter(INSTANCE_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("action").build())
        .requiresLogin()
        .rateLimit(INSTANCE_FILES_WRITE_LIMIT)
        .build();

    // --- A site's own files, HTML lane (the site's Files tab posts here; the same file manager as an app's) ---

    /** Download one of a site's own files, streamed like an app's. */
    public static final Endpoint<Object> SITE_FILE_DOWNLOAD = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("site_file_download"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("download").build())
        .requiresLogin()
        .rateLimit(INSTANCE_FILES_READ_LIMIT)
        .build();

    /** Every mutating file action of a site's Files tab (save, upload, mkdir, rename, delete). */
    public static final Endpoint<Object> SITE_FILE_ACTION = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("site_file_action"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("action").build())
        .requiresLogin()
        .rateLimit(INSTANCE_FILES_WRITE_LIMIT)
        .build();

    // --- A Borg backup's files, HTML lane (a backup's Files tab, board FO144 4d-4f) ---

    /** The backup a backup's file route names. */
    public static final ParameterDefinition<Integer> BACKUP_ID = ParameterDefinition.builder(Integer.class)
        .name("backupId")
        .stringResolver(Integer::parseInt)
        .build();

    /** Download one file of a backup, or one directory as a plain tar, streamed from its repository. */
    public static final Endpoint<Object> BACKUP_FILE_DOWNLOAD = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("backup_file_download"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("backups").addDelimiter().addParameter(BACKUP_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("download").build())
        .requiresLogin()
        .rateLimit(INSTANCE_FILES_READ_LIMIT)
        .build();

    /** A backup's Files tab's actions: read its list again, stop a download, restore one path here or as a copy. */
    public static final Endpoint<Object> BACKUP_FILE_ACTION = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("backup_file_action"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("backups").addDelimiter().addParameter(BACKUP_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("action").build())
        .requiresLogin()
        .rateLimit(INSTANCE_FILES_WRITE_LIMIT)
        .build();

    /**
     * The site's own files and folders under a typed path ({@code text}), a few at a time: the suggestions of a path a
     * site's settings name. The same reading gate as the site's Files tab; a refused or empty reading lists nothing.
     */
    public static final Endpoint<DataPage> SITE_FILE_SUGGESTIONS = Endpoint.<DataPage>builder()
        .identifier(HohenheimIds.id("site_file_suggestions"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("sites").addDelimiter().addParameter(SITE_ID)
            .addDelimiter().addStatic("files").addDelimiter().addStatic("suggestions").build())
        .query(MalformedQuery.ABSENT, PROVIDER_TEXT)
        .requiresLogin()
        .rateLimit(INSTANCE_FILES_READ_LIMIT)
        .build();

    // --- DNS records peer/automation API (znit_ bearer keys; the edit-forwarding
    //     channel other Hohenheim instances use to edit zones this instance owns, and the
    //     record API of any key whose owner may author records) ---
    //
    // AIDEV-NOTE: requiresLogin, never ADMIN_ACCESS, since 2026-11-19: a key that is no admin key
    // reaches these routes and its writes are judged by the TenantWrites record hooks (the
    // /manage gate), its reads scoped by TenantScopes (DnsRecordApiHandlers). An admin key -- every
    // peer's -- passes as an operator, exactly as before, and is never limited: DnsRecordApiHandlers registers the
    // resolver that lifts DNS_RECORD_API_LIMIT for it, so the limit binds every other key, per key.

    /** The DNS record API's budget per key (anonymous callers per address), shared by its four routes. */
    public static final RateLimitPolicy DNS_RECORD_API_LIMIT =
        RateLimitPolicy.of(60, Duration.ofMinutes(1))
            .keyBy(RateLimitPolicy.KeyBy.CREDENTIAL)
            .named("hh_dns_record_api");

    public static final Endpoint<Object> API_DNS_RECORDS = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_records"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter().addStatic("zones")
            .addDelimiter().addParameter(DNS_ORIGIN)
            .addDelimiter().addStatic("records").build())
        .requiresLogin()
        .rateLimit(DNS_RECORD_API_LIMIT)
        .build();

    /**
     * csrfExempt is safe: the handlers refuse non-API-key principals, so an ambient session cookie can never act here.
     */
    public static final Endpoint<Object> API_DNS_RECORD_CREATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_record_create"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter().addStatic("zones")
            .addDelimiter().addParameter(DNS_ORIGIN)
            .addDelimiter().addStatic("records").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(DNS_RECORD_API_LIMIT)
        .build();

    public static final Endpoint<Object> API_DNS_RECORD_UPDATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_record_update"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter().addStatic("zones")
            .addDelimiter().addParameter(DNS_ORIGIN)
            .addDelimiter().addStatic("records").addDelimiter().addParameter(DNS_RECORD_ID).build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(DNS_RECORD_API_LIMIT)
        .build();

    public static final Endpoint<Object> API_DNS_RECORD_DELETE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_record_delete"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter().addStatic("zones")
            .addDelimiter().addParameter(DNS_ORIGIN)
            .addDelimiter().addStatic("records").addDelimiter().addParameter(DNS_RECORD_ID)
            .addDelimiter().addStatic("delete").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(DNS_RECORD_API_LIMIT)
        .build();

    /**
     * A whole record set for a zone this instance owns, applied together or not at all: the path a peer forwards an
     * assistant's record set on its copy of the zone by. Admin keys only (a peer's), since the forwarding server and
     * person it names land in the zone's history; csrfExempt for the same reason as the record routes.
     */
    public static final Endpoint<Object> API_DNS_RECORDS_SET = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_records_set"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter().addStatic("zones")
            .addDelimiter().addParameter(DNS_ORIGIN)
            .addDelimiter().addStatic("set-records").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .build();

    /**
     * A zone's whole editable state, read by the server holding its copy before it takes the zone over: every record
     * row as stored (dynamic DNS digests, never tokens), its settings and the peers it links. Admin keys only.
     */
    public static final Endpoint<Object> API_DNS_ZONE_STATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_zone_state"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter().addStatic("zones")
            .addDelimiter().addParameter(DNS_ORIGIN)
            .addDelimiter().addStatic("state").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .build();

    /**
     * A zone this instance owns handed over to the peer holding its copy, which has just taken it: this side pulls
     * it from there, checks it, and becomes its copy. Admin keys only; csrfExempt as the record routes are.
     */
    public static final Endpoint<Object> API_DNS_ZONE_HAND_OVER = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_zone_hand_over"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter().addStatic("zones")
            .addDelimiter().addParameter(DNS_ORIGIN)
            .addDelimiter().addStatic("hand-over").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .build();

    /**
     * Transfer-key negotiation: the caller minted a TSIG key for the two of us and
     * installs its half here. SYMMETRIC -- every instance both calls and exposes it.
     *
     * csrfExempt is safe for the same reason as the record routes: the handler refuses
     * every principal that is not an API key, so an ambient session cookie can never
     * plant a transfer key.
     */
    public static final Endpoint<Object> API_DNS_PEER_KEY = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_peer_key"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter()
            .addStatic("peer-key").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .build();

    /**
     * The receiving half of a peer that mirrors every zone: the primary names the transfer key the two share and every
     * zone it is primary for, and this side keeps exactly those as secondary zones pulling from it. SYMMETRIC like
     * {@link #API_DNS_PEER_KEY}, and csrfExempt for the same reason: the handler refuses every principal that is not
     * an API key.
     */
    public static final Endpoint<Object> API_DNS_PEER_MIRROR = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_peer_mirror"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter()
            .addStatic("peer-mirror").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .build();

    /**
     * The add-only half of mirroring: a primary that lists this side as a secondary of ONE zone asks it to keep that
     * zone's copy, signed as a mirror request is, never removing any other copy. Its own route, never a mode of
     * {@link #API_DNS_PEER_MIRROR}: an older Hohenheim would read one origin there as the whole list and drop the
     * rest, where it answers this route 404. A {@code check} request only says whether the copy could be made.
     */
    public static final Endpoint<Object> API_DNS_PEER_MIRROR_ADD = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_dns_peer_mirror_add"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("dns").addDelimiter()
            .addStatic("peer-mirror-add").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .csrfExempt()
        .build();

    // --- Dynamic DNS (dyndns2 update protocol; public, token in HTTP Basic auth) ---
    // No requiresPermission: the token IS the credential, verified by the handler, so the
    // route authenticates itself and no login gate stands in front of it. That declaration
    // carries the CSRF exemption ddclient/routers need (GET, no cookie, no CSRF token).
    public static final Endpoint<Object> DYNDNS_UPDATE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("dyndns_update"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("nic").addDelimiter().addStatic("update").build())
        .authenticatesItself()
        .rateLimit(DYNDNS_LIMIT)
        .build();

    /**
     * A watched thing reports in by itself when its job is done: the token in HTTP Basic auth names it (ReportIns), as
     * a dyndns2 client presents its token, never in the path or query; GET for a cron line or a router, POST for
     * anything that only posts.
     */
    public static final Endpoint<Object> REPORT_IN = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("report_in"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("report-in").build())
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("report-in").build())
        .authenticatesItself()
        .rateLimit(REPORT_IN_LIMIT)
        .build();

    /** The code of the line that connects a computer to its place for backups. */
    public static final ParameterDefinition<String> CONNECT_CODE = ParameterDefinition.builder(String.class)
        .name("code").identifier(HohenheimIds.id("connect_code")).stringResolver(value -> value).build();

    /**
     * What the line of a place for backups fetches: a script, once. The code IS the credential, judged and spent by its
     * handler (ComputerConnectLinks), which answers a wrong one with a script that says so.
     */
    public static final Endpoint<Object> CONNECT_SCRIPT = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("connect_script"))
        .addRoute(EndpointRoute.statics(HttpMethod.GET, "connect").addDelimiter().addParameter(CONNECT_CODE).build())
        .authenticatesItself()
        .rateLimit(CONNECT_LIMIT)
        .build();

    /** That script hands the computer's public key over, with the claim it was given. */
    public static final Endpoint<Object> CONNECT_KEY = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("connect_key"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST).addStatic("connect").build())
        .authenticatesItself()
        .rateLimit(CONNECT_LIMIT)
        .build();

    // --- Health check ---
    /**
     * Unauthenticated liveness: the process booted and routing resolves. Served at the
     * conventional {@code /health} (what an uptime monitor and the deploy probes ask) AND at
     * {@code /api/health}. A liveness probe defines no credential, so the route authenticates
     * itself: neither path can ever answer with the login redirect a probe cannot tell from a
     * hang, nor with the setup redirect of an unseeded install.
     */
    public static final Endpoint<Object> HEALTH = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("health"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("health").build())
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("health").build())
        .authenticatesItself()
        .build();

    // --- TV page ---
    /** A TV link's token, the last segment of its address ({@code /tv/<token>}). */
    public static final ParameterDefinition<String> TV_TOKEN = ParameterDefinition.builder(String.class)
        .name("token").identifier(HohenheimIds.id("tv_token")).stringResolver(value -> value).build();

    /** Which picture the TV page draws: {@link #TV_MAP} the world map, anything else and nothing Activity. */
    public static final ParameterDefinition<String> TV_PICTURE = ParameterDefinition.builder(String.class)
        .name("picture").identifier(HohenheimIds.id("tv_picture")).stringResolver(value -> value).build();

    public static final String TV_MAP = "map";

    /**
     * The TV page: the live Activity picture, or the world map ({@link #TV_PICTURE}), for whoever holds a TV link,
     * signed in or not, with no panel around it.
     * The token IS the credential, judged by its handler (TrafficTvPage); a wrong, ended or expired one is not found.
     */
    public static final PageEndpoint TV_PAGE = Endpoint.pageBuilder()
        .identifier(HohenheimIds.id("traffic_tv"))
        .addRoute(EndpointRoute.statics(HttpMethod.GET, "tv").addDelimiter().addParameter(TV_TOKEN).build())
        .query(MalformedQuery.ABSENT, TV_PICTURE)
        .authenticatesItself()
        .cache(ResponseCachePolicy.noStore())
        .build();

    // --- A server's own screen ---
    /** A server screen link's token, the last segment of its address ({@code /screen/<token>}). */
    public static final ParameterDefinition<String> SCREEN_TOKEN = ParameterDefinition.builder(String.class)
        .name("token").identifier(HohenheimIds.id("screen_token")).stringResolver(value -> value).build();

    /**
     * The page a server's own screen opens: what its screen is chosen to show, for the kiosk browser holding the
     * server's screen link, signed in or not, with no panel around it. The token IS the credential, judged by its
     * handler (ServerScreenPages); a wrong, ended or expired one is not found.
     */
    public static final PageEndpoint SCREEN_PAGE = Endpoint.pageBuilder()
        .identifier(HohenheimIds.id("server_screen"))
        .addRoute(EndpointRoute.statics(HttpMethod.GET, "screen").addDelimiter().addParameter(SCREEN_TOKEN).build())
        .authenticatesItself()
        .cache(ResponseCachePolicy.noStore())
        .build();

    // --- Interactive terminals ---

    /** How often a live terminal session's per-record manage grant is re-checked (revoked = 1008). */
    public static final long TERMINAL_REVALIDATION_INTERVAL_MS = 15_000;

    // --- Instance console: a channel (HohenheimChannels.INSTANCE_CONSOLE); commands are the placed console operation ---

    /**
     * ONE interactive shell session inside an instance's workload: keystrokes up, terminal
     * output down, and a {@code {"type":"resize",...}} control frame for the geometry.
     *
     * Authorization is the handshake's requiresLogin plus the handler's per-record
     * {@code shell} check, revalidated mid-session (revoked = 1008). Deliberately its own
     * door rather than a mode of the console channel ({@code HohenheimChannels.INSTANCE_CONSOLE}): the console
     * attaches to the workload's OWN primary process and answers to {@code console}, this starts a new
     * program and answers to a different, elevated verb -- one door serving both would
     * make the wider door indistinguishable from the narrower one at the handshake.
     */
    public static final WebSocketEndpoint INSTANCE_SHELL = WebSocketEndpoint.builder()
        .identifier(HohenheimIds.id("instance_shell"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("ws").addDelimiter().addStatic("instance-shell")
            .addDelimiter().addParameter(INSTANCE_ID).build())
        .requiresLogin()
        .revalidateEvery(TERMINAL_REVALIDATION_INTERVAL_MS)
        .handler(session -> null) // Placeholder: set in HohenheimHandlers.init(), at the MODULES stage
        .build();

    /**
     * A VM's screen: zenit-kvm's binary screen protocol, fed by the VM's SPICE server (VmScreens). requiresLogin at
     * the handshake plus the per-record screen gate, asked again on every revalidation (revoked = 1008).
     */
    public static final WebSocketEndpoint VM_FRAMEBUFFER = WebSocketEndpoint.builder()
        .identifier(HohenheimIds.id("vm_framebuffer"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("ws").addDelimiter().addStatic("instance-framebuffer")
            .addDelimiter().addParameter(INSTANCE_ID).build())
        .requiresLogin()
        .revalidateEvery(TERMINAL_REVALIDATION_INTERVAL_MS)
        .handler(session -> null) // Placeholder: set in HohenheimHandlers.init(), at the MODULES stage
        .build();

    /**
     * A VM's live screen for a server's own screen showing it: watching only, admitted by the screen link its token
     * is (VmScreens), so a kiosk browser signed in to nothing opens it; ended when the link ends or the server's
     * screen no longer shows that app, at the next revalidation.
     */
    public static final WebSocketEndpoint SCREEN_FRAMEBUFFER = WebSocketEndpoint.builder()
        .identifier(HohenheimIds.id("screen_framebuffer"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("ws").addDelimiter().addStatic("screen-framebuffer")
            .addDelimiter().addParameter(SCREEN_TOKEN).addDelimiter().addParameter(INSTANCE_ID).build())
        .publiclyAccessible()
        .authorizesInBand()
        .revalidateEvery(TERMINAL_REVALIDATION_INTERVAL_MS)
        .handler(session -> null) // Placeholder: set in HohenheimHandlers.init(), at the MODULES stage
        .build();

    // --- Dev-tunnel registration (remote dev servers; a namespace token in band, or a person's key) ---

    /**
     * How often a registered tunnel's site/token/namespace authorization is
     * re-resolved (revoked = 1008).
     *
     * AIDEV-NOTE: the endpoint is deliberately DECLARED even though a token client's
     * handshake is anonymous. That connection authenticates IN BAND (the register frame's
     * token, DevTunnelServerHandler.handleRegister), so
     * WebSocketRevalidator.intervalFor's identity test -- requiresAuthorization or a
     * non-anonymous handshake principal -- is false there and would start NO
     * revalidator at all, leaving a rotated token, a disabled site or a deleted site
     * with a live tunnel forever. Declaring an interval is what reaches the handler's
     * revalidate() hook, which is where the in-band credential is re-checked.
     */
    public static final long DEV_TUNNEL_REVALIDATION_INTERVAL_MS = TERMINAL_REVALIDATION_INTERVAL_MS;

    public static final WebSocketEndpoint DEV_TUNNEL = WebSocketEndpoint.builder()
        .identifier(HohenheimIds.id("dev_tunnel"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("ws").addDelimiter().addStatic("dev-tunnel").build())
        .revalidateEvery(DEV_TUNNEL_REVALIDATION_INTERVAL_MS)
        // Two declared ways in, one endpoint: a client presenting nothing opens the socket anonymously and
        // authenticates IN BAND (the register frame's namespace token, DevTunnelServerHandler.handleRegister); a
        // client presenting a person's API key as its bearer header is signed in as that person at the upgrade (a
        // key that signs nobody in is refused 401), and the framework asks the key again on every revalidation.
        .publiclyAccessible()
        .bearerWhenPresented()
        .handler(session -> null) // Placeholder: set in HohenheimHandlers.init(), at the MODULES stage
        .build();

    // --- PaaS API v1: the caller's own dev namespace (DevNamespaceOperations through the pipeline) ---

    /** Makes the key owner's dev namespace when missing. csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_DEV_NAMESPACE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_dev_namespace"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("dev").addDelimiter().addStatic("namespace").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    /** The key owner's live dev names and the cap. */
    public static final Endpoint<Object> API_V1_DEV_NAMES = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_dev_names"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("dev").addDelimiter().addStatic("names").build())
        .requiresLogin()
        .rateLimit(PAAS_READ_LIMIT)
        .build();

    /** Releases one of the key owner's live dev names. csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_DEV_NAME_RELEASE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_dev_name_release"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("dev").addDelimiter().addStatic("names").addDelimiter().addStatic("release").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    /** Changes the key owner's dev handle. csrfExempt is safe: the handler refuses non-API-key principals. */
    public static final Endpoint<Object> API_V1_DEV_HANDLE = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("api_v1_dev_handle"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.POST)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter()
            .addStatic("dev").addDelimiter().addStatic("handle").build())
        .requiresLogin()
        .csrfExempt()
        .rateLimit(ROUTE_WRITE_LIMIT)
        .build();

    // The task sandboxes of an app, called with the app's own sandbox key (docs/paas-api.md, "Task sandboxes"). Every
    // route authenticates itself: the handler admits an app's sandbox key alone, and a key it cannot verify gets
    // SANDBOX_KEY_REFUSED in this surface's own shape. A sandbox of another app is not found, never forbidden.

    /** What every sandbox route answers a key it cannot verify (unknown, revoked, its app trashed). */
    public static final ErrorResponse SANDBOX_KEY_REFUSED = ErrorResponse.of(
        HohenheimRefusalReason.SANDBOX_KEY_REFUSED.status(), HohenheimRefusalReason.SANDBOX_KEY_REFUSED.code(),
        HohenheimRefusalReason.SANDBOX_KEY_REFUSED.message());

    public static final ParameterDefinition<Integer> SANDBOX_ID = ParameterDefinition.builder(Integer.class)
        .name("sandboxId")
        .stringResolver(Integer::parseInt)
        .build();

    /** One app's sandbox calls, counted per key: a command is a round trip, a file one more. */
    private static final RateLimitPolicy SANDBOX_LIMIT = RateLimitPolicy.of(240, Duration.ofMinutes(1))
        .keyBy(RateLimitPolicy.KeyBy.CREDENTIAL)
        .named("hh_sandbox");

    /**
     * The door kind every sandbox route joins: a listener of its own that serves the sandbox routes alone, to the app
     * networks of this server that hold a sandbox budget (SandboxDoor); the routes answer on the main port as well.
     */
    public static final Identifier SANDBOX_DOOR = HohenheimIds.id("sandbox_door");

    public static final Endpoint<Object> API_V1_SANDBOX_LIST = sandboxRoute("api_v1_sandbox_list", HttpMethod.GET,
        false, null);
    public static final Endpoint<Object> API_V1_SANDBOX_CREATE = sandboxRoute("api_v1_sandbox_create",
        HttpMethod.POST, false, null);
    public static final Endpoint<Object> API_V1_SANDBOX_READ = sandboxRoute("api_v1_sandbox_read", HttpMethod.GET,
        true, null);
    public static final Endpoint<Object> API_V1_SANDBOX_DESTROY = sandboxRoute("api_v1_sandbox_destroy",
        HttpMethod.DELETE, true, null);
    public static final Endpoint<Object> API_V1_SANDBOX_EXEC = sandboxRoute("api_v1_sandbox_exec", HttpMethod.POST,
        true, "exec");
    public static final Endpoint<Object> API_V1_SANDBOX_PUT = sandboxRoute("api_v1_sandbox_put", HttpMethod.POST,
        true, "files");
    public static final Endpoint<Object> API_V1_SANDBOX_GET = sandboxRoute("api_v1_sandbox_get", HttpMethod.GET,
        true, "files");
    public static final Endpoint<Object> API_V1_SANDBOX_START = sandboxRoute("api_v1_sandbox_start",
        HttpMethod.POST, true, "start");
    public static final Endpoint<Object> API_V1_SANDBOX_STOP = sandboxRoute("api_v1_sandbox_stop", HttpMethod.POST,
        true, "stop");
    public static final Endpoint<Object> API_V1_SANDBOX_FOLDERS = sandboxRoute("api_v1_sandbox_folders",
        HttpMethod.PUT, true, "folders");

    /** An app's own folder, by its code ({@code SF12}). */
    public static final ParameterDefinition<String> SANDBOX_FOLDER_ID = ParameterDefinition.builder(String.class)
        .name("folderId")
        .stringResolver(code -> code)
        .build();

    public static final Endpoint<Object> API_V1_SANDBOX_FOLDER_LIST = sandboxRoute("api_v1_sandbox_folder_list",
        HttpMethod.GET, "sandbox-folders", null, null);
    public static final Endpoint<Object> API_V1_SANDBOX_FOLDER_CREATE = sandboxRoute(
        "api_v1_sandbox_folder_create", HttpMethod.POST, "sandbox-folders", null, null);
    public static final Endpoint<Object> API_V1_SANDBOX_FOLDER_DESTROY = sandboxRoute(
        "api_v1_sandbox_folder_destroy", HttpMethod.DELETE, "sandbox-folders", SANDBOX_FOLDER_ID, null);

    /**
     * A sandbox route: {@code /api/v1/sandboxes}, then the sandbox's id and a verb.
     *
     * @param one  whether the path names one sandbox
     * @param verb the segment after the sandbox's id, null for none
     */
    private static @NonNull Endpoint<Object> sandboxRoute(@NonNull String id, @NonNull HttpMethod method, boolean one,
                                                          @Nullable String verb) {
        return sandboxRoute(id, method, "sandboxes", one ? SANDBOX_ID : null, verb);
    }

    /**
     * THE declaration of a route of the sandbox door: {@code /api/v1/<collection>}, then the parameter naming one of
     * its members and a verb.
     *
     * @param one  the parameter naming one member, null for the whole collection
     * @param verb the segment after the member, null for none
     */
    private static @NonNull Endpoint<Object> sandboxRoute(@NonNull String id, @NonNull HttpMethod method,
                                                          @NonNull String collection,
                                                          @Nullable ParameterDefinition<?> one, @Nullable String verb) {
        EndpointRoute.Builder path = EndpointRoute.builder().setMethod(method)
            .addStatic("api").addDelimiter().addStatic("v1").addDelimiter().addStatic(collection);
        if (one != null) {
            path.addDelimiter().addParameter(one);
        }
        if (verb != null) {
            path.addDelimiter().addStatic(verb);
        }
        return Endpoint.<Object>builder()
            .identifier(HohenheimIds.id(id))
            .addRoute(path.build())
            .authenticatesItself()
            .refusesUnverifiedKeysWith(SANDBOX_KEY_REFUSED)
            .servedAtDoor(SANDBOX_DOOR)
            .cache(ResponseCachePolicy.noStore())
            .rateLimit(SANDBOX_LIMIT)
            .build();
    }

    /** A storage record's id, in the path of its own downloads. */
    public static final ParameterDefinition<Integer> BACKUP_TARGET_ID = ParameterDefinition.builder(Integer.class)
        .name("backupTargetId")
        .stringResolver(Integer::parseInt)
        .build();

    /**
     * A Borg storage's sheet: the address, the server's key, the passphrase, the repository key and the plain Borg
     * commands that open it, as one text file a person keeps off both machines (board FO144 3b).
     *
     * AIDEV-NOTE: the body IS a credential, so interactive only (the CERTIFICATES_DOWNLOAD question): no API key reads
     * it, and no assistant tool reaches it. Every download is recorded on the storage as a reveal.
     */
    public static final Endpoint<Object> BORG_SHEET_DOWNLOAD = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("borg_sheet_download"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic(HohenheimSlugs.ADMIN).addDelimiter().addStatic(HohenheimSlugs.BACKUP_TARGETS).addDelimiter()
            .addParameter(BACKUP_TARGET_ID).addDelimiter().addStatic("borg-sheet").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .requiresInteractiveLogin()
        .cache(ResponseCachePolicy.noStore())
        .rateLimit(DOWNLOAD_LIMIT)
        .build();

    /**
     * This server's recovery sheet as one text file, its storage's keys in it, which a person keeps outside the server.
     *
     * AIDEV-NOTE: the body IS a credential: interactive only, as BORG_SHEET_DOWNLOAD, each key recorded as shown.
     */
    public static final Endpoint<Object> RECOVERY_SHEET_DOWNLOAD = Endpoint.<Object>builder()
        .identifier(HohenheimIds.id("recovery_sheet_download"))
        .addRoute(EndpointRoute.builder().setMethod(HttpMethod.GET)
            .addStatic(HohenheimSlugs.ADMIN).addDelimiter().addStatic("recovery-sheet.txt").build())
        .requiresPermission(HohenheimSources.ADMIN_ACCESS)
        .requiresInteractiveLogin()
        .cache(ResponseCachePolicy.noStore())
        .rateLimit(DOWNLOAD_LIMIT)
        .build();

    public static void init() {
        // Static fields are initialized when this method is called
    }
}
