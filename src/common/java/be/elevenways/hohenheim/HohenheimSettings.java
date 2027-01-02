package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.i18n.wording.ByteUnit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import java.util.Objects;
import be.elevenways.zenit.auth.ProteusSignInSettings;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.protoblast.common.http.DefaultPorts;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.MicrocopyKey;
import be.elevenways.zenit.common.setting.SettingDefinition;
import be.elevenways.zenit.common.setting.SettingGroup;
import be.elevenways.zenit.common.setting.SettingsRule;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.zenit.common.validation.PathKind;
import be.elevenways.zenit.common.validation.PrivateNetworkOptIn;
import be.elevenways.zenit.common.validation.PrivateNetworkOptIn.Consumer;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.site.UnknownHostAnswer;
import be.elevenways.zenit.common.edit.Select;
import be.elevenways.zenit.common.validation.UrlPolicy;
import be.elevenways.hohenheim.net.Hostnames;
import be.elevenways.hohenheim.security.CountryRules;
import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.net.IpLiterals;
import be.elevenways.hohenheim.net.LegacyIpSpellings;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.protoblast.common.net.IpRanges;
import be.elevenways.zenit.traffic.common.TrafficSettings;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * All Hohenheim configuration settings, organized by group.
 */
@BlastAutoLoad(loadInnerClasses = true)
public class HohenheimSettings {

    // AIDEV-NOTE: every value is read through Zenit.SETTINGS_VALUES, the one context the default
    // chain loads: hohenheim.* in settings/local.dry, or ZENIT__HOHENHEIM__* in the environment.
    // The retired settings/hohenheim.dry is adopted into local.dry and HOHENHEIM__* refused
    // (HohenheimRetiredNames).
    // Hohenheim's own settings are the ordinary admin tier's; the operator-trusted ones ask ADMIN_SYSTEM themselves.
    public static final SettingGroup HOHENHEIM = Zenit.SETTINGS.createGroup("hohenheim")
        .readPermission(HohenheimSources.ADMIN_ACCESS)
        .writePermission(HohenheimSources.ADMIN_ACCESS)
        .label(Microcopy.of("settings.hohenheim.label"))
        .icon("sliders");

    /** @return the configured value, or the setting's own default when it is unset or not positive */
    public static int positiveOrDefault(@NonNull SettingDefinition<Integer> setting) {
        Integer configured = Zenit.SETTINGS_VALUES.getValue(setting);
        return configured != null && configured > 0 ? configured : Objects.requireNonNull(setting.getDefaultValue());
    }

    /** @return {@link #positiveOrDefault} of a megabyte setting, in bytes */
    public static long positiveMbAsBytes(@NonNull SettingDefinition<Integer> setting) {
        return ByteUnit.MEGABYTE.bytes(positiveOrDefault(setting));
    }

    /** @return whether the switch is on; an unset value counts as off */
    public static boolean isOn(@NonNull SettingDefinition<Boolean> setting) {
        return Boolean.TRUE.equals(Zenit.SETTINGS_VALUES.getValue(setting));
    }

    // Nested groups below are force-loaded at compile time via @BlastAutoLoad
    // (loadInnerClasses=true): Protoblast's Gradle plugin emits a reference to
    // each into the generated BlastAutoLoadInit, fired on first Blast use. No
    // per-group boilerplate here; adding a group is enough.

    // --- Proxy ---
    public abstract class Proxy {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("proxy")
            .label(Microcopy.of("settings.hohenheim.proxy.label"))
            .describe(Microcopy.of("settings.hohenheim.proxy.help"))
            .icon("route");

        public static final SettingDefinition<Integer> HTTP_PORT = GROUP.buildSetting("http_port", Integer.class)
            .hostOnly()
            .defaultValue(DefaultPorts.of("http"))
            .description("HTTP proxy listen port")
            .restartRequired()
            .build();

        public static final SettingDefinition<String> HTTP_SOCKET_PATH = GROUP.buildSetting("http_socket_path",
                String.class)
            .hostOnly()
            .filesystemPath(HohenheimPaths.SERVER_FILES, PathKind.ANY)
            .description("Optional Unix socket path for the HTTP proxy instead of a public TCP listener. "
                + "The socket bridges to a loopback TCP port, so on a multi-user host any local account "
                + "can still reach the proxy via 127.0.0.1 regardless of the socket permissions. "
                + "A Unix-socket client has no IP address, so every request counts as 127.0.0.1 unless "
                + "the fronting proxy authenticates with X-Hohenheim-Key and forwards the client in "
                + "X-Real-IP; the listener refuses to start until proxy.trusted_proxy_keys is configured")
            .restartRequired()
            .build();

        public static final SettingDefinition<String> HTTP_SOCKET_PERMISSIONS =
                GROUP.buildSetting("http_socket_permissions", String.class)
            .hostOnly()
            .defaultValue("0660")
            .description("Octal permissions applied to the HTTP proxy Unix socket (limits socket access only, "
                + "not the internal loopback port)")
            .restartRequired()
            .build();

        public static final SettingDefinition<Integer> HTTPS_PORT = GROUP.buildSetting("https_port", Integer.class)
            .hostOnly()
            .defaultValue(DefaultPorts.of("https"))
            .description("HTTPS proxy listen port")
            .restartRequired()
            .build();

        public static final SettingDefinition<Integer> CONNECTION_PROLOGUE_TIMEOUT_SECONDS = GROUP
            .buildSetting("connection_prologue_timeout_seconds", Integer.class)
            .defaultValue(5)
            .suffix("s")
            .description("Maximum time a public connection may take to send everything Hohenheim must "
                + "read before routing it: an optional PROXY v2 header, plus the TLS ClientHello on "
                + "the HTTPS port")
            .restartRequired()
            .build();

        public static final SettingDefinition<List<String>> PROXY_PROTOCOL_TRUSTED_SOURCES = GROUP
            .buildStringListSetting("proxy_protocol_trusted_sources")
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .defaultValue(List.of())
            .coercer(Proxy::coerceIpNetworks)
            .description("IP addresses and CIDR ranges allowed to supply an inbound PROXY protocol v2 header "
                + "on either public port. A non-empty list also moves the plain HTTP listener behind "
                + "the shared ingress front. Direct clients remain supported; an untrusted header is rejected")
            .build();

        private static SettingDefinition.CoercionResult<List<String>> coerceIpNetworks(Object raw) {
            if (!(raw instanceof List<?> list)) {
                return SettingDefinition.CoercionResult.rejected();
            }
            ArrayList<String> result = new ArrayList<>();
            for (Object item : list) {
                // A spelling only the retired lax parser read (010.0.0.1) is stored in production
                // files; it coerces to the address it always meant.
                String value = item instanceof String text ? LegacyIpSpellings.canonicalZonelessNetwork(text) : null;
                if (value == null || !IpLiterals.isNetwork(value)) {
                    return SettingDefinition.CoercionResult.rejected();
                }
                result.add(value);
            }
            return SettingDefinition.CoercionResult.accepted(List.copyOf(result));
        }

        public static final SettingDefinition<Integer> MAX_PENDING_CONNECTIONS = GROUP
            .buildSetting("max_pending_connections", Integer.class)
            .defaultValue(1024)
            .description("Maximum simultaneous connections per public listener that have not finished their "
                + "prologue; excess connections are closed immediately to bound slow-client memory "
                + "and file-descriptor use")
            .restartRequired()
            .build();

        public static final SettingDefinition<Integer> MAX_PUBLIC_CONNECTIONS = GROUP
            .buildSetting("max_public_connections", Integer.class)
            .defaultValue(10_000)
            .description("Maximum simultaneous client connections accepted by each public listener")
            .restartRequired()
            .build();

        /**
         * What the proxy answers for a hostname no site serves (npmplus's "default site"); each answer names the
         * setting holding its target ({@link UnknownHostAnswer#target}).
         */
        public static final SettingDefinition<String> UNKNOWN_HOSTS = GROUP.buildSetting("unknown_hosts",
                String.class)
            .defaultValue(UnknownHostAnswer.NOT_FOUND.storageKey())
            .choices(UnknownHostAnswer.values())
            .presentation(Select.Presentation.CARDS)
            .description("What the proxy answers for a hostname no site serves")
            .build();

        // AIDEV-NOTE: host-only until the unknown-host answer: an operator may already point an address site at any
        // loopback or LAN backend (TenantWrites.PROXY_UPSTREAM_BASE), so forwarding unknown names there is the same
        // power, kept on the operator-trusted ADMIN_SYSTEM tier. It was proxy.fallback_address, whose mere presence
        // forwarded unknown hosts; HohenheimRetiredNames moves that key here and writes unknown_hosts: forward beside
        // it, once, so such an install keeps forwarding (a key that kept its name would imply it on every boot).
        public static final SettingDefinition<String> UNKNOWN_HOSTS_FORWARD = GROUP
            .buildSetting("unknown_hosts_forward", String.class)
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .coercer(Proxy::coerceHttpUrl)
            .description("Address requests for an unknown hostname are forwarded to, when the answer is Forward")
            .build();

        public static final SettingDefinition<String> UNKNOWN_HOSTS_REDIRECT = GROUP
            .buildSetting("unknown_hosts_redirect", String.class)
            .coercer(Proxy::coerceHttpUrl)
            .description("URL an unknown hostname is redirected to, when the answer is Redirect")
            .build();

        public static final SettingDefinition<String> UNKNOWN_HOSTS_SITE = GROUP
            .buildSetting("unknown_hosts_site", String.class)
            // A pick over the sites the editor may read; a slug no site carries is refused, and a stored slug whose
            // site is gone shows as invalid (the proxy then answers the 404 page).
            .references(SiteModel.MODEL_ID, SiteModel.SLUG)
            .description("Site an unknown hostname is served, when the answer is One of your sites")
            .build();

        private static final MicrocopyKey UNKNOWN_HOSTS_TARGET_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Proxy.class, "setting_unknown_hosts_target");

        /** The chosen answer has its target: an address to forward to, a URL to redirect to or a site to serve. */
        public static final SettingsRule UNKNOWN_HOSTS_TARGET =
            SettingsRule.named("hohenheim_proxy_unknown_hosts_target")
                .reads(UNKNOWN_HOSTS, UNKNOWN_HOSTS_FORWARD, UNKNOWN_HOSTS_REDIRECT, UNKNOWN_HOSTS_SITE)
                .check(proposed -> {
                    UnknownHostAnswer answer = UnknownHostAnswer.fromKeyOrDefault(proposed.get(UNKNOWN_HOSTS));
                    SettingDefinition<String> target = answer.target();
                    String value = target == null ? null : proposed.get(target);
                    return target == null || (value != null && !value.isBlank()) ? null
                        : "proxy.unknown_hosts is " + answer.storageKey() + " but proxy." + target.getName()
                            + " is empty";
                })
                .says(UNKNOWN_HOSTS_TARGET_WORDS.copy())
                .addTo(Zenit.SETTINGS_VALUES);

        /** A blank value (unset), or an absolute http(s) URL with a host and no credentials. */
        private static SettingDefinition.CoercionResult<String> coerceHttpUrl(Object raw) {
            if (!(raw instanceof String text)) {
                return SettingDefinition.CoercionResult.rejected();
            }
            String trimmed = text.trim();
            return trimmed.isEmpty() || UrlPolicy.DEFAULT.test(trimmed)
                ? SettingDefinition.CoercionResult.accepted(trimmed) : SettingDefinition.CoercionResult.rejected();
        }

        public static final SettingDefinition<Boolean> FORCE_HTTPS = GROUP.buildSetting("force_https", Boolean.class)
            .defaultValue(true)
            .description("Send visitors to HTTPS on every address with a working certificate")
            .build();

        public static final SettingDefinition<String> IPV6_ADDRESS = GROUP.buildSetting("ipv6_address", String.class)
            .hostOnly()
            .description("Optional IPv6 address for dedicated proxy listeners")
            .restartRequired()
            .build();

        private static final MicrocopyKey IPV6_ADDRESS_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Proxy.class, "setting_ipv6_address");

        /**
         * Unset, or one IPv6 address ({@link IpLiterals#isDedicatedIpv6}) the proxy binds beside its IPv4-only
         * wildcard; the "::" wildcard would collide with it, and unset already serves every IPv6 address.
         */
        public static final SettingsRule IPV6_ADDRESS_DEDICATED =
            SettingsRule.named("hohenheim_proxy_ipv6_address")
                .reads(IPV6_ADDRESS)
                .check(proposed -> {
                    String address = proposed.get(IPV6_ADDRESS);
                    return address == null || address.isBlank() || IpLiterals.isDedicatedIpv6(address.trim()) ? null
                        : "proxy.ipv6_address is " + address + "; it must be one IPv6 address, never the :: wildcard"
                            + " or an IPv4 or IPv4-mapped address";
                })
                .says(IPV6_ADDRESS_WORDS.copy())
                .addTo(Zenit.SETTINGS_VALUES);

        public static final SettingDefinition<String> NOT_FOUND_MESSAGE = GROUP.buildSetting("not_found_message",
                String.class)
            .inputName("unknown_hosts_message")
            .defaultValue("")
            .description("Error message for unmatched domains. Leave blank for the "
                + "localized default; a value here is the operator's own copy and is "
                + "shown to every visitor in every language")
            .multiline()
            .build();

        public static final SettingDefinition<String> UNREACHABLE_MESSAGE = GROUP.buildSetting("unreachable_message",
                String.class)
            .defaultValue("")
            .description("Error message for unreachable upstreams. Leave blank for the "
                + "localized default; a value here is the operator's own copy and is "
                + "shown to every visitor in every language")
            .multiline()
            .build();

        // AIDEV-NOTE: proxy.first_port (the managed-child-process window) was removed with the
        // host-user process lane it served. A settings file that still carries the key keeps
        // loading: SettingsContext drops an undeclared key with an UNKNOWN_KEY slog.

        public static final SettingDefinition<List<String>> TRUSTED_PROXY_KEYS = GROUP
            .buildStringListSetting("trusted_proxy_keys")
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .defaultValue(List.of())
            .description("X-Hohenheim-Key values accepted from trusted upstream HTTP proxies")
            .secret()
            .coercer(Proxy::coerceTrustedProxyKeys)
            .build();

        private static SettingDefinition.CoercionResult<List<String>> coerceTrustedProxyKeys(Object raw) {
            if (raw instanceof List<?> list) {
                List<String> values = new ArrayList<>(list.size());
                for (Object item : list) {
                    if (!(item instanceof String string)) {
                        return SettingDefinition.CoercionResult.rejected();
                    }
                    values.add(string);
                }
                return SettingDefinition.CoercionResult.accepted(List.copyOf(values));
            }
            if (raw instanceof String legacy) {
                if (legacy.isBlank()) return SettingDefinition.CoercionResult.accepted(List.of());
                return SettingDefinition.CoercionResult.accepted(Arrays.stream(legacy.split(","))
                    .map(String::trim)
                    .filter(value -> !value.isEmpty())
                    .toList());
            }
            return SettingDefinition.CoercionResult.rejected();
        }
    }

    // --- Install roles ---
    // AIDEV-NOTE: restartRequired is ADVISORY metadata (a UI banner, nothing
    // enforces it at runtime). What makes these flags behave consistently is
    // that the server reads them ONCE at boot into the HohenheimRoles snapshot
    // (captured by HohenheimSettingsBoot.load) and every gate reads the
    // snapshot, never the live setting. A live edit therefore changes nothing
    // until the restart the banner asks for.
    public abstract class Roles {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("roles")
            .label(Microcopy.of("settings.hohenheim.roles.label"))
            .describe(Microcopy.of("settings.hohenheim.roles.help"))
            .icon("server")
            .hostOnly();

        public static final SettingDefinition<Boolean> PROXY = GROUP.buildSetting("proxy", Boolean.class)
            .defaultValue(true)
            .description("Run the reverse proxy: public listeners, sites, domains, certificates "
                + "and access lists")
            .restartRequired()
            .build();

        public static final SettingDefinition<Boolean> DNS = GROUP.buildSetting("dns", Boolean.class)
            .defaultValue(true)
            .description("Run the DNS subsystem: zone store, federation and the authoritative "
                + "server (the listener itself still requires dns.enabled)")
            .restartRequired()
            .build();

        public static final SettingDefinition<Boolean> FIREWALL = GROUP.buildSetting("firewall", Boolean.class)
            .defaultValue(true)
            .description("Run ban enforcement and spamservice reputation; nftables stays behind "
                + "security.nftables_enabled")
            .restartRequired()
            .build();

        public static final SettingDefinition<Boolean> STACKS = GROUP.buildSetting("stacks", Boolean.class)
            .defaultValue(true)
            .description("Run managed Docker stacks; requires a reachable Docker daemon, which "
                + "is probed loudly at boot")
            .restartRequired()
            .build();

        public static final SettingDefinition<Boolean> DATABASES = GROUP.buildSetting("databases", Boolean.class)
            .defaultValue(true)
            .description("Run managed databases: provisioning, backups and the site database links")
            .restartRequired()
            .build();

        public static final SettingDefinition<Boolean> INSTANCES = GROUP.buildSetting("instances", Boolean.class)
            .defaultValue(true)
            .description("Run managed instances (the instance tier): tenant runtime units via "
                + "the instance drivers; requires a reachable Docker daemon, probed loudly at boot")
            .restartRequired()
            .build();
    }

    // --- SSL/TLS ---
    public abstract class Ssl {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("ssl")
            .label(Microcopy.of("settings.hohenheim.ssl.label"))
            .describe(Microcopy.of("settings.hohenheim.ssl.help"))
            .icon("lock");

        public static final SettingDefinition<Boolean> LETSENCRYPT_ENABLED = GROUP.buildSetting("letsencrypt_enabled",
                Boolean.class)
            .inputName("lets_encrypt_enabled")
            .defaultValue(true)
            .description("Enable automatic Let's Encrypt certificates")
            .build();

        public static final SettingDefinition<String> LETSENCRYPT_EMAIL = GROUP.buildSetting("letsencrypt_email",
                String.class)
            .inputName("lets_encrypt_email")
            .description("Email address for Let's Encrypt account")
            .build();

        public static final SettingDefinition<Boolean> LETSENCRYPT_STAGING = GROUP.buildSetting("letsencrypt_staging",
                Boolean.class)
            .inputName("lets_encrypt_staging")
            .defaultValue(false)
            .description("Use Let's Encrypt staging server")
            .build();

        /**
         * The ACME directory to order from; blank means Let's Encrypt (staging when
         * {@link #LETSENCRYPT_STAGING} is on).
         *
         * AIDEV-NOTE: this exists because the directory used to be a hardcoded
         * {@code acme://letsencrypt.org} in AcmeService.ensureAccount, which made an
         * internal ACME CA (step-ca, an enterprise CA, a Pebble in CI) unreachable at any
         * amount of configuration -- and made every test of issuance either impossible or
         * a request to the real Let's Encrypt. One setting serves both.
         */
        public static final SettingDefinition<String> ACME_DIRECTORY_URL = GROUP
            .buildSetting("acme_directory_url", String.class)
            .hostOnly()
            .description("ACME directory URL of the certificate authority; empty uses "
                + "Let's Encrypt (production or staging per the staging switch)")
            .build();

        public static final SettingDefinition<String> DNS_HOOK_COMMAND = GROUP.buildSetting("dns_hook_command",
                String.class)
            .hostOnly()
            .description("Executable DNS-01 hook; called as: command present|cleanup record-name record-value")
            .restartRequired()
            .build();

        public static final SettingDefinition<Integer> DNS_PROPAGATION_SECONDS =
                GROUP.buildSetting("dns_propagation_seconds", Integer.class)
            .defaultValue(30)
            .suffix("s")
            .description("Seconds to wait after publishing DNS-01 TXT records")
            .build();
    }

    // --- Authoritative DNS ---
    public abstract class Dns {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("dns")
            .label(Microcopy.of("settings.hohenheim.dns.label"))
            .describe(Microcopy.of("settings.hohenheim.dns.help"))
            .icon("sitemap");

        public static final SettingDefinition<Boolean> ENABLED = GROUP.buildSetting("enabled", Boolean.class)
            .hostOnly()
            .defaultValue(false)
            .description("Serve the configured DNS zones authoritatively on UDP and TCP. "
                + "The registrar must delegate each zone to this server before answers matter, "
                + "and production delegations need at least two name servers")
            .restartRequired()
            .build();

        public static final SettingDefinition<String> BIND_ADDRESS = GROUP.buildSetting("bind_address", String.class)
            .hostOnly()
            .defaultValue("0.0.0.0")
            .description("Address the public DNS listeners bind to; 0.0.0.0 is every address of this server, which is"
                + " refused where another program (systemd-resolved, Incus's dnsmasq) already holds the port on one"
                + " of them: then name this server's public address. A refused bind leaves the listeners down and"
                + " says why; nothing else is tried")
            .restartRequired()
            .build();

        public static final SettingDefinition<Integer> PORT = GROUP.buildSetting("port", Integer.class)
            .hostOnly()
            .defaultValue(53)
            .description("DNS listen port (UDP and TCP); port 53 usually needs elevated privileges "
                + "or a capability like CAP_NET_BIND_SERVICE")
            .restartRequired()
            .build();

        public static final SettingDefinition<String> FEDERATION_NAME = GROUP
            .buildSetting("federation_name", String.class)
            .description("The name this instance announces to a DNS peer when it negotiates a "
                + "shared transfer key; it becomes half of the TSIG key name and the peer row "
                + "the other side creates. Blank uses the system hostname")
            .build();

        public static final SettingDefinition<List<String>> NAMESERVERS = GROUP
            .buildStringListSetting("nameservers")
            .defaultValue(List.of())
            .coercer(Dns::coerceNameservers)
            .description("The nameserver hostnames this controller publishes for the zones it is "
                + "primary for (ns1.example.be, ns2.example.be). A new primary zone gets one apex "
                + "NS record per name, a zone-file import replaces the file's apex NS set with them "
                + "unless told to keep it, and the delegation check reports an apex NS set that "
                + "disagrees with them. Each name is listed once; a registrar that wants two names "
                + "for one host needs two names here")
            .build();

        /** Lowercased, root-dot stripped, deduplicated hostnames of at least two labels. */
        private static SettingDefinition.CoercionResult<List<String>> coerceNameservers(Object raw) {
            if (!(raw instanceof List<?> list)) {
                return SettingDefinition.CoercionResult.rejected();
            }
            ArrayList<String> result = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof String value)) {
                    return SettingDefinition.CoercionResult.rejected();
                }
                String name = Hostnames.stripTrailingDots(BlastString.lower(value.trim()));
                if (name.isEmpty()) {
                    continue;
                }
                // AIDEV-NOTE: Hostnames' one grammar, never a Pattern field: this class is common, and a regex
                // compiled in its static init was translated by TeaVM on every browser page load.
                if (!Hostnames.isValidHostname(name)) {
                    return SettingDefinition.CoercionResult.rejected();
                }
                if (!result.contains(name)) {
                    result.add(name);
                }
            }
            return SettingDefinition.CoercionResult.accepted(List.copyOf(result));
        }

        public static final SettingDefinition<Integer> RATE_LIMIT_PER_SECOND = GROUP
            .buildSetting("rate_limit_per_second", Integer.class)
            .defaultValue(20)
            .suffix("req/s")
            .description("Response-rate-limit per client network and query over UDP, the standard "
                + "mitigation against DNS reflection abuse. Every second limited response is answered "
                + "truncated so legitimate clients retry over TCP (never limited). 0 disables")
            .build();

        /**
         * Explicit operator opt-in for DNS peers whose Hohenheim answers on a private network; without it the
         * edit-forwarding channel reaches the public internet only. Declared without a label, like the Proteus one.
         */
        public static final Consumer PEER_ALLOW_PRIVATE_NETWORKS = PrivateNetworkOptIn.consumer(
            HohenheimIds.id("dns_peer_private_networks"), "hohenheim.dns.peer_allow_private_networks");

        /**
         * How often a server reports its own address for each name it keeps current (DynamicDnsClient); the client
         * never reports more often than {@code DynamicDnsClient.FLOOR}, whatever is set here.
         */
        public static final SettingDefinition<Integer> DYNAMIC_DNS_INTERVAL_MINUTES = GROUP
            .buildSetting("dynamic_dns_interval_minutes", Integer.class)
            .defaultValue(5)
            .label("Dynamic DNS report interval")
            .suffix("min")
            .description("How often this server reports its own address for each name it keeps current (minimum 5:"
                + " an update address may block a name that reports an unchanged address too often). A report that"
                + " is not confirmed is tried again sooner, with a growing wait")
            .build();
    }

    // --- Logging ---
    // Note: the admin UI listens on Zenit's ServerSettings.Network.PORT.
    // The previous HohenheimSettings.Admin.PORT was displayed in the UI but
    // wired to nothing, so it was removed to avoid misleading operators.
    public abstract class Logging {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("logging")
            .label(Microcopy.of("settings.hohenheim.logging.label"))
            .describe(Microcopy.of("settings.hohenheim.logging.help"))
            .icon("align-left");

        public static final SettingDefinition<Boolean> ACCESS_TO_FILE = GROUP.buildSetting("access_to_file",
                Boolean.class)
            .defaultValue(true)
            .description("Log access requests to file")
            .build();

        public static final SettingDefinition<String> ACCESS_PATH = GROUP.buildSetting("access_path", String.class)
            .hostOnly()
            .defaultValue("/var/log/hohenheim/access.log")
            .filesystemPath(HohenheimPaths.SERVER_FILES, PathKind.FILE)
            .description("Access log file path")
            .build();

        public static final SettingDefinition<Boolean> DOMAIN_MISSES_TO_FILE =
                GROUP.buildSetting("domain_misses_to_file", Boolean.class)
            .inputName("hostname_misses_to_file")
            .defaultValue(true)
            .description("Log suspicious unknown-domain requests to a file for fail2ban")
            .build();

        public static final SettingDefinition<String> DOMAIN_MISSES_PATH = GROUP.buildSetting("domain_misses_path",
                String.class)
            .hostOnly()
            .defaultValue("/var/log/hohenheim/domain-misses.log")
            .filesystemPath(HohenheimPaths.SERVER_FILES, PathKind.FILE)
            .description("Domain-miss log file path (the fail2ban jail's logpath)")
            .build();

        /**
         * Days of the access log and the hostname-miss log kept: each rotates at the office day's change, and a day
         * older than this is deleted; 0 or less keeps every day.
         */
        public static final SettingDefinition<Integer> KEEP_DAYS = GROUP.buildSetting("keep_days", Integer.class)
            .defaultValue(90)
            .suffix("d")
            .description("Days of the access log and the hostname-miss log kept; a day older than this is deleted, "
                + "0 or less keeps every day")
            .build();
    }

    // --- Traffic ---
    // The totals the proxy and the DNS server count, kept in files under the data path; zenit-traffic names the
    // settings and their defaults, this group places them beside the logging under the admin tier.
    public abstract class Traffic {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("traffic")
            .label(Microcopy.of("settings.hohenheim.traffic.label"))
            .describe(Microcopy.of("settings.hohenheim.traffic.help"))
            .icon("chart-line");

        public static final TrafficSettings SETTINGS = TrafficSettings.declare(GROUP);

        /**
         * Whether every host this Hohenheim runs apps on counts where each app's outgoing connections go.
         *
         * AIDEV-NOTE: one switch for every host, read live: the isolation sweep brings each host's kernel in line
         * within its five minutes, adding the accounting chains or removing every one, and the reader lists no host
         * while it is off. No column per host: a host that should differ is a decision not made yet.
         */
        public static final SettingDefinition<Boolean> RECORD_DESTINATIONS = GROUP
            .buildSetting("record_destinations", Boolean.class)
            .defaultValue(true)
            .description("Count where each app's outgoing connections go: address, port, protocol, bytes and"
                + " connections; content is never read")
            .build();
    }

    // --- Storage ---
    public abstract class Storage {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("storage")
            .label(Microcopy.of("settings.hohenheim.storage.label"))
            .describe(Microcopy.of("settings.hohenheim.storage.help"))
            .icon("folder");

        public static final SettingDefinition<String> DATA_PATH = GROUP.buildSetting("data_path", String.class)
            .hostOnly()
            .defaultValue("data")
            .filesystemPath(HohenheimPaths.SERVER_FILES, PathKind.DIRECTORY)
            .description("Base directory for persistent data (git repos, etc.)")
            .restartRequired()
            .build();

        /**
         * The directory on the HOST that carries instance volumes; blank derives it from
         * {@link #DATA_PATH}.
         *
         * AIDEV-NOTE: a SEPARATE setting because the two paths answer to different
         * machines. {@code data_path} is the controller's own directory (it holds the
         * per-host ssh identity store, the checkouts, the sqlite database); the volume root
         * is a path on the machine the workload runs on, and for an ssh-managed host those
         * are different filesystems entirely. Deriving one from the other made a
         * remote-host volume root also the place the controller tried to write its ssh
         * keys, which fails as "cannot create the host ssh store" -- a message about
         * volumes nobody would read as one.
         */
        public static final SettingDefinition<String> VOLUME_ROOT = GROUP
            .buildSetting("volume_root", String.class)
            .hostOnly()
            .description("Directory on the workload HOST that carries instance volumes; "
                + "empty derives it from the data path. Set it when the controller and "
                + "its hosts do not share a filesystem")
            .restartRequired()
            .build();

        private static final MicrocopyKey VOLUME_ROOT_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Storage.class, "setting_volume_root");

        /**
         * Unset, or an absolute path: the root is a place on a workload host, where no working directory could
         * resolve a relative one, and Docker refuses a relative bind source outright.
         */
        public static final SettingsRule VOLUME_ROOT_ABSOLUTE =
            SettingsRule.named("hohenheim_storage_volume_root")
                .reads(VOLUME_ROOT)
                .check(proposed -> {
                    String root = proposed.get(VOLUME_ROOT);
                    return root == null || root.isBlank() || root.strip().startsWith("/") ? null
                        : "storage.volume_root is " + root + "; it must be an absolute path";
                })
                .says(VOLUME_ROOT_WORDS.copy())
                .addTo(Zenit.SETTINGS_VALUES);

        /**
         * First host uid a workspace maps to; the workspace's uid is this plus the
         * instance id.
         *
         * AIDEV-NOTE: the default 200000 sits BELOW Incus's own subuid range
         * (/etc/subuid grants root 1000000+ on both live hosts), so a workspace uid can
         * never collide with a uid an unprivileged Incus container already maps. Raising
         * this into that range would silently give a workspace the same host identity as
         * some other container's root, which is why WorkspaceUids refuses it by name.
         */
        public static final SettingDefinition<Integer> VOLUME_UID_BASE = GROUP
            .buildSetting("volume_uid_base", Integer.class)
            .hostOnly()
            .defaultValue(200000)
            .description("First host uid workspaces are mapped to; a workspace runs as "
                + "this number plus its instance id. There is no unix account on the "
                + "host, only a number, and it must stay below the subuid range Incus "
                + "hands unprivileged containers (1000000)")
            .restartRequired()
            .build();
    }

    // --- Stacks ---
    public abstract class Stacks {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("stacks")
            .label(Microcopy.of("settings.hohenheim.stacks.label"))
            .describe(Microcopy.of("settings.hohenheim.stacks.help"))
            .icon("cubes");

        public static final SettingDefinition<Boolean> RECLAIM_IMAGES = GROUP
            .buildSetting("reclaim_images", Boolean.class)
            .defaultValue(true)
            .description("Periodically remove superseded images of the repositories managed "
                + "stacks declare, on every host that runs a stack. An image with any "
                + "reference outside those repositories is left alone, an image any container "
                + "still references is never removed, and volumes are never touched here "
                + "(that is the one removal which destroys data)")
            .build();

        /** Host-only: only the host knows whether other applications share its Docker daemon. */
        public static final SettingDefinition<Boolean> RECLAIM_UNTRACKED = GROUP
            .buildSetting("reclaim_untracked", Boolean.class)
            .hostOnly()
            .defaultValue(false)
            .description("Also remove images that carry no tag or digest at all. Hohenheim "
                + "cannot prove those are its own -- they may be an external build's "
                + "leftovers -- so this is what a shared host keeps off and a dedicated one "
                + "turns on (the equivalent of docker image prune)")
            .build();

        public static final SettingDefinition<Integer> RECLAIM_MIN_AGE_HOURS = GROUP
            .buildSetting("reclaim_min_age_hours", Integer.class)
            .defaultValue(24)
            .suffix("h")
            .description("Images whose build stamp is more recent than this are kept: the "
                + "guard for freshly BUILT images (a pulled image's stamp is its upstream "
                + "build time; deploys are protected by the in-flight check instead). "
                + "Minimum 1")
            .coercer(Stacks::coerceWholeNumber)
            .build();

        private static final MicrocopyKey RECLAIM_MIN_AGE_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Stacks.class, "setting_reclaim_min_age");

        /**
         * AIDEV-NOTE: the "at least 1" refusal lives HERE and not in the coercer, which used
         * to throw: a coercer only converts (zenit's settings contract), and a throw from it
         * escaped the load as a bare exception and reached the settings editor as "not
         * coercible". A rule is judged on every lane against the proposed state and renders
         * its own copy on the key.
         */
        public static final SettingsRule RECLAIM_MIN_AGE_AT_LEAST_ONE =
            SettingsRule.named("hohenheim_stacks_reclaim_min_age")
                .reads(RECLAIM_MIN_AGE_HOURS)
                .check(proposed -> {
                    Integer hours = proposed.get(RECLAIM_MIN_AGE_HOURS);
                    return hours == null || hours >= 1 ? null
                        : "stacks.reclaim_min_age_hours is " + hours + "; it must be at least 1";
                })
                .says(RECLAIM_MIN_AGE_WORDS.copy())
                .addTo(Zenit.SETTINGS_VALUES);

        /** A whole number from a number or a numeric string; anything else is not one. */
        private static SettingDefinition.CoercionResult<Integer> coerceWholeNumber(Object raw) {
            if (raw instanceof Number number) {
                return SettingDefinition.CoercionResult.accepted(number.intValue());
            }
            if (raw instanceof String text && !text.isBlank()) {
                try {
                    return SettingDefinition.CoercionResult.accepted(Integer.parseInt(text.trim()));
                } catch (NumberFormatException notANumber) {
                    return SettingDefinition.CoercionResult.rejected();
                }
            }
            return SettingDefinition.CoercionResult.rejected();
        }
    }

    // --- Database ---
    public abstract class Database {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("database")
            .label(Microcopy.of("settings.hohenheim.database.label"))
            .describe(Microcopy.of("settings.hohenheim.database.help"))
            .icon("database");

        // AIDEV-NOTE: path and url are the DEPRECATED app-owned spellings of hohenheim's own
        // database. The server opens zenit's default datasource (database.url in
        // settings/local.dry, or ZENIT__DATABASE__URL) and these two only supply its
        // FALLBACK (HohenheimDatabase.fallbackUrl). path is RETIRED as a file setting: boot moves
        // a local.dry value (an adopted hohenheim.dry's included) to zenit's database.url, a
        // relative path resolved against the settings root, and refuses it in any other source
        // (HohenheimRetiredNames); it stays declared for its default and the test lanes' in-process
        // value. The engine/username/password keys that sat
        // here were removed: SQLite ignores credentials and the engine is always SQLite. A
        // settings file still carrying them loads fine (an undeclared key is dropped with an
        // UNKNOWN_KEY slog).
        public static final SettingDefinition<String> PATH = GROUP.buildSetting("path", String.class)
            .hostOnly()
            .defaultValue("hohenheim.db")
            .filesystemPath(HohenheimPaths.SERVER_FILES, PathKind.FILE)
            .description("RETIRED: boot moves a value set here to zenit's database.url = jdbc:sqlite:<absolute "
                + "file> in settings/local.dry; set database.url there instead")
            .restartRequired()
            .build();

        public static final SettingDefinition<String> URL = GROUP.buildSetting("url", String.class)
            .hostOnly()
            .description("DEPRECATED: SQLite JDBC URL used instead of 'path' when zenit's "
                + "database.url is unset. Hohenheim refuses any engine other than SQLite at boot")
            .restartRequired()
            .build();

        public static final SettingDefinition<String> BACKUP_PATH = GROUP.buildSetting("backup_path", String.class)
            .hostOnly()
            .defaultValue("data/backups")
            .filesystemPath(HohenheimPaths.SERVER_FILES, PathKind.DIRECTORY)
            .description("Directory the managed-database dumps are staged in before they are encrypted and stored "
                + "on the backup target, and where dumps written before the target existed stay")
            .build();

        public static final SettingDefinition<Integer> BACKUP_RETENTION = GROUP.buildSetting("backup_retention",
                Integer.class)
            .inputName("dump_retention")
            .defaultValue(7)
            .description("Number of dumps kept per managed database on the backup target, and of how many days"
                + " the recovery archive is kept there")
            .build();

        /**
         * The backup TARGET record (by name) every managed-database dump is encrypted to, and the storage every app that
         * chose none of its own backs up to (InstanceBackups.targetOf, read at each backup).
         *
         * AIDEV-NOTE: required, with no default and no local fallback: a dump has exactly one path, the target, and a
         * filesystem target is how a dump stays on this machine. Unset means every dump FAILS loudly (the
         * BACKUP_FAILED alert, Back up now offered dead with the reason) instead of being written somewhere else.
         *
         * AIDEV-NOTE: an administrator's setting, not the host's: a database's own storage (database_set
         * backup_target) already sends its dumps to any storage an administrator may pick, so the default for every
         * database is no more power than that, and an assistant sets it with settings_backups_set (found 2026-11-30:
         * no tool could). The recovery archive's storage below asks the system tier: its archives carry the master
         * keys.
         */
        public static final SettingDefinition<String> BACKUP_TARGET =
            GROUP.buildSetting("backup_target", String.class)
                .description("Name of the backup target managed-database dumps are encrypted to, and the default storage"
                    + " of every app's backups that names none of its own. Required for dumps: pick a filesystem target"
                    + " to keep them on this machine, or an ssh target to keep them elsewhere")
                .references(BackupTargetModel.MODEL_ID, BackupTargetModel.NAME)
                .build();

        /**
         * The backup TARGET record (by name) control-plane recovery archives are uploaded to, read at each backup, so a
         * change holds from the next one on.
         *
         * Required, with no default: a control-plane archive exists for the case where this
         * host is gone, and a local directory does not survive that. Unset means the nightly
         * task FAILS -- loudly, and visibly on the dashboard -- rather than writing an archive
         * to the same disk it is supposed to outlive.
         *
         * AIDEV-NOTE: it was host-only until 2026-12-18 (RA1: Gobelijn had no recovery archive anywhere and only a
         * file on the server could say so). What that protected is who may send every secret where: the archive
         * carries the master keys, so whoever names its storage, or can read the storage it names, reads every secret.
         * That stays protected by WHO sets it, never by a file: the system tier (ADMIN_SYSTEM, which is never
         * delegated) sets this, the passphrase switch and the passphrase alike, so a delegated administrator can
         * neither point the archive at a storage of their own nor take its seal off; and by the passphrase, which
         * seals it against whoever reads the storage.
         */
        public static final SettingDefinition<String> CONTROL_PLANE_BACKUP_TARGET =
            GROUP.buildSetting("control_plane_backup_target", String.class)
                .writePermission(HohenheimSources.ADMIN_SYSTEM)
                .description("Name of the backup target that receives control-plane recovery "
                    + "archives (database + field-encryption keyring). REQUIRED: pick a target "
                    + "in a different failure domain, because a local copy dies with the disk "
                    + "it was protecting against. The archive carries the MASTER KEYS IN THE "
                    + "CLEAR unless the passphrase below seals it, and its manifest is unsigned -- "
                    + "whoever can read the destination of an unsealed archive can decrypt every "
                    + "secret in the database, so treat it exactly like the keyring file")
                // A pick over the backup targets the editor may read; a name no target carries is refused, and a
                // stored name whose target is gone shows as invalid instead of blank.
                .references(BackupTargetModel.MODEL_ID, BackupTargetModel.NAME)
                .build();

        /**
         * Whether the recovery archive is sealed with {@link #CONTROL_PLANE_PASSPHRASE} before it leaves this server
         * (Jelle: optional, off by default). Off, whoever can read the storage reads every secret in the archive.
         */
        public static final SettingDefinition<Boolean> CONTROL_PLANE_PASSPHRASE_ON =
            GROUP.buildSetting("control_plane_passphrase_on", Boolean.class)
                .writePermission(HohenheimSources.ADMIN_SYSTEM)
                .defaultValue(false)
                .description("Seal the control-plane recovery archive with the passphrase below before it is"
                    + " uploaded; a restore then asks for it")
                .build();

        /**
         * The passphrase the recovery archive is sealed with while {@link #CONTROL_PLANE_PASSPHRASE_ON}: the operator
         * keeps it elsewhere, since a restore after a loss cannot read it from here.
         */
        public static final SettingDefinition<String> CONTROL_PLANE_PASSPHRASE =
            GROUP.buildSetting("control_plane_passphrase", String.class)
                .writePermission(HohenheimSources.ADMIN_SYSTEM)
                .description("The passphrase the control-plane recovery archive is sealed with; never shown again")
                .secret()
                .build();

        public static final SettingDefinition<Integer> MAX_DUMP_MB = GROUP.buildSetting("max_dump_mb", Integer.class)
            .defaultValue(2048)
            .byteSize(ByteUnit.MEGABYTE)
            .description("Upper bound for one managed-database dump a person takes away (a download) or brings (an "
                + "outside dump restored in place). Such a dump streams to disk and is cut off (partial file deleted) "
                + "the moment it grows past this; a .gz file counts by its unpacked size, and a mongodump archive is "
                + "uncompressed BSON, so size it above the engine's on-disk footprint. Backups, moves and copies "
                + "Hohenheim keeps for itself are bounded by the room of their disk and storage instead")
            .build();
    }

    // --- Security ---
    public abstract class Security {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("security")
            .label(Microcopy.of("settings.hohenheim.security.label"))
            .describe(Microcopy.of("settings.hohenheim.security.help"))
            .icon("shield");

        // AIDEV-NOTE: the pids cap and the two log-rotation caps below are the ONLY
        // tunable parts of ContainerHardening, and all three are the same KIND of knob:
        // a NUMBER on a resource the policy caps unconditionally (for one app its own process_limit takes the
        // pids cap's place, an administrator's number too), never an on/off switch
        // over the policy itself. Everything else in the baseline (drop-ALL capabilities,
        // no-new-privileges, the escape refusals) is deliberately not a setting: a
        // security policy an operator can switch off from a form is a policy a
        // compromised admin session can switch off.
        public static final SettingDefinition<Integer> CONTAINER_PIDS_LIMIT = GROUP
            .buildSetting("container_pids_limit", Integer.class)
            .defaultValue(512)
            .description("Maximum number of processes a single managed container may have "
                + "(stacks, Docker sites, managed databases and instances alike). A fork "
                + "bomb inside one tenant's container then exhausts its own cgroup instead "
                + "of the host's process table. An app's own process limit takes its place for that app, also "
                + "when it is higher; raise this one only when every container needs more. 0 or less falls back "
                + "to the default")
            .build();

        public static final SettingDefinition<Integer> CONTAINER_LOG_MAX_SIZE_MB = GROUP
            .buildSetting("container_log_max_size_mb", Integer.class)
            .defaultValue(10)
            .byteSize(ByteUnit.MEGABYTE)
            .description("Size at which a single managed container's log file rotates. "
                + "Without a cap the daemon's json-file driver grows one file forever, so "
                + "a workload that prints in a loop fills the host disk out from under "
                + "every other tenant. 0 or less falls back to the default")
            .build();

        public static final SettingDefinition<Integer> CONTAINER_LOG_MAX_FILES = GROUP
            .buildSetting("container_log_max_files", Integer.class)
            .defaultValue(3)
            .description("How many rotated log files a single managed container keeps. "
                + "Multiplied by the rotation size, this is the hard ceiling on what one "
                + "container's logs can ever occupy on the host. 0 or less falls back to "
                + "the default")
            .build();

        public static final SettingDefinition<Integer> RELEASE_QUARANTINE_DAYS =
                GROUP.buildSetting("release_quarantine_days", Integer.class)
            .defaultValue(30)
            .suffix("d")
            .description("Days a hostname stays reserved for its former owner after the site "
                + "releasing it is deleted, disabled, renamed or has the domain row removed. "
                + "A DIFFERENT owner claiming it inside this window is refused (an "
                + "administrator can lift a quarantine per hostname); the same owner may "
                + "always re-claim, and operator-owned sites never quarantine each other. "
                + "This is what stops a subdomain takeover through a CNAME that still points "
                + "here from a zone we do not host. 0 disables the quarantine entirely")
            .build();

        public static final SettingDefinition<Integer> DOMAIN_MISS_THRESHOLD =
                GROUP.buildSetting("domain_miss_threshold", Integer.class)
            .inputName("hostname_miss_threshold")
            .defaultValue(5)
            .description("In-window domain misses before an IP's misses are recorded as security events")
            .build();

        public static final SettingDefinition<Integer> DOMAIN_MISS_WINDOW_SECONDS =
                GROUP.buildSetting("domain_miss_window_seconds", Integer.class)
            .inputName("event_window_seconds")
            .defaultValue(300)
            .suffix("s")
            .description("Sliding window for counting weighted security events towards a ban")
            .build();

        public static final SettingDefinition<Integer> DOMAIN_MISS_BAN_THRESHOLD =
                GROUP.buildSetting("domain_miss_ban_threshold", Integer.class)
            .inputName("ban_score_threshold")
            .defaultValue(25)
            .description("In-window weighted event score before an IP is auto-banned")
            .build();

        public static final SettingDefinition<Integer> DOMAIN_MISS_DECAY_PER_HIT =
                GROUP.buildSetting("domain_miss_decay_per_hit", Integer.class)
            .inputName("score_decay_per_hit")
            .defaultValue(2)
            .description("Score forgiven for each good answer a site gives to an ordinary request")
            .build();

        // AIDEV-NOTE: the minute's default comes from a week of Robbedoes' access log (2026-12-15 to 12-21), counted per
        // visitor per address per day: of 13,237 such days no person passed 341 requests a minute or 34 at once.
        // The number at once comes from what a small app bears, since a request over it waits and costs its visitor no
        // file (VisitorLimit). Measured on 2026-12-22 with the image of the WordPress templates, without plugins: in
        // 256 MB it answered all of 180 pages asked 30 at a time and lost 10 of 240 to the kernel's memory killer at 40
        // at a time; in 512 MB, the templates' own, 50 at a time held and 100 did not. 50 at a time gave no more pages
        // a second than 20.
        public static final SettingDefinition<Integer> VISITOR_LIMIT_AT_ONCE =
                GROUP.buildSetting("visitor_limit_at_once", Integer.class)
            .defaultValue(30)
            .description("Requests one visitor (an IPv4 address or an IPv6 /64) may have in flight at one address; "
                + "more waits its turn, and is answered 429 when it waits too long or too much waits already. "
                + "0 or less sets no limit")
            .build();

        public static final SettingDefinition<Integer> VISITOR_LIMIT_PER_MINUTE =
                GROUP.buildSetting("visitor_limit_per_minute", Integer.class)
            .defaultValue(400)
            .description("Requests one visitor (an IPv4 address or an IPv6 /64) may start at one address in a minute; "
                + "more is answered 429. 0 or less sets no limit")
            .build();

        // AIDEV-NOTE: chosen so that an honest machine never meets them, from a week of Robbedoes' and Merlina's logs
        // (2026-12-15 to 12-21). Of 35,386 visitors from hosting networks that asked for no file a scanner asks for,
        // 30 at once and 400 a minute would have refused 23, most of them crawlers at Merlina's Mastodon; 1,179 other
        // Mastodon servers never passed 4 at once or 331 a minute. A verified crawler reached 79 at once and 160 a
        // minute there. They count only while a spam service says what a visitor's address is. Since a request over the
        // number at once waits, that number refuses nobody by itself: a crawler gets no more at once than a person, as
        // the app bears no more of it, and a watched visitor is kept as much below that as 30 was below 50.
        public static final SettingDefinition<Integer> WATCHED_LIMIT_AT_ONCE =
                GROUP.buildSetting("watched_limit_at_once", Integer.class)
            .defaultValue(20)
            .description("Requests in flight at one address of a visitor from a network known for hosting, VPN, Tor, "
                + "proxies or abuse, more waiting its turn; "
                + "0 or less gives them the ordinary limit")
            .build();

        public static final SettingDefinition<Integer> WATCHED_LIMIT_PER_MINUTE =
                GROUP.buildSetting("watched_limit_per_minute", Integer.class)
            .defaultValue(400)
            .description("Requests a minute at one address of a visitor from a network known for hosting, VPN, Tor, "
                + "proxies or abuse; "
                + "0 or less gives them the ordinary limit")
            .build();

        public static final SettingDefinition<Integer> CRAWLER_LIMIT_AT_ONCE =
                GROUP.buildSetting("crawler_limit_at_once", Integer.class)
            .defaultValue(30)
            .description("Requests in flight at one address of a crawler verified by its operator's own addresses "
                + "or network, more waiting its turn; "
                + "0 or less sets no limit")
            .build();

        public static final SettingDefinition<Integer> CRAWLER_LIMIT_PER_MINUTE =
                GROUP.buildSetting("crawler_limit_per_minute", Integer.class)
            .defaultValue(200)
            .description("Requests a minute at one address of a crawler verified by its operator's own addresses "
                + "or network; "
                + "0 or less sets no limit")
            .build();

        public static final SettingDefinition<Boolean> BANS_ENABLED = GROUP.buildSetting("bans_enabled", Boolean.class)
            .defaultValue(true)
            .description("Enforce IP bans in the proxy (HTTP refusal and TLS handshake refusal) "
                + "and create automatic bans when the event score crosses the threshold")
            .build();

        public static final SettingDefinition<List<String>> NEVER_BAN = GROUP
            .buildStringListSetting("never_ban")
            .defaultValue(List.of())
            .description("IPs, CIDR ranges and hostnames that may NEVER be banned, automatically "
                + "or manually; add your own operator addresses as separate entries. Hostnames are resolved "
                + "in the background (never on a request), keep their last resolved addresses "
                + "on failure, and resolved IPv6 addresses protect their whole /64. The SSH of every server "
                + "Hohenheim manages never penalises them either, and no limit on requests counts them")
            .coercer(Security::coerceNeverBan)
            .build();

        /**
         * A string list whose address entries in a spelling only the retired lax parser read (010.0.0.1)
         * coerce to the address they always meant; hostnames and everything else stay as written.
         */
        private static SettingDefinition.CoercionResult<List<String>> coerceNeverBan(Object raw) {
            if (!(raw instanceof List<?> list)) {
                return SettingDefinition.CoercionResult.rejected();
            }
            ArrayList<String> result = new ArrayList<>();
            for (Object item : list) {
                if (!(item instanceof String entry)) {
                    return SettingDefinition.CoercionResult.rejected();
                }
                String canonical = entry.indexOf('%') < 0 ? LegacyIpSpellings.canonicalNetwork(entry) : null;
                result.add(canonical != null ? canonical : entry);
            }
            return SettingDefinition.CoercionResult.accepted(List.copyOf(result));
        }

        public static final SettingDefinition<Boolean> SPAMHAUS_DROP_ENABLED = GROUP.buildSetting(
                "spamhaus_drop_enabled", Boolean.class)
            .defaultValue(true)
            .description("Refuse the networks Spamhaus lists as taken over or run by criminals (its free DROP list, "
                + "read once a day), before they try anything: every packet with nftables, else at the websites. A "
                + "network that holds an address of this installation, of a server it needs, of a delivery network or "
                + "of somebody who signed in lately is let in")
            .build();

        public static final SettingDefinition<List<String>> SSH_COUNTRIES = GROUP.buildStringListSetting("ssh_countries")
            .defaultValue(List.of())
            .description("Countries, as two-letter codes, that may open a connection to this server's SSH and to "
                + "Hohenheim's SFTP; nftables drops every other one. Empty lets every country in. Never closed for: "
                + "never_ban, the server's own and private networks, the VPN, linked servers, delivery networks and "
                + "addresses somebody signed in from within 30 days at this panel or its tools, over SSH or over SFTP; a "
                + "sign-in at a hosted website opens nothing here. An address of unknown country counts as another "
                + "country. Without the countries' networks, read from the spam service, nothing is closed")
            .coercer(Security::coerceCountries)
            .picks(CountryRules.options())
            .confirming(countries -> CountryRules.SEAM.require().shutsOut(CountryRules.Rule.SSH, countries))
            .build();

        public static final SettingDefinition<List<String>> REFUSED_COUNTRIES = GROUP
            .buildStringListSetting("refused_countries")
            .defaultValue(List.of())
            .description("Countries, as two-letter codes, refused entirely: every new connection from there to this "
                + "server and to every app and guest behind it. Answers to connections made from here still arrive, "
                + "port 53 stays open where this server answers DNS, "
                + "and always let in are the same addresses as for ssh_countries and those of whoever signed in at a "
                + "website here. With nftables off, the websites "
                + "alone refuse them")
            .coercer(Security::coerceCountries)
            .picks(CountryRules.options())
            .confirming(countries -> CountryRules.SEAM.require().shutsOut(CountryRules.Rule.REFUSED, countries))
            .build();

        /** Codes in capitals, each once; anything that is no two-letter code refuses the list. */
        private static SettingDefinition.CoercionResult<List<String>> coerceCountries(Object raw) {
            if (!(raw instanceof List<?> list)) {
                return SettingDefinition.CoercionResult.rejected();
            }
            ArrayList<String> codes = new ArrayList<>();
            for (Object item : list) {
                String code = item instanceof String text ? BlastString.upper(text.trim()) : "";
                if (code.length() != 2 || code.charAt(0) < 'A' || code.charAt(0) > 'Z' || code.charAt(1) < 'A'
                        || code.charAt(1) > 'Z') {
                    return SettingDefinition.CoercionResult.rejected();
                }
                if (!codes.contains(code)) {
                    codes.add(code);
                }
            }
            return SettingDefinition.CoercionResult.accepted(List.copyOf(codes));
        }

        public static final SettingDefinition<Boolean> NFTABLES_ENABLED = GROUP.buildSetting("nftables_enabled",
                Boolean.class)
            .hostOnly()
            .defaultValue(false)
            .description("Also enforce bans in the kernel via nftables (requires passwordless "
                + "sudo for nft; the table 'inet hohenheim' is owned by Hohenheim)")
            .build();

        public static final SettingDefinition<String> NFTABLES_PORTS = GROUP.buildSetting("nftables_ports",
                String.class)
            .hostOnly()
            .defaultValue(DefaultPorts.of("http") + "," + DefaultPorts.of("https"))
            .description("Comma-separated TCP ports a ban of the websites alone closes, one over what a person may "
                + "have done, such as a forgotten password; never widen this to ports like 22 or 53 that other "
                + "services depend on. A ban over a clear attack closes every port and does not read this")
            .build();

        public static final SettingDefinition<String> NFTABLES_SSH_PORTS = GROUP.buildSetting("nftables_ssh_ports",
                String.class)
            .hostOnly()
            .defaultValue("22")
            .description("Comma-separated TCP ports a ban of SSH alone closes, one over what a person may have done, "
                + "such as a wrong key. It is a separate set from nftables_ports on purpose: whoever mistyped a "
                + "password at SSH keeps the websites, and the other way around. A ban over a clear attack closes "
                + "every port and does not read this")
            .build();

        public static final SettingDefinition<Boolean> SSH_WATCH_ENABLED = GROUP.buildSetting("ssh_watch_enabled",
                Boolean.class)
            .hostOnly()
            .defaultValue(false)
            .description("Watch the local sshd journal for brute-force patterns (invalid users, "
                + "failed passwords and keys, preauth aborts) and feed them to the same threat "
                + "scorer that bans hostname scanners, replacing fail2ban. The service user must "
                + "be in the systemd-journal group; without it the watcher reports itself "
                + "unavailable on the dashboard instead of banning anybody")
            .restartRequired()
            .build();

        public static final SettingDefinition<Boolean> SSH_SIGN_INS_TOLD = GROUP.buildSetting("ssh_sign_ins_told",
                Boolean.class)
            .hostOnly()
            .defaultValue(true)
            .description("Tell the administrators at once when somebody signs in to this server over SSH with a key "
                + "never used on it, from a network nobody signed in from in 30 days, or on an account nobody "
                + "signed in on for 90 days. Needs the SSH watch; what is usual is learned from the server's own log "
                + "first, without a message")
            .build();

        public static final SettingDefinition<Boolean> SSH_RECORDING = GROUP.buildSetting("ssh_recording",
                Boolean.class)
            .defaultValue(false)
            .description("Record every program that is started after an SSH sign-in to this server, with what it was "
                + "given, and each change of the files that say who gets in or what starts by itself. The kernel does "
                + "it, so it never stands between anybody and the server. Passwords and keys are blanked in memory, "
                + "before anything is stored or sent; one given bare, without a name beside it, that Hohenheim does not "
                + "know cannot be told from other words. What is typed into a program is not seen, and what runs inside "
                + "a container is not recorded. Needs the SSH watch")
            .build();

        public static final SettingDefinition<Integer> SSH_RECORDING_DAYS = GROUP.buildSetting("ssh_recording_days",
                Integer.class)
            .defaultValue(90)
            .suffix("days")
            .description("How long the SSH sign-ins of this server, of the servers whose copy is kept here, and what was "
                + "started after them are kept")
            .build();

        public static final SettingDefinition<String> SSH_RECORDING_KEEPER = GROUP.buildSetting("ssh_recording_keeper",
                String.class)
            .defaultValue("")
            .description("The linked server that keeps the copy of this server's recording, by its name on the Servers "
                + "page: whoever is root here could wipe what is on this server alone. A server that is managed from "
                + "another one sends it there and does not read this")
            .build();

        public static final SettingDefinition<Boolean> SSH_RECORDING_SENT_WHILE_KEPT = GROUP.buildSetting(
                "ssh_recording_sent_while_kept", Boolean.class)
            .defaultValue(false)
            .description("Send the recording to the server this one is managed from also while only chosen people may see "
                + "this server there. Whoever is root on that server can read the copy, whatever its pages hide, so it "
                + "stays on this server alone until this is switched on")
            .build();

        public static final SettingDefinition<Boolean> SSH_CHECK = GROUP.buildSetting("ssh_check", Boolean.class)
            .defaultValue(false)
            .description("Let a model look afterwards at what was started after each SSH sign-in, here and on the servers "
                + "managed from here whose copy is kept here. It never stops or delays anything. It is given the lines as "
                + "they are kept, passwords and keys blanked, without the name of the server, the key or the address. Needs "
                + "the recording, and a model of the kind Decision set up on the AI models page")
            .build();

        public static final SettingDefinition<Boolean> SSH_CHECK_TELLS = GROUP.buildSetting("ssh_check_tells",
                Boolean.class)
            .defaultValue(false)
            .description("Tell the administrators when the model is sure that somebody should look. While this is off it "
                + "only marks the list and counts, so that you can see first whether it is any good. Nothing switches "
                + "this on by itself")
            .build();

        public static final SettingDefinition<String> SSH_CHECK_BUDGET = GROUP.buildSetting("ssh_check_budget",
                String.class)
            .defaultValue("0.10 USD")
            .description("The most the looks may cost in a day, in US dollars, in which models are priced. What does not fit waits for "
                + "the next day, and the page of the sign-ins says so")
            .build();

        public static final SettingDefinition<Boolean> SSH_CHECK_WHILE_KEPT = GROUP.buildSetting("ssh_check_while_kept",
                Boolean.class)
            .defaultValue(false)
            .description("Let the server this one is managed from give what was started here to its model also while only "
                + "chosen people may see this server there. Whoever provides that model is then given these lines")
            .build();

        public static final SettingDefinition<Integer> AUTO_BAN_TTL_HOURS = GROUP.buildSetting("auto_ban_ttl_hours",
                Integer.class)
            .defaultValue(720)
            .suffix("h")
            .description("How long the first automatic ban of an address lasts when only a program does what it did "
                + "(asked for password files, tried sign-in names, failed to sign in faster than a person types)")
            .build();

        public static final SettingDefinition<Integer> AUTO_BAN_PERSON_HOURS = GROUP.buildSetting(
                "auto_ban_person_hours", Integer.class)
            .defaultValue(1)
            .suffix("h")
            .description("How long the first automatic ban of an address lasts when a person could have done what it "
                + "did (a forgotten password); back within a year it is a day, then as long as a program's")
            .build();

        public static final SettingDefinition<Integer> AUTO_BAN_REPEAT_DAYS = GROUP.buildSetting(
                "auto_ban_repeat_days", Integer.class)
            .defaultValue(365)
            .suffix("d")
            .description("How long an address is banned that comes back within a year after a program's ban ended")
            .build();

        public static final SettingDefinition<Integer> AUTO_BAN_BUDGET_PER_HOUR =
                GROUP.buildSetting("auto_ban_budget_per_hour", Integer.class)
            .defaultValue(50)
            .description("Maximum automatic bans in a sliding hour of addresses this server saw misbehave that may "
                + "still be ordinary visitors; when exhausted further ones are suppressed and logged loudly, so a "
                + "mistake in a ban rule becomes a bounded incident instead of a mass ban of all visitors (minimum "
                + "1). An address seen to do nothing but attack the sites is banned regardless, and "
                + "manual bans are never limited")
            .build();

        // A normal hour brings some 17 over seven servers. A server that was away, or starts anew, catches up on a week
        // of them, some 2,800: that is no incident, so it fits. A reporter running away is told of within the hour, and
        // fills the 25,000 addresses the kernel sets were proven with only after eight of them.
        public static final SettingDefinition<Integer> SHARED_BAN_BUDGET_PER_HOUR =
                GROUP.buildSetting("shared_ban_budget_per_hour", Integer.class)
            .defaultValue(3000)
            .description("Maximum automatic bans over what the other servers reported in a sliding hour, apart from "
                + "the bans over what this server sees itself; the rest of the other servers' bans waits for room, so "
                + "a server that reports wildly cannot ban everybody here (minimum 1)")
            .build();

        public static final SettingDefinition<Integer> DEFAULT_EVENT_WEIGHT = GROUP.buildSetting("default_event_weight",
                Integer.class)
            .defaultValue(1)
            .description("Ban-score weight for event types without a built-in weight")
            .build();

        public static final SettingDefinition<String> REPUTATION_BAN_CATEGORIES =
                GROUP.buildSetting("reputation_ban_event_categories", String.class)
            .defaultValue("spam,auth,proxy")
            .description("Comma-separated, case-insensitive behavioral event categories whose spamservice counts "
                + "feed the reputation ban decision; dataset flags (vpn/hosting/tor/proxy) "
                + "NEVER count")
            .build();

        public static final SettingDefinition<Integer> REPUTATION_BAN_THRESHOLD =
                GROUP.buildSetting("reputation_ban_threshold", Integer.class)
            .defaultValue(25)
            .description("Ban an IP when its weighted net spamservice event count across the "
                + "configured categories reaches this value (minimum 1)")
            .build();

        public static final SettingDefinition<Integer> REPUTATION_POSITIVE_EVENT_WEIGHT =
                GROUP.buildSetting("reputation_positive_event_weight", Integer.class)
            .defaultValue(10)
            .description("Number of negative events offset by one positive event in the SAME "
                + "category (minimum 0; 0 disables positive credit)")
            .build();

        public static final SettingDefinition<Integer> REPUTATION_TTL_SECONDS =
                GROUP.buildSetting("reputation_ttl_seconds", Integer.class)
            .defaultValue(3600)
            .suffix("s")
            .description("How long a spamservice reputation answer is remembered in-process: bans of other servers "
                + "arrive by themselves, and a ban that is lifted empties it (minimum 1 second; changing this requires "
                + "a restart)")
            .restartRequired()
            .build();

        public static final SettingDefinition<Boolean> REPORTS_NAME_THIS_SERVER =
                GROUP.buildSetting("reports_name_this_server", Boolean.class)
            .defaultValue(true)
            .description("Whether what this server reports to the spam service it uses, read by everybody who may "
                + "open that spam service, names this server, its sites and the paths asked there. Off, a report "
                + "says only the address, the kind of attack, how often and when, and nothing is reported about this "
                + "server's own addresses or those people signed in from; what was sent before stays there")
            .build();

        /**
         * Explicit operator opt-in for a spam service at an address on a private network (another Hohenheim on the
         * LAN): without it the address an administrator gives reaches the public internet only. Its own app is on
         * this server's loopback and needs none.
         */
        public static final Consumer SPAMSERVICE_PRIVATE_NETWORKS = PrivateNetworkOptIn.consumer(
            HohenheimIds.id("spamservice_private_networks"), "hohenheim.security.spamservice_allow_private_networks");

        /**
         * Explicit operator opt-in for a VPN management server on a private network: without it the address an
         * administrator gives reaches the public internet only.
         */
        public static final Consumer VPN_PRIVATE_NETWORKS = PrivateNetworkOptIn.consumer(
            HohenheimIds.id("vpn_private_networks"), "hohenheim.security.vpn_allow_private_networks");

    }

    // --- Managed processes ---
    public abstract class Process {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("process")
            .label(Microcopy.of("settings.hohenheim.process.label"))
            .describe(Microcopy.of("settings.hohenheim.process.help"))
            .icon("terminal");

        // AIDEV-NOTE: the host-process twin of security.container_pids_limit, and a
        // SEPARATE setting rather than a reuse of it: that one caps one container's own
        // pid cgroup, this one is the RLIMIT_NPROC SystemUsers.execution sets on a host
        // process run as another system user (the managed spam service, a git command as a
        // run-as user), whose processes the kernel counts per uid against the whole host's
        // process table. They are the same number by default and are tuned for different
        // reasons.
        public static final SettingDefinition<Integer> PIDS_LIMIT = GROUP
            .buildSetting("pids_limit", Integer.class)
            .inputName("host_process_pids_limit")
            .defaultValue(512)
            .description("Maximum number of processes a host process Hohenheim runs as another "
                + "system user (the managed spam service, a git command) may have under that "
                + "user (RLIMIT_NPROC). A fork bomb then exhausts that user's budget instead of "
                + "the host's process table. 0 or less falls back to the default")
            .build();
    }

    // --- Proteus SSO (optional; password login is always available) ---
    public abstract class AuthProteus {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("auth_proteus")
            .label(Microcopy.of("settings.hohenheim.auth_proteus.label"))
            .describe(Microcopy.of("settings.hohenheim.auth_proteus.help"))
            .icon("user")
            .writePermission(HohenheimSources.ADMIN_SYSTEM);

        /** The panel's Proteus sign-in, declared by zenit-auth in this group; its stored keys are unchanged. */
        public static final ProteusSignInSettings SETTINGS = ProteusSignInSettings.declare(GROUP);

        public static final SettingDefinition<Boolean> ENABLED = SETTINGS.enabled();

        public static final SettingDefinition<String> ENDPOINT = SETTINGS.endpoint();

        public static final SettingDefinition<String> REALM_CLIENT = SETTINGS.realmClient();

        public static final SettingDefinition<String> ACCESS_KEY = SETTINGS.accessKey();

        public static final SettingDefinition<String> AUTHENTICATOR = SETTINGS.authenticator();

        public static final SettingDefinition<String> REQUIRED_PERMISSION = SETTINGS.requiredPermission();
    }

    // --- Per-site proxy auth (gating proxied upstreams behind a provider) ---
    public abstract class ProxyAuth {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("proxy_auth")
            .label(Microcopy.of("settings.hohenheim.proxy_auth.label"))
            .describe(Microcopy.of("settings.hohenheim.proxy_auth.help"))
            .icon("id-badge");

        public static final SettingDefinition<Long> SESSION_TTL_SECONDS = GROUP.buildSetting("session_ttl_seconds",
                Long.class)
            .defaultValue(86400L)
            .suffix("s")
            .description("Lifetime of a proxy-auth session (seconds)")
            .build();

        public static final SettingDefinition<Long> PERSISTENT_TTL_SECONDS =
                GROUP.buildSetting("persistent_ttl_seconds", Long.class)
            .defaultValue(1209600L)
            .suffix("s")
            .description("Lifetime of a proxy-auth persistent (remember-me) cookie (seconds)")
            .build();

        /**
         * Explicit operator opt-in for site auth providers whose Proteus realm is on a private network. Declared
         * without a label, as it always was: the settings page keeps its fallback name.
         */
        public static final Consumer PROTEUS_ALLOW_PRIVATE_NETWORKS = PrivateNetworkOptIn.consumer(
            HohenheimIds.id("proteus_private_networks"), "hohenheim.proxy_auth.proteus_allow_private_networks");
    }

    // --- Linked Hohenheim servers (the cluster) ---
    public abstract class Cluster {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("cluster")
            .label(Microcopy.of("settings.hohenheim.cluster.label"))
            .describe(Microcopy.of("settings.hohenheim.cluster.help"))
            .icon("server");

        /**
         * This server's own name: the first row of the Servers list, and what it tells a server it links to.
         *
         * AIDEV-NOTE: no existing setting names the server itself (brand.name names the application, the same on
         * every server), so linking reads this one; empty, the server is named after its machine's host name up to
         * the first dot (LinkedServers.ownName, MachineName), so a name is never blank and linking never waits for it.
         */
        public static final SettingDefinition<String> NAME = GROUP.buildSetting("name", String.class)
            .inputName("linked_name")
            .label("This server's name")
            .description("What this Hohenheim is called in the Servers list and on the servers it is linked to, "
                + "such as Robbedoes. Empty, it is named after its machine's host name")
            .build();

        /** What this server's master may do here (MasterReach): off, everything; on, see and change nothing. */
        public static final SettingDefinition<Boolean> MASTER_ONLY_LOOKS = GROUP.buildSetting("master_only_looks",
                Boolean.class)
            .defaultValue(false)
            .description("Let the server this one is managed from only look: it still shows what this server has and "
                + "how it is doing, and every start, change, console, log, file, sign-in over SFTP and move asked from "
                + "there is refused here, whoever asks. Do those on this server's own pages. Switch it on when no app is "
                + "moving to or from this server")
            .build();

        /** Explicit operator opt-in for linked servers whose address is on a private network. */
        public static final Consumer ALLOW_PRIVATE_NETWORKS = PrivateNetworkOptIn.consumer(
            HohenheimIds.id("cluster_private_networks"), "hohenheim.cluster.allow_private_networks");

        /** Explicit operator opt-in for watched things on a private network this host reaches (a NAS at home). */
        public static final Consumer CHECKS_PRIVATE_NETWORKS = PrivateNetworkOptIn.consumer(
            HohenheimIds.id("checks_private_networks"), "hohenheim.cluster.checks_private_networks");
    }

    // --- Per-owner consumption caps (the reservation ledger's policy side) ---
    public abstract class Quota {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("quota")
            .label(Microcopy.of("settings.hohenheim.quota.label"))
            .describe(Microcopy.of("settings.hohenheim.quota.help"))
            .icon("gauge");

        public static final SettingDefinition<Integer> MAX_INSTANCES_PER_OWNER = GROUP
            .buildSetting("max_instances_per_owner", Integer.class)
            .inputName("max_apps_per_owner")
            .defaultValue(0)
            .description("Default maximum number of live instances one owner (a manage-grant "
                + "subject set; every operator-owned instance shares one bucket) may hold. "
                + "A per-owner Instance Quota record overrides this. 0 or less means NO cap "
                + "-- explicitly set a cap before exposing instance creation to tenants; "
                + "usage is counted either way, so enabling a cap later takes effect "
                + "immediately")
            .build();

        public static final SettingDefinition<Integer> MAX_MEMORY_MB_PER_OWNER = GROUP
            .buildSetting("max_memory_mb_per_owner", Integer.class)
            .defaultValue(0)
            .label("Max workload memory per owner")
            .byteSize(ByteUnit.MEGABYTE)
            .description("Default cap on the total workload memory one owner may hold, summed "
                + "over their live instances. Each workload is charged the memory its "
                + "driver actually caps it to: its declared memory limit, or its kind's "
                + "declared footprint when it declares none -- so a tenant running only "
                + "unbounded workloads is charged honestly rather than nothing. A per-owner "
                + "Instance Quota record overrides this. 0 or less means NO cap; usage is "
                + "counted either way")
            .build();

        public static final SettingDefinition<Integer> MAX_DISK_GB_PER_OWNER = GROUP
            .buildSetting("max_disk_gb_per_owner", Integer.class)
            .defaultValue(0)
            .byteSize(ByteUnit.GIGABYTE)
            .description("Default cap on the total attached-disk size (summed over "
                + "instance device rows) one owner may hold. A per-owner Instance Quota "
                + "record overrides this. 0 or less means NO cap; usage is counted "
                + "either way")
            .build();

        public static final SettingDefinition<Integer> MAX_EXTRA_NICS_PER_OWNER = GROUP
            .buildSetting("max_extra_nics_per_owner", Integer.class)
            .defaultValue(0)
            .description("Default cap on the number of extra NICs (beyond the driver's "
                + "primary one) one owner may attach across instances. A per-owner "
                + "Instance Quota record overrides this. 0 or less means NO cap; usage "
                + "is counted either way")
            .build();

        public static final SettingDefinition<Integer> MAX_SITES_PER_OWNER = GROUP
            .buildSetting("max_sites_per_owner", Integer.class)
            .defaultValue(0)
            .label("Max sites per owner")
            .description("Default cap on the number of live sites one owner may hold. "
                + "Counted per site RECORD, not per container: eight of the eleven site "
                + "types run no workload at all, so the instance cap cannot bound them. "
                + "A per-owner Instance Quota record overrides this. 0 or less means NO "
                + "cap; usage is counted either way")
            .build();

        public static final SettingDefinition<Integer> MAX_DATABASES_PER_OWNER = GROUP
            .buildSetting("max_databases_per_owner", Integer.class)
            .defaultValue(0)
            .label("Max managed databases per owner")
            .description("Default cap on the number of managed databases one owner may "
                + "hold. This is charged ON TOP of the instance slot the engine container "
                + "already spends -- an instance slot is a workload slot an owner also "
                + "spends on game servers and stacks, so it cannot express a database "
                + "count. A per-owner Instance Quota record overrides this. 0 or less "
                + "means NO cap; usage is counted either way")
            .build();
    }

    // --- Per-HOST memory capacity (the placement side of the same ledger) ---
    public abstract class Capacity {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("capacity")
            .label(Microcopy.of("settings.hohenheim.capacity.label"))
            .describe(Microcopy.of("settings.hohenheim.capacity.help"))
            .icon("memory");

        public static final SettingDefinition<Integer> HOST_MEMORY_RESERVE_MB = GROUP
            .buildSetting("host_memory_reserve_mb", Integer.class)
            .defaultValue(768)
            .label("Host memory reserve")
            .byteSize(ByteUnit.MEGABYTE)
            .description("Memory subtracted from a host's measured total before any "
                + "workload may be booked against it -- the kernel, the container/VM "
                + "daemon and page cache live here. Raise it on a host that also runs "
                + "something else")
            .build();

        public static final SettingDefinition<Double> MEMORY_OVERCOMMIT_RATIO = GROUP
            .buildSetting("memory_overcommit_ratio", Double.class)
            .defaultValue(1.0)
            .label("Memory overcommit ratio")
            .description("Multiplies the bookable memory after the reserve. 1.0 books no "
                + "more than the host physically has. Above 1.0 is a DELIBERATE operator "
                + "bet that workloads will not all use their declared memory at once; the "
                + "kernel OOM killer, not this controller, settles that bet")
            .build();

        public static final SettingDefinition<Integer> FACTS_MAX_AGE_HOURS = GROUP
            .buildSetting("facts_max_age_hours", Integer.class)
            .defaultValue(168)
            .label("Capacity reading maximum age")
            .suffix("h")
            .description("How old a host's stored preflight memory reading may be before "
                + "it stops counting as a budget. Past this, placement will not choose "
                + "the host and says by name that it needs a preflight; workloads already "
                + "on it are untouched. 0 or less removes the bound -- an explicit choice "
                + "to place against a reading of any age")
            .build();

        // The memory health checks (MemoryHealth): what the dashboard calls a sustained, a near-full and a
        // far-too-large reservation, read from the per-app memory ObserveInstanceMemory keeps in the apps' store.
        public static final SettingDefinition<Integer> MEMORY_SUSTAINED_MINUTES = GROUP
            .buildSetting("memory_sustained_minutes", Integer.class)
            .defaultValue(60)
            .label("Sustained memory use")
            .suffix("min")
            .description("How long an app must stay above its reserved memory before the dashboard says to raise "
                + "the reservation; a shorter peak says nothing")
            .build();

        public static final SettingDefinition<Integer> MEMORY_NEAR_MAXIMUM_PERCENT = GROUP
            .buildSetting("memory_near_maximum_percent", Integer.class)
            .defaultValue(85)
            .label("Near maximum memory")
            .suffix("%")
            .description("The share of its maximum memory at which an app's use warns on the dashboard, before "
                + "the kernel kills it at the maximum")
            .build();

        public static final SettingDefinition<Integer> MEMORY_FAR_BELOW_PERCENT = GROUP
            .buildSetting("memory_far_below_percent", Integer.class)
            .defaultValue(33)
            .label("Far below reserved memory")
            .suffix("%")
            .description("The share of its reserved memory an app's highest use must stay under, for the whole "
                + "far-below period, before the dashboard hints to lower the reservation")
            .build();

        public static final SettingDefinition<Integer> MEMORY_FAR_BELOW_DAYS = GROUP
            .buildSetting("memory_far_below_days", Integer.class)
            .defaultValue(7)
            .label("Far-below period")
            .suffix("d")
            .description("How many days an app must stay far below its reserved memory before the hint; judged "
                + "from the kept figures, so a restart of Hohenheim keeps the period")
            .build();

        public static final SettingDefinition<Integer> MEMORY_HEADROOM_PERCENT = GROUP
            .buildSetting("memory_headroom_percent", Integer.class)
            .defaultValue(25)
            .label("Suggested memory headroom")
            .suffix("%")
            .description("What a suggested reservation adds to the highest use it was judged on")
            .build();

        public static final SettingDefinition<Integer> HOST_MEMORY_LOW_PERCENT = GROUP
            .buildSetting("host_memory_low_percent", Integer.class)
            .defaultValue(10)
            .label("Host memory low")
            .suffix("%")
            .description("The share of a host's memory still available below which the dashboard warns that the "
                + "host is short of memory, when work waits for memory where the kernel says so")
            .build();

        public static final SettingDefinition<Integer> HOST_SWAP_FULL_PERCENT = GROUP
            .buildSetting("host_swap_full_percent", Integer.class)
            .defaultValue(50)
            .label("Host swap filling")
            .suffix("%")
            .description("The share of a host's swap in use from which a warning that the host is short of memory "
                + "also says how full its swap is; a full swap alone is no warning")
            .build();
    }

    // --- Host health: what the stored heartbeat is allowed to be worth ---
    public abstract class Hosts {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("hosts")
            .label(Microcopy.of("settings.hohenheim.hosts.label"))
            .describe(Microcopy.of("settings.hohenheim.hosts.help"))
            .icon("heart-pulse");

        public static final SettingDefinition<Integer> CONTACT_MAX_AGE_MINUTES = GROUP
            .buildSetting("contact_max_age_minutes", Integer.class)
            .defaultValue(180)
            .label("Host contact maximum age")
            .suffix("min")
            .description("How long ago a host's daemon may last have ANSWERED before new "
                + "workloads stop being placed on it. Every sweep that reaches a daemon "
                + "refreshes this: the Incus presence sweep every 15 minutes, the Docker "
                + "reconcile hourly, plus every preflight and live overview. Past the "
                + "bound placement refuses the host BY NAME and picks another; workloads "
                + "already on it are untouched and every stop, destroy and cleanup path "
                + "stays open. Keep it well above an hour so one missed sweep is not a "
                + "refusal. 0 or less removes the bound -- an explicit choice to place "
                + "onto a host nobody has heard from")
            .build();
    }

    // --- The address blocks of the Docker networks Hohenheim creates ---
    public abstract class Networks {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("networks")
            .label(Microcopy.of("settings.hohenheim.networks.label"))
            .describe(Microcopy.of("settings.hohenheim.networks.help"))
            .icon("network-wired");

        /** The smallest block a network may get: a /29 holds five containers besides its gateway. */
        public static final int SMALLEST_PREFIX = 29;

        public static final SettingDefinition<String> ADDRESS_RANGE = GROUP
            .buildSetting("address_range", String.class)
            .hostOnly()
            .defaultValue("10.199.0.0/16")
            .label("App network address range")
            .description("Private IPv4 block every network Hohenheim creates for an app, a database link or a build"
                + " takes its own small block from, past every block the host's Docker networks and routes already"
                + " use. Networks that exist keep their addresses")
            .build();

        public static final SettingDefinition<Integer> PREFIX_LENGTH = GROUP
            .buildSetting("prefix_length", Integer.class)
            .hostOnly()
            .defaultValue(27)
            .label("App network size")
            .description("Prefix length of each network's block: /27 holds 29 containers besides the gateway, which"
                + " covers an app's own containers, the two ends of a link and the services of a stack")
            .build();

        public static final SettingDefinition<Integer> FREE_WARNING = GROUP
            .buildSetting("free_warning", Integer.class)
            .defaultValue(20)
            .label("Free app networks warning")
            .description("The dashboard warns about a host once fewer free networks than this are left in its"
                + " address range; 0 never warns")
            .build();

        private static final MicrocopyKey BLOCK_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Networks.class, "setting_network_blocks");

        /** The most networks one range may divide into, which bounds every walk over its blocks. */
        public static final int MOST_NETWORKS = 65536;

        /**
         * @return why a range and network size cannot be used (not a private IPv4 block, a size outside the range or
         *         past /29, more than {@link #MOST_NETWORKS} networks), null when they can
         */
        public static @Nullable String problemWith(@Nullable String text, @Nullable Integer prefix) {
            IpRanges.Range range = AccessRuleModel.parseNetwork(text);
            if (range == null || range.network().length != 4 || IpRanges.RFC1918.stream().noneMatch(
                    block -> block.prefixLength() <= range.prefixLength() && block.matches(range.network()))) {
                return ADDRESS_RANGE.getPath() + " '" + text + "' is not a private IPv4 block";
            }
            if (prefix == null || prefix < range.prefixLength() || prefix > SMALLEST_PREFIX
                    || (1L << (prefix - range.prefixLength())) > MOST_NETWORKS) {
                return PREFIX_LENGTH.getPath() + " " + prefix + " does not divide " + text + " into 1 to "
                    + MOST_NETWORKS + " networks of at least a /" + SMALLEST_PREFIX;
            }
            return null;
        }

        /** The range must be a private IPv4 block that the network size divides into a bounded number of networks. */
        public static final SettingsRule BLOCKS = SettingsRule.named("hohenheim_networks_blocks")
            .reads(ADDRESS_RANGE, PREFIX_LENGTH)
            .check(proposed -> problemWith(proposed.get(ADDRESS_RANGE), proposed.get(PREFIX_LENGTH)))
            .says(BLOCK_WORDS.copy().withArg("smallest", SMALLEST_PREFIX).withArg("most", MOST_NETWORKS))
            .addTo(Zenit.SETTINGS_VALUES);

        /**
         * The range every network of one's own takes its block from; apart from the app networks' range, so an
         * operator's network never shares the numbers a deploy hands out.
         */
        public static final SettingDefinition<String> OWN_RANGE = GROUP
            .buildSetting("own_range", String.class)
            .hostOnly()
            .defaultValue("10.10.0.0/16")
            .label("Range of networks of one's own")
            .description("Private IPv4 block every network an operator makes on a server takes its own block from,"
                + " past every block that server already uses. Networks that exist keep their addresses")
            .build();

        /** The size of a network of one's own's block. */
        public static final SettingDefinition<Integer> OWN_PREFIX_LENGTH = GROUP
            .buildSetting("own_prefix_length", Integer.class)
            .hostOnly()
            .defaultValue(24)
            .label("Size of a network of one's own")
            .description("Prefix length of each network of one's own: /24 holds 244 apps besides its gateway, its way"
                + " in and the corners the engines hand out themselves")
            .build();

        /** The ending every name on a network of one's own ends in; its zone is answered only inside. */
        public static final SettingDefinition<String> NAME_ENDING = GROUP
            .buildSetting("name_ending", String.class)
            .hostOnly()
            .defaultValue("internal")
            .label("Ending of names on networks")
            .description("Names of apps on a network of one's own are <app>.<network>.<ending>; the ending's zone is"
                + " answered only to the networks, never on a public address")
            .build();

        /** The longest ending: an app's and a network's 40-character labels and their dots still fit 253. */
        public static final int LONGEST_NAME_ENDING = 253 - 2 * 41;

        /**
         * @return why an ending cannot be used (not DNS labels of letters, digits and hyphens joined by dots, or
         *         longer than {@link #LONGEST_NAME_ENDING}), null when it can; blank is the default
         */
        public static @Nullable String nameEndingProblem(@Nullable String text) {
            if (text == null || text.isBlank()) {
                return null;
            }
            String ending = text.trim();
            if (ending.startsWith(".") || ending.length() > LONGEST_NAME_ENDING
                    || !Hostnames.isValidLabelSequence(ending)) {
                return NAME_ENDING.getPath() + " '" + text + "' is not DNS labels joined by dots of at most "
                    + LONGEST_NAME_ENDING + " characters";
            }
            return null;
        }

        private static final MicrocopyKey NAME_ENDING_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Networks.class, "setting_network_name_ending");

        /** The ending is DNS labels: letters, digits and hyphens, dots between them, short enough for every name. */
        public static final SettingsRule NAME_ENDING_LABELS = SettingsRule.named("hohenheim_networks_name_ending")
            .reads(NAME_ENDING)
            .check(proposed -> nameEndingProblem(proposed.get(NAME_ENDING)))
            .says(NAME_ENDING_WORDS.copy().withArg("longest", LONGEST_NAME_ENDING))
            .addTo(Zenit.SETTINGS_VALUES);

        /**
         * Where the inside DNS listener binds: loopback, so only the server's own forwarders reach it.
         *
         * AIDEV-NOTE: a network's forwarder asks this address, so a server that is not the controller's own machine
         * gets names only when this names an address it reaches (OwnNetworkState.forwarderTarget); loopback leaves
         * such a server's networks without names, never with a public listener.
         */
        public static final SettingDefinition<String> INSIDE_DNS_BIND = GROUP
            .buildSetting("inside_dns_bind", String.class)
            .hostOnly()
            .defaultValue("127.0.0.1")
            .label("Inside name server address")
            .description("Address the name server answering the names on networks listens on; only the networks'"
                + " own forwarders ask it")
            .build();

        /** The inside DNS listener's port, 0 for none. */
        public static final SettingDefinition<Integer> INSIDE_DNS_PORT = GROUP
            .buildSetting("inside_dns_port", Integer.class)
            .hostOnly()
            .defaultValue(5354)
            .label("Inside name server port")
            .description("Port of the name server answering the names on networks, UDP and TCP; 0 answers no names")
            .build();

        /**
         * The network interface of the server's own VPN client, whose address the devices' names are answered on.
         *
         * AIDEV-NOTE: read, never written: Hohenheim neither starts nor changes the host's VPN client. NetBird names
         * its interface wt0; a server that is no device of the VPN simply has no such interface.
         */
        public static final SettingDefinition<String> VPN_INTERFACE = GROUP
            .buildSetting("vpn_interface", String.class)
            .hostOnly()
            .defaultValue("wt0")
            .label("VPN interface")
            .description("Network interface of this server's own VPN client; the devices of the VPN ask its address,"
                + " on the inside name server port, for their names. Empty answers them nowhere")
            .build();
    }

    // --- Incus daemons shared with other controllers ---
    public abstract class Incus {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("incus")
            .label(Microcopy.of("settings.hohenheim.incus.label"))
            .describe(Microcopy.of("settings.hohenheim.incus.help"))
            .icon("server");

        public static final SettingDefinition<Boolean> REAP_DEPARTED_CONTROLLERS = GROUP
            .buildSetting("reap_departed_controllers", Boolean.class)
            .defaultValue(true)
            .label("Reap departed controllers' shared objects")
            .description("Remove the isolation ACL, extra-NIC bridge and presence marker "
                + "of a controller that left a presence stamp on this daemon, has not "
                + "refreshed it for the grace period, and has nothing referencing those "
                + "objects. Objects with NO presence stamp are never removed by this, "
                + "whatever their age. Off makes every sweep report-only")
            .build();

        public static final SettingDefinition<Integer> CONTROLLER_PRESENCE_GRACE_HOURS = GROUP
            .buildSetting("controller_presence_grace_hours", Integer.class)
            .defaultValue(168)
            .label("Controller presence grace")
            .suffix("h")
            .description("How long another controller's presence stamp may go unrefreshed "
                + "before its unreferenced shared objects count as abandoned. A live "
                + "controller refreshes its stamp every 30 minutes, so this is also how "
                + "many consecutive refresh failures it may survive. 0 or less disables "
                + "reaping entirely -- expiry can then never be proven")
            .build();
    }

    // --- Instance networking (public game-port pre-allocation) ---
    public abstract class Instances {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("instances")
            .label(Microcopy.of("settings.hohenheim.instances.label"))
            .describe(Microcopy.of("settings.hohenheim.instances.help"))
            .icon("box");

        public static final SettingDefinition<Integer> PUBLIC_PORT_FIRST = GROUP
            .buildSetting("public_port_first", Integer.class)
            .hostOnly()
            .defaultValue(30000)
            .description("First host port of the pre-allocation window for declared "
                + "public/UDP instance publications. Keep the window clear of the kernel "
                + "ephemeral range (32768-60999). Must be above 1024 and leave room for "
                + "the whole window below 65536")
            .build();

        public static final SettingDefinition<Integer> PUBLIC_PORT_COUNT = GROUP
            .buildSetting("public_port_count", Integer.class)
            .hostOnly()
            .defaultValue(2000)
            .description("Size of the pre-allocation window; allocation refuses loudly "
                + "when every port in it is claimed or observed bound")
            .build();

        /** The highest TCP/UDP port number. */
        public static final int MAX_PORT = 65535;

        private static final MicrocopyKey PUBLIC_PORT_WINDOW_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Instances.class, "setting_public_port_window");

        /**
         * The pre-allocation window must be a real, unprivileged port range.
         *
         * AIDEV-NOTE: PortPublications used to REPLACE a first port of 1024 or less with 30000
         * (and a non-positive count with 2000) without a word, so the window an operator set
         * was not the window in force and nothing said so. This rule refuses the save (and a
         * settings file that says so, at load) by name instead.
         */
        public static final SettingsRule PUBLIC_PORT_WINDOW =
            SettingsRule.named("hohenheim_instances_public_port_window")
                .reads(PUBLIC_PORT_FIRST, PUBLIC_PORT_COUNT)
                .check(proposed -> {
                    Integer first = proposed.get(PUBLIC_PORT_FIRST);
                    Integer count = proposed.get(PUBLIC_PORT_COUNT);
                    if (first == null || count == null) {
                        return "instances.public_port_first and public_port_count are both required";
                    }
                    if (first <= 1024 || count < 1 || (long) first + count - 1 > MAX_PORT) {
                        return "the public port window " + first + " + " + count + " ports is not inside"
                            + " 1025-" + MAX_PORT;
                    }
                    return null;
                })
                .says(PUBLIC_PORT_WINDOW_WORDS.copy().withArg("max", MAX_PORT))
                .addTo(Zenit.SETTINGS_VALUES);
    }

    // --- Sandboxed builders ---
    public abstract class Builds {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("builds")
            .label(Microcopy.of("settings.hohenheim.builds.label"))
            .describe(Microcopy.of("settings.hohenheim.builds.help"))
            .icon("hammer");

        // AIDEV-NOTE: a DAEMONLESS builder is the whole point and this setting must never
        // be pointed at one that needs the Docker socket. Kaniko builds a Dockerfile from
        // inside an ordinary container -- no daemon, no privileged mode, no userns -- and
        // was MEASURED to work under the full ContainerHardening baseline (drop-ALL plus
        // the SERVICE set, no-new-privileges, the pids cap). "docker:dind" or anything
        // else that wants /var/run/docker.sock cannot be made to work here: the socket is
        // a host bind mount and createContainer refuses those structurally.
        public static final SettingDefinition<String> BUILDER_IMAGE = GROUP
            .buildSetting("builder_image", String.class)
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .defaultValue("gcr.io/kaniko-project/executor:v1.23.2")
            .description("Daemonless image-builder used for Dockerfile builds. It must be "
                + "able to build without the Docker daemon: the sandbox has no socket, no "
                + "privileges and no route to the control plane")
            .build();

        // AIDEV-NOTE: the DETECTOR image is deliberately a plain base image, not a
        // "nixpacks image": the pinned STATIC nixpacks binary is staged into it at phase
        // start (NixpacksDistribution), so the image only has to provide a shell. The
        // phase runs with NO network at all -- detection parses hostile tenant files and
        // has no business fetching anything.
        public static final SettingDefinition<String> DETECTOR_IMAGE = GROUP
            .buildSetting("detector_image", String.class)
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .defaultValue("alpine:3.21")
            .description("Base image the nixpacks detection phase runs in. It only needs "
                + "a POSIX shell; the pinned nixpacks binary is staged in by the sandbox "
                + "and the phase runs without any network")
            .build();

        public static final SettingDefinition<String> NIXPACKS_VERSION = GROUP
            .buildSetting("nixpacks_version", String.class)
            .hostOnly()
            .defaultValue("1.41.0")
            .description("Pinned nixpacks release the buildpack lane detects with. Bump "
                + "it together with nixpacks_sha256 -- a mismatched pair refuses every "
                + "nixpacks build")
            .build();

        private static final MicrocopyKey NIXPACKS_RELEASE_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Builds.class, "setting_nixpacks_release_version");

        // The version selects the cached executable's directory and forms the release URL.
        public static final SettingsRule NIXPACKS_RELEASE_VERSION =
            SettingsRule.named("hohenheim_builds_nixpacks_release_version")
                .reads(NIXPACKS_VERSION)
                .check(proposed -> {
                    String version = proposed.get(NIXPACKS_VERSION);
                    return version != null && version.matches("[0-9]+\\.[0-9]+\\.[0-9]+") ? null
                        : "builds.nixpacks_version must be a numeric major.minor.patch release";
                })
                .says(NIXPACKS_RELEASE_WORDS.copy())
                .addTo(Zenit.SETTINGS_VALUES);

        public static final SettingDefinition<String> NIXPACKS_SHA256 = GROUP
            .buildSetting("nixpacks_sha256", String.class)
            .hostOnly()
            .defaultValue("0f55de7874507b9cf7502113120bd96f2ab6979f78d10eaf2eb2ade9207b3af6")
            .description("sha256 of the pinned nixpacks x86_64-musl release archive. The "
                + "download is verified against it before anything is extracted; a "
                + "mismatch refuses the build")
            .build();

        public static final SettingDefinition<Double> CPU_LIMIT = GROUP
            .buildSetting(InstanceKindFields.CPU_LIMIT, Double.class)
            .defaultValue(2.0)
            .description("CPUs one build may use (1.5 = one and a half cores)")
            .build();

        public static final SettingDefinition<Integer> MEMORY_LIMIT_MB = GROUP
            .buildSetting(InstanceKindFields.MEMORY_LIMIT_MB, Integer.class)
            .defaultValue(2048)
            .byteSize(ByteUnit.MEGABYTE)
            .description("Memory ceiling of one build container; the kernel OOM-kills the "
                + "build rather than the host")
            .build();

        public static final SettingDefinition<Integer> DISK_LIMIT_MB = GROUP
            .buildSetting("disk_limit_mb", Integer.class)
            .inputName("build_disk_limit_mb")
            .defaultValue(4096)
            .byteSize(ByteUnit.MEGABYTE)
            .description("Ceiling on the build container's writable layer, on the build "
                + "context pushed in and on the artifact read back out. A watchdog polls "
                + "the daemon's own size accounting and kills a build that crosses it -- "
                + "an unbounded build is a one-line host-filling denial of service")
            .build();

        public static final SettingDefinition<Integer> TIMEOUT_SECONDS = GROUP
            .buildSetting("timeout_seconds", Integer.class)
            .inputName("build_timeout_seconds")
            .defaultValue(900)
            .suffix("s")
            .description("Wall-clock ceiling on one build; the sandbox kills and removes "
                + "the container when it is crossed and the operation records timed_out")
            .build();

        public static final SettingDefinition<Integer> PIDS_LIMIT = GROUP
            .buildSetting("pids_limit", Integer.class)
            .inputName("build_pids_limit")
            .defaultValue(256)
            .description("Process ceiling inside one build container. This can only ever "
                + "TIGHTEN hohenheim.security.container_pids_limit, never raise it")
            .build();

        public static final SettingDefinition<Integer> MAX_ARTIFACT_MB = GROUP
            .buildSetting("max_artifact_mb", Integer.class)
            .inputName("build_max_artifact_mb")
            .defaultValue(1024)
            .byteSize(ByteUnit.MEGABYTE)
            .description("Upper bound for the image tar read back out of a build "
                + "sandbox. The read is buffered through controller memory (the same "
                + "limitation snapshot capture has), so this cap is the heap guard: a "
                + "larger artifact FAILS the build instead of taking the controller down")
            .build();

        public static final SettingDefinition<Integer> MAX_UPLOAD_MB = GROUP
            .buildSetting("max_upload_mb", Integer.class)
            .inputName("build_max_upload_mb")
            .defaultValue(512)
            .byteSize(ByteUnit.MEGABYTE)
            .description("Upper bound for an artifact uploaded to be released. "
                + "Deliberately NOT max_artifact_mb: that one guards the heap because the "
                + "image tar is read through controller memory, while an upload is streamed "
                + "straight to disk and never enters the heap, so this cap guards DISK")
            .build();

        public static final SettingDefinition<Integer> LOG_LIMIT_KB = GROUP
            .buildSetting("log_limit_kb", Integer.class)
            .inputName("build_log_limit_kb")
            .defaultValue(512)
            .byteSize(ByteUnit.KILOBYTE)
            .description("Captured build log kept on the build operation. Output past the "
                + "cap is dropped with a marker line -- a build that prints forever must "
                + "not fill the control-plane database")
            .build();

        public static final SettingDefinition<Integer> HISTORY_PER_OWNER = GROUP
            .buildSetting("history_per_owner", Integer.class)
            .inputName("build_history_per_owner")
            .defaultValue(50)
            .description("Build operations kept per owning record; older rows are pruned "
                + "when a build completes")
            .build();
    }

    // --- Health-gated releases ---
    public abstract class Releases {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("releases")
            .label(Microcopy.of("settings.hohenheim.releases.label"))
            .describe(Microcopy.of("settings.hohenheim.releases.help"))
            .icon("rocket");

        public static final SettingDefinition<Integer> PROBE_TIMEOUT_SECONDS = GROUP
            .buildSetting("probe_timeout_seconds", Integer.class)
            .inputName("release_probe_timeout_seconds")
            .defaultValue(60)
            .suffix("s")
            .description("How long a candidate release may take to answer its first "
                + "healthy HTTP response. A candidate that never does is destroyed and "
                + "the operation records failed; the prior release keeps serving")
            .build();

        public static final SettingDefinition<Integer> PROBE_INTERVAL_MS = GROUP
            .buildSetting("probe_interval_ms", Integer.class)
            .inputName("release_probe_interval_ms")
            .defaultValue(500)
            .suffix("ms")
            .description("Pause between health-probe attempts against the candidate's "
                + "published loopback port")
            .build();

        public static final SettingDefinition<Integer> DRAIN_SECONDS = GROUP
            .buildSetting("drain_seconds", Integer.class)
            .inputName("release_drain_seconds")
            .defaultValue(15)
            .suffix("s")
            .description("How long the superseded release keeps running after traffic "
                + "switched, so requests pinned to the outgoing routing generation "
                + "finish against a live upstream before the workload stops")
            .build();

        public static final SettingDefinition<Integer> HISTORY_PER_RECORD = GROUP
            .buildSetting("history_per_record", Integer.class)
            .inputName("release_history_per_record")
            .defaultValue(50)
            .description("Release operations kept per owning record; older rows are "
                + "pruned when an operation completes")
            .build();

        /** How many days a release's copy is kept (Jelle, 2026-12-17: "old safety copies can be deleted"). */
        public static final SettingDefinition<Integer> COPIES_DAYS = GROUP
            .buildSetting("copies_days", Integer.class)
            .inputName("release_copies_days")
            .defaultValue(7)
            .suffix("d")
            .description("How many days the copy of an app's kept folders that a release takes first is kept at most; "
                + "values below 1 fall back to the default")
            .build();

        /** How many of an app's release copies are kept at most (Jelle, 2026-12-17: "Even 20 sounds like too much"). */
        public static final SettingDefinition<Integer> COPIES_KEPT = GROUP
            .buildSetting("copies_kept", Integer.class)
            .inputName("release_copies_kept")
            .defaultValue(5)
            .description("How many releases' copies of its kept folders an app keeps at most, the newest; values below "
                + "1 fall back to the default")
            .build();

        /** From which share of their storage area an app's older release copies hold much (Jelle, 2027-01-02). */
        public static final SettingDefinition<Integer> COPIES_ROOM_PERCENT = GROUP
            .buildSetting("copies_room_percent", Integer.class)
            .inputName("release_copies_room_percent")
            .defaultValue(10)
            .suffix("%")
            .description("An app's older release copies go early once they hold this share of their storage area "
                + "together, or once that area is nearly full: only those a newer backup that was read back holds, "
                + "never the newest copy. 0 leaves the size out, so only a nearly full area makes them go early")
            .build();
    }

    // --- Preview deployments ---
    public abstract class Previews {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("previews")
            .label(Microcopy.of("settings.hohenheim.previews.label"))
            .describe(Microcopy.of("settings.hohenheim.previews.help"))
            .icon("flask");

        public static final SettingDefinition<String> BASE_DOMAIN = GROUP
            .buildSetting("base_domain", String.class)
            .inputName("preview_base_hostname")
            .description("The domain generated preview hostnames live under "
                + "(<site>--<ref>.<base_domain>). Previews REFUSE to deploy while this "
                + "is unset. TLS rides a wildcard certificate over this domain; previews "
                + "never request their own certificates")
            .build();

        public static final SettingDefinition<Integer> LIFETIME_MINUTES = GROUP
            .buildSetting("lifetime_minutes", Integer.class)
            .inputName("preview_lifetime_minutes")
            .defaultValue(1440)
            .suffix("min")
            .description("How long a preview lives before the expiry sweep reclaims its "
                + "instance, hostname and DNS rows. Redeploying the same ref extends the "
                + "window; values below 1 fall back to the default")
            .build();

        public static final SettingDefinition<Integer> MAX_PER_OWNER = GROUP
            .buildSetting("max_per_owner", Integer.class)
            .inputName("previews_per_owner")
            .defaultValue(3)
            .description("Concurrent live previews one owner (a manage-grant subject "
                + "set; a project is one owner) may hold, enforced through the atomic "
                + "quota ledger. 0 or less means NO cap; usage is charged either way")
            .build();
    }

    // --- Personal dev namespaces: <project>.<handle>.<base_domain> ---
    public abstract class Dev {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("dev")
            .label(Microcopy.of("settings.hohenheim.dev.label"))
            .describe(Microcopy.of("settings.hohenheim.dev.help"))
            .icon("flask");

        public static final SettingDefinition<String> BASE_DOMAIN = GROUP
            .buildSetting("base_domain", String.class)
            .inputName("dev_base_hostname")
            .description("The fixed tail of every person's dev namespace: a person with the handle roel gets every "
                + "name one label under roel.<base_domain>, and a project folio registered by him is served at "
                + "folio.roel.<base_domain>. Unset turns personal dev namespaces off; a registration with a "
                + "personal key is then refused saying so")
            .build();

        public static final SettingDefinition<Integer> NAMES_PER_ACCOUNT = GROUP
            .buildSetting("names_per_account", Integer.class)
            .inputName("dev_names_per_account")
            .defaultValue(10)
            .description("How many names one person's dev namespace may serve at once; a registration past it is "
                + "refused until a name is released. Re-registering a name already live never counts twice. "
                + "Values below 1 fall back to the default")
            .build();
    }

    // --- Instance file manager ---
    public abstract class Files {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("files")
            .label(Microcopy.of("settings.hohenheim.files.label"))
            .describe(Microcopy.of("settings.hohenheim.files.help"))
            .icon("folder-tree");

        public static final SettingDefinition<Integer> MAX_FILE_KB = GROUP
            .buildSetting("max_file_kb", Integer.class)
            .inputName("file_manager_max_file_kb")
            .defaultValue(8192)
            .byteSize(ByteUnit.KILOBYTE)
            .description("Upper bound for one file read or written through the file "
                + "manager. Enforced DURING the transfer in both directions: an oversized "
                + "download aborts mid-read and an oversized upload is refused before a "
                + "single byte reaches the workload, so a partial file never lands")
            .build();

        public static final SettingDefinition<Integer> MAX_ENTRIES = GROUP
            .buildSetting("max_entries", Integer.class)
            .inputName("file_manager_max_entries")
            .defaultValue(2000)
            .description("Upper bound on the entries one directory listing returns. A "
                + "directory with more refuses to list rather than returning a truncated "
                + "listing that reads like a complete one")
            .build();

        /** AIDEV-NOTE: an archive bomb's bound; 3 million files is a real game world, so the default holds more. */
        public static final SettingDefinition<Integer> MAX_ARCHIVE_ENTRIES = GROUP
            .buildSetting("max_archive_entries", Integer.class)
            .hostOnly()
            .defaultValue(5_000_000)
            .description("Upper bound on the entries one archive unpacked through the file manager may hold. An "
                + "archive with more is refused before anything of it is written")
            .build();

        public static final SettingDefinition<Integer> MAX_UNPACKED_GB = GROUP
            .buildSetting("max_unpacked_gb", Integer.class)
            .hostOnly()
            .defaultValue(512)
            .byteSize(ByteUnit.GIGABYTE)
            .description("Upper bound on what one archive unpacked or packed through the file manager may hold, all "
                + "its files together, counted as it is read; the archive itself and one file of it too. An archive "
                + "holding more is refused before anything of it is written")
            .build();

        /**
         * AIDEV-NOTE: host-only, like every path of the host's own disk; the mount follows it at its next use
         * ({@code Storages.mountLocalFollowing}), moving no file, so a change starts an empty folder there.
         */
        public static final SettingDefinition<String> SITE_FILES_DIRECTORY = GROUP
            .buildSetting("site_files_directory", String.class)
            .hostOnly()
            .defaultValue("data/site-files")
            .filesystemPath(HohenheimPaths.SERVER_FILES, PathKind.DIRECTORY)
            .description("The folder on this host keeping the files of every site that serves its own files and names "
                + "no other storage. A relative path starts from the folder Hohenheim was started in")
            .build();

        public static final SettingDefinition<Integer> MAX_SITE_FILES_MB = GROUP
            .buildSetting("max_site_files_mb", Integer.class)
            .hostOnly()
            .defaultValue(4096)
            .byteSize(ByteUnit.MEGABYTE)
            .description("The limit of a site's own files when the site names none of its own (its Own files limit, "
                + "which an administrator sets on the site). An upload that would pass a site's limit is refused whole; "
                + "the files already kept stay")
            .build();
    }

    // --- SFTP to app files ---
    // AIDEV-NOTE: every value is host-only: the server binds a port and decides what reaches a host's files, which is
    // power over the host (the 2026-10-07 setting-authority rule), and each one is read when the server starts. Since
    // 2026-12-16 ENABLED is only the install's initial value: the local server's switch (servers.serves_sftp, its page
    // and server_set) decides once an administrator moved it, at once (HohenheimSftp.switchedOn).
    public abstract class Sftp {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("sftp")
            .label(Microcopy.of("settings.hohenheim.sftp.label"))
            .describe(Microcopy.of("settings.hohenheim.sftp.help"))
            .icon("folder-tree");

        public static final SettingDefinition<Boolean> ENABLED = GROUP.buildSetting("enabled", Boolean.class)
            .hostOnly()
            .defaultValue(false)
            .description("Whether SFTP is on when Hohenheim is installed (--sftp): Hohenheim's own SFTP server for app "
                + "files and shared folders, where accounts sign in with an SFTP password (an API key) or their SSH "
                + "key under the same files.read and files.write checks as the Files tab, never the host's sshd or its "
                + "Linux accounts. Once an administrator switches it on the local server's page, that switch decides")
            .restartRequired()
            .build();

        public static final SettingDefinition<Integer> PORT = GROUP.buildSetting("port", Integer.class)
            .hostOnly()
            .defaultValue(2022)
            .description("TCP port the SFTP server listens on. While SFTP is on, this port also joins the SSH ban "
                + "rule (security.nftables_ssh_ports), so an address banned for SSH brute force is dropped here too")
            .restartRequired()
            .build();

        public static final SettingDefinition<String> BIND_ADDRESS = GROUP.buildSetting("bind_address", String.class)
            .hostOnly()
            .description("Address the SFTP server binds to; blank listens on every address")
            .restartRequired()
            .build();

        public static final SettingDefinition<String> PUBLIC_HOST = GROUP.buildSetting("public_host", String.class)
            .hostOnly()
            .description("The address the Files tab tells people to connect to; blank shows the address the "
                + "admin page itself was opened on")
            .build();

        public static final SettingDefinition<Integer> MAX_SESSIONS = GROUP.buildSetting("max_sessions", Integer.class)
            .hostOnly()
            .defaultValue(32)
            .description("Open SFTP sessions across all accounts; one more is refused when it signs in")
            .restartRequired()
            .build();

        public static final SettingDefinition<Integer> MAX_SESSIONS_PER_ACCOUNT = GROUP
            .buildSetting("max_sessions_per_account", Integer.class)
            .hostOnly()
            .defaultValue(4)
            .description("Open SFTP sessions of one account")
            .restartRequired()
            .build();

        public static final SettingDefinition<Integer> IDLE_TIMEOUT_MINUTES = GROUP
            .buildSetting("idle_timeout_minutes", Integer.class)
            .hostOnly()
            .defaultValue(15)
            .suffix("min")
            .description("A session without traffic for this long is closed")
            .restartRequired()
            .build();
    }

    // --- Instance snapshots and backups ---
    public abstract class Backup {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("backup")
            .label(Microcopy.of("settings.hohenheim.backup.label"))
            .describe(Microcopy.of("settings.hohenheim.backup.help"))
            .icon("box-archive");

        public static final SettingDefinition<String> SNAPSHOT_PATH = GROUP
            .buildSetting("snapshot_path", String.class)
            .hostOnly()
            .defaultValue("data/snapshots")
            .filesystemPath(HohenheimPaths.SERVER_FILES, PathKind.DIRECTORY)
            .description("Directory for instance snapshots. A snapshot is NOT a backup: it "
                + "lives on the controller host and dies with it; only backup exports "
                + "leave the failure domain")
            .build();

        public static final SettingDefinition<String> STAGING_PATH = GROUP
            .buildSetting("staging_path", String.class)
            .hostOnly()
            .defaultValue("data/backup-staging")
            .filesystemPath(HohenheimPaths.SERVER_FILES, PathKind.DIRECTORY)
            .description("Working directory for building and verifying backup archives "
                + "before they are uploaded to their target; a backup to or restore from a storage on a further "
                + "storage area of this server works in that area's own staging folder instead")
            .build();

        public static final SettingDefinition<Integer> RETENTION = GROUP
            .buildSetting("retention", Integer.class)
            .inputName("backup_retention")
            .defaultValue(7)
            .description("Number of completed backups to keep per instance (the managed-"
                + "database retention pattern); 0 or less keeps everything")
            .build();

        public static final SettingDefinition<Integer> SNAPSHOT_RETENTION = GROUP
            .buildSetting("snapshot_retention", Integer.class)
            .defaultValue(7)
            .description("Number of completed snapshots to keep per instance, pruned when a "
                + "new one completes (the same count-based rule as backup retention); 0 or "
                + "less keeps everything, which on a pool-backed host is a disk-exhaustion "
                + "path nothing else closes")
            .build();

        public static final SettingDefinition<Integer> STALE_AFTER_DAYS = GROUP
            .buildSetting("stale_after_days", Integer.class)
            .inputName("backup_stale_after_days")
            .defaultValue(7)
            .suffix("d")
            .description("Days without a COMPLETED backup before an instance with a "
                + "configured backup target raises a dashboard attention item (an "
                + "instance with a target but no completed backup at all always "
                + "raises one); 0 or less disables the freshness check")
            .build();

        public static final SettingDefinition<Integer> MAX_ARCHIVE_MB = GROUP
            .buildSetting("max_archive_mb", Integer.class)
            .inputName("backup_max_archive_mb")
            .defaultValue(1024)
            .byteSize(ByteUnit.MEGABYTE)
            .description("Upper bound for one volume archive a snapshot, an export or a move writes. A backup is "
                + "bounded by the room on its staging disk instead (staging_path), since its capture streams there; "
                + "a volume larger than this refuses to snapshot instead of filling the snapshot disk")
            .build();

        public static final SettingDefinition<Integer> BORG_MEMORY_MB = GROUP
            .buildSetting("borg_memory_mb", Integer.class)
            .inputName("backup_borg_memory_mb")
            .defaultValue(1024)
            .byteSize(ByteUnit.MEGABYTE)
            .description("Memory one Borg helper may use, without swap: the kernel ends a run that needs more and the "
                + "run says so. 1 GB holds about a million files")
            .build();

        public static final SettingDefinition<Integer> BORG_CACHE_MB = GROUP
            .buildSetting("borg_cache_mb", Integer.class)
            .inputName("backup_borg_cache_mb")
            .defaultValue(2048)
            .byteSize(ByteUnit.MEGABYTE)
            .description("The most Borg's cache of one repository may hold on one server; the daily check removes one "
                + "that holds more, and Borg rebuilds it from the repository at its next run. 2 GB is about ten "
                + "million files")
            .build();
    }

    // --- Sandboxes ---
    /**
     * The installation's limits of an app's task sandboxes: which images one may run and how large one is.
     *
     * AIDEV-NOTE: every limit here is Hohenheim's, enforced by it and never taken from the app that asks: an app asks
     * only an image of this list and a memory up to {@link #MEMORY_MB}. The list ships empty, so no app gets a sandbox
     * until an operator names an image here AND allows the app (ApplicationKind's sandbox allowance).
     */
    public abstract class Sandboxes {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("sandboxes")
            .label(Microcopy.of("settings.hohenheim.sandboxes.label"))
            .describe(Microcopy.of("settings.hohenheim.sandboxes.help"))
            .icon("box");

        public static final SettingDefinition<String> ALLOWED_IMAGES = GROUP
            .buildSetting("allowed_images", String.class)
            .inputName("sandbox_allowed_images")
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .defaultValue("")
            .description("The images a sandbox may run, one per line, each pinned by its digest "
                + "(python:3.13-alpine@sha256:...); a line without a digest is never run")
            .build();

        public static final SettingDefinition<Integer> MEMORY_MB = GROUP
            .buildSetting("memory_mb", Integer.class)
            .inputName("sandbox_memory_mb")
            .defaultValue(256)
            .byteSize(ByteUnit.MEGABYTE)
            .description("The memory of one sandbox, and the most one may ask; past it its process is killed")
            .build();

        public static final SettingDefinition<Integer> CPU_PERCENT = GROUP
            .buildSetting("cpu_percent", Integer.class)
            .inputName("sandbox_cpu_percent")
            .defaultValue(100)
            .suffix("%")
            .description("The CPU one sandbox may use, in percent of one core")
            .build();

        public static final SettingDefinition<Integer> PIDS = GROUP
            .buildSetting("pids", Integer.class)
            .inputName("sandbox_pids")
            .defaultValue(64)
            .description("The most processes one sandbox may have at once; it can only tighten "
                + "hohenheim.security.container_pids_limit")
            .build();

        public static final SettingDefinition<Integer> WORK_MB = GROUP
            .buildSetting("work_mb", Integer.class)
            .inputName("sandbox_work_mb")
            .defaultValue(64)
            .byteSize(ByteUnit.MEGABYTE)
            .description("The size of one sandbox's working folder, held in memory")
            .build();

        public static final SettingDefinition<Integer> TMP_MB = GROUP
            .buildSetting("tmp_mb", Integer.class)
            .inputName("sandbox_tmp_mb")
            .defaultValue(16)
            .byteSize(ByteUnit.MEGABYTE)
            .description("The size of one sandbox's /tmp, held in memory")
            .build();

        public static final SettingDefinition<Integer> OUTPUT_KB = GROUP
            .buildSetting("output_kb", Integer.class)
            .inputName("sandbox_output_kb")
            .defaultValue(1024)
            .byteSize(ByteUnit.KILOBYTE)
            .description("The most output of one command an app is given; the rest is counted and dropped")
            .build();

        /**
         * The largest {@link #FILE_KB} an operator may set: a put holds its file in memory as it moves it, about four
         * copies at worst, for each of an app's requests in flight (SandboxApi.IN_FLIGHT_PER_APP, 4), so 16 MB keeps
         * one app's files under 256 MB of the server's memory.
         */
        public static final int MAX_FILE_KB = 16 * 1024;

        public static final SettingDefinition<Integer> FILE_KB = GROUP
            .buildSetting("file_kb", Integer.class)
            .inputName("sandbox_file_kb")
            .defaultValue(8192)
            .byteSize(ByteUnit.KILOBYTE)
            .description("The largest file an app may put into a sandbox or get out of it; at least 1 KB, at most "
                + "16 MB")
            .build();

        private static final MicrocopyKey FILE_KB_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Sandboxes.class, "setting_sandbox_file_kb");

        /** Refuses a file limit outside 1 KB to {@link #MAX_FILE_KB}, judged against the proposed state. */
        public static final SettingsRule FILE_KB_IN_RANGE = SettingsRule.named("hohenheim_sandboxes_file_kb")
            .reads(FILE_KB)
            .check(proposed -> {
                Integer kb = proposed.get(FILE_KB);
                return kb == null || kb >= 1 && kb <= MAX_FILE_KB ? null
                    : "sandboxes.file_kb is " + kb + "; it must be between 1 and " + MAX_FILE_KB;
            })
            .says(FILE_KB_WORDS.copy())
            .addTo(Zenit.SETTINGS_VALUES);

        public static final SettingDefinition<Integer> IDLE_MINUTES = GROUP
            .buildSetting("idle_minutes", Integer.class)
            .inputName("sandbox_idle_minutes")
            .defaultValue(15)
            .suffix("min")
            .description("A sandbox unused this long is destroyed")
            .build();

        public static final SettingDefinition<Integer> TIMEOUT_SECONDS = GROUP
            .buildSetting("timeout_seconds", Integer.class)
            .inputName("sandbox_timeout_seconds")
            .defaultValue(300)
            .suffix("s")
            .description("The longest one command may run; an app may ask a shorter time")
            .build();

        /**
         * The port of the sandbox door, the listener of its own that serves the sandbox routes alone to the apps of
         * this server that hold a sandbox budget; it listens on the local Docker daemon's default bridge gateway.
         */
        public static final SettingDefinition<Integer> DOOR_PORT = GROUP
            .buildSetting("door_port", Integer.class)
            .inputName("sandbox_door_port")
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .defaultValue(3101)
            .description("The port of the sandbox door: the apps of this server with a sandbox budget reach the "
                + "sandbox API there, and nothing else of Hohenheim; from 1 to 65535")
            .build();

        private static final MicrocopyKey DOOR_PORT_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Sandboxes.class, "setting_sandbox_door_port");

        /** Refuses a door port outside 1 to {@link Instances#MAX_PORT}, judged against the proposed state. */
        public static final SettingsRule DOOR_PORT_IN_RANGE = SettingsRule.named("hohenheim_sandboxes_door_port")
            .reads(DOOR_PORT)
            .check(proposed -> {
                Integer port = proposed.get(DOOR_PORT);
                return port == null || port >= 1 && port <= Instances.MAX_PORT ? null
                    : "sandboxes.door_port is " + port + "; it must be between 1 and " + Instances.MAX_PORT;
            })
            .says(DOOR_PORT_WORDS.copy().withArg("max", Instances.MAX_PORT))
            .addTo(Zenit.SETTINGS_VALUES);

        /**
         * The Incus images a computer may run, one per line as Incus names them (images:debian/13); an app asks one
         * by the whole line or without its remote. Empty, the default, gives no app a computer.
         */
        public static final SettingDefinition<String> COMPUTER_IMAGES = GROUP
            .buildSetting("computer_images", String.class)
            .inputName("sandbox_computer_images")
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .defaultValue("")
            .description("The Incus images a computer may run, one per line (images:debian/13)")
            .build();

        /** The one remote a computer's image is fetched from: the system container kind reads no other. */
        public static final String COMPUTER_IMAGE_REMOTE = "images";

        /** The longest image line any sandbox image list takes. */
        public static final int IMAGE_LINE_MAX = 255;

        private static final MicrocopyKey COMPUTER_IMAGES_WORDS = HohenheimMicrocopy.VIOLATIONS.copy()
            .declareKey(Sandboxes.class, "setting_computer_image_remote");

        /** @return the non-blank lines (or comma-separated parts) of a stored image list, trimmed */
        public static @NonNull List<String> imageLines(@Nullable Object raw) {
            List<String> lines = new ArrayList<>();
            if (raw == null) {
                return lines;
            }
            for (String part : String.valueOf(raw).split("[\\r\\n,]+")) {
                if (!part.isBlank()) {
                    lines.add(part.trim());
                }
            }
            return lines;
        }

        /**
         * THE image line rule of every sandbox image list, its settings rule and its readers alike.
         *
         * AIDEV-NOTE: printable ASCII alone, so a no-break or other Unicode space (which trim() and isWhitespace pass)
         * never makes a line that reads as one image and runs as another.
         *
         * @return whether the line is 1 to IMAGE_LINE_MAX printable ASCII characters without a space
         */
        public static boolean imageLineValid(@NonNull String line) {
            if (line.isEmpty() || line.length() > IMAGE_LINE_MAX) {
                return false;
            }
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c < 0x21 || c > 0x7E) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Refuses a computer image line that names a remote other than {@link #COMPUTER_IMAGE_REMOTE} or breaks
         * {@link #imageLineValid}: such a line would otherwise be read as another image or skipped, never as written.
         */
        public static final SettingsRule COMPUTER_IMAGES_FETCHABLE =
            SettingsRule.named("hohenheim_sandboxes_computer_images")
            .reads(COMPUTER_IMAGES)
            .check(proposed -> {
                for (String image : imageLines(proposed.get(COMPUTER_IMAGES))) {
                    int colon = image.indexOf(':');
                    boolean otherRemote = colon >= 0 && !COMPUTER_IMAGE_REMOTE.equals(image.substring(0, colon));
                    if (otherRemote || !imageLineValid(image)) {
                        return "sandboxes.computer_images lists a line of " + image.length()
                            + " characters which is no image of the " + COMPUTER_IMAGE_REMOTE + ": remote";
                    }
                }
                return null;
            })
            .says(COMPUTER_IMAGES_WORDS.copy().withArg("remote", COMPUTER_IMAGE_REMOTE + ":")
                .withArg("max", IMAGE_LINE_MAX))
            .addTo(Zenit.SETTINGS_VALUES);

        /**
         * The process limit every computer is made with: a fork bomb inside one stays inside it.
         *
         * AIDEV-NOTE: 1024 holds a debian/13 guest's own services and a shell's work with room to spare; the command
         * lane lowers a command's own cap to three quarters of it, so a command that fills its cap leaves the guest
         * room for the kill and the next command (measured on Daystrom, 2026-12-07).
         */
        public static final SettingDefinition<Integer> COMPUTER_PROCESS_LIMIT = GROUP
            .buildSetting("computer_process_limit", Integer.class)
            .inputName("sandbox_computer_process_limit")
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .defaultValue(1024)
            .description("The most processes one computer may hold at once")
            .build();

        /** How many days a computer may exist before the sweep removes it; 0, the default, keeps it until removed. */
        public static final SettingDefinition<Integer> COMPUTER_MAX_AGE_DAYS = GROUP
            .buildSetting("computer_max_age_days", Integer.class)
            .inputName("sandbox_computer_max_age_days")
            .writePermission(HohenheimSources.ADMIN_SYSTEM)
            .defaultValue(0)
            .suffix("d")
            .description("How many days a computer may exist before it is removed; 0 keeps it until it is removed")
            .build();
    }

    // --- The SSH trap ---
    // AIDEV-NOTE: ENABLED is an administrator's word that this server has a trap; SshTrapPlace alone reads it. It opens no
    // port of this server: server SshTrap makes the machine, and the kernel leads only blocked addresses there.
    // The trap itself and its passwords are a person's choice, never an assistant's, which reads what attackers typed.
    public abstract class SshTrap {
        public static final SettingGroup GROUP = HOHENHEIM.createGroup("ssh_trap")
            .label(Microcopy.of("settings.hohenheim.ssh_trap.label"))
            .describe(Microcopy.of("settings.hohenheim.ssh_trap.help"))
            .icon("shield-halved");

        public static final SettingDefinition<Boolean> ENABLED = GROUP.buildSetting("enabled", Boolean.class)
            .inputName("ssh_trap_enabled")
            .defaultValue(false)
            .notForAssistants("it makes a machine on this server and turns attackers' traffic, which a person decides")
            .description("Makes a small sealed virtual machine on this server that pretends to be an SSH server, and leads "
                + "the SSH of addresses that are blocked here to it instead of dropping it; off removes the machine, its "
                + "network and its firewall rules")
            .build();

        public static final SettingDefinition<Boolean> KEEP_PASSWORDS = GROUP.buildSetting("keep_passwords", Boolean.class)
            .inputName("ssh_trap_keep_passwords")
            .defaultValue(false)
            .notForAssistants("keeping strangers' passwords readable is for a person to answer for")
            .description("Keeps the passwords tried at the trap readable for 30 days; off forgets those kept, and only "
                + "how often a name was tried stays")
            .build();

        public static final SettingDefinition<Integer> PORT = GROUP.buildSetting("port", Integer.class)
            .inputName("ssh_trap_port")
            .hostOnly()
            .defaultValue(22)
            .description("TCP port of a pretend SSH server installed with tools/install-host.sh --ssh-trap on, without a "
                + "machine of its own; the trap in its own machine always answers at 22")
            .build();
    }
}
