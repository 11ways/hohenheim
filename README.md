# Hohenheim

Hohenheim is a reverse proxy and site dispatcher. It routes incoming HTTP/HTTPS
requests to backends based on hostname, and manages the lifecycle of those
backends: containers and virtual machines it manages, static files, arbitrary
proxied upstreams, or git-sourced apps it builds and deploys itself.

This is the **Java/Zenit rewrite** of the original Node.js/AlchemyMVC Hohenheim.
It has feature parity with the Node version and goes well beyond it:

- **Reverse proxy + site dispatcher**: a site has one typed **upstream**
  (`static`, `redirect`, `address`, `instance`, `tls_passthrough`,
  `dev-namespace`) and no opinion about how the thing upstream is run.
- **Instances** are the workloads: Docker containers, Incus system containers,
  KVM virtual machines, persistent workspaces and git-sourced applications with
  sandboxed image builds and health-gated releases.
- **Managed databases** (create, back up, attach to an instance).
- **Automatic HTTPS** via Let's Encrypt, including **wildcard certificates**
  through DNS-01.
- **Authoritative DNS server** (optional) — host your own zones, with **DNSSEC**,
  **hidden-primary/secondary federation**, and **dynamic DNS** (dyndns2), so you
  can drop a hosted DNS control panel entirely.
- **Dev tunnel** — expose a dev server running anywhere on a public
  `*.dev.example.com` subdomain with a valid certificate, ngrok-style.
- **Notifications**, an **automation API** (hashed `znit_` keys), **native IP
  banning** (threat scoring + nftables enforcement, spamservice-backed IP
  reputation), and a full admin UI.
- **Tools for assistants**: one MCP server, `/zn/mcp/hohenheim`, whose tools
  are the panel's own operations; see [`docs/mcp.md`](docs/mcp.md).

Each subsystem has a deeper design doc under [`docs/`](docs/).

## Requirements

### Java

- **JDK 25 or newer.** The server is compiled against Java 25.

### Database

- **SQLite by default.** Bundled via `sqlite-jdbc`; no external DB server. The
  file path is controlled by the `database.path` setting (default:
  `hohenheim.db` in the working directory). SQLite is recommended: Hohenheim is
  a single-node control plane whose whole state is one file (trivial to back up
  and move), and it never needs an external database to boot.
- **Other engines are supported.** Set `database.url` to a JDBC URL and
  Hohenheim uses that instead, inferring the engine from the scheme:
  PostgreSQL (`jdbc:postgresql://…`), MySQL/MariaDB (`jdbc:mysql://…` /
  `jdbc:mariadb://…`), Firebird (`jdbc:firebirdsql://…`), or DuckDB
  (`jdbc:duckdb:…`). Set `database.username` / `database.password` for the
  server engines. For CockroachDB (which shares PostgreSQL's URL scheme) set
  `database.engine = cockroach` explicitly. Use a server engine only if you
  need several Hohenheim instances sharing one config database; otherwise
  SQLite is the better fit.

### Git

- `git` on `PATH` if you plan to use git-sourced applications or workspaces.

### Docker

- Required for the `instances`, `databases` and `stacks` roles: application
  releases, managed database engines and stack services all run as containers.
  `tools/install-host.sh` installs Docker CE from Docker's apt repo whenever one
  of those roles is requested.

## Privileged ports

Hohenheim wants to listen on 80 and 443 (reverse proxy) and, if you enable the
DNS server, UDP **and** TCP 53. On Linux all of these are privileged ports and
a non-root process cannot bind them without help. A single capability,
`CAP_NET_BIND_SERVICE`, covers every one of them (TCP and UDP alike), so the
options below apply whether or not you run the DNS server.

**The JVM binary — not the `.jar` — is what needs permission.** A `.jar` is a
zip; capabilities are filesystem xattrs on the executable inode. You have four
realistic options:

### Option 1: Systemd `AmbientCapabilities` (recommended)

No file modification. systemd grants the capability to the process at exec
time:

```ini
[Service]
AmbientCapabilities=CAP_NET_BIND_SERVICE
```

See the [full unit file](#systemd) below. Survives JRE upgrades automatically.
Works on systemd 229+ (2016 and later).

### Option 2: Dedicated JRE copy with `setcap`

Equivalent of the Node `hohenode` pattern. You **cannot** just copy the `java`
launcher alone — it locates `libjli.so` / `libjvm.so` relative to its own
install directory via `/proc/self/exe`, so a stand-alone copy will fail with
`error while loading shared libraries: libjli.so`.

Instead, copy the whole JDK:

```bash
sudo cp -a /usr/lib/jvm/java-25-openjdk /opt/hohenheim-jdk
sudo setcap 'cap_net_bind_service=+ep' /opt/hohenheim-jdk/bin/java
```

Then point your launcher at `/opt/hohenheim-jdk/bin/java`. Symlinks do **not**
carry capabilities — the real binary must be the capable one. To strip the
capability later:

```bash
sudo setcap -r /opt/hohenheim-jdk/bin/java
```

### Option 3: Firewall redirect

Run Hohenheim unprivileged on high ports and DNAT 80/443 at the kernel:

```bash
# nftables
sudo nft add rule inet nat prerouting tcp dport 80  redirect to :8080
sudo nft add rule inet nat prerouting tcp dport 443 redirect to :8443

# or iptables
sudo iptables -t nat -A PREROUTING -p tcp --dport 80  -j REDIRECT --to-ports 8080
sudo iptables -t nat -A PREROUTING -p tcp --dport 443 -j REDIRECT --to-ports 8443
```

Set `hohenheim.proxy.http_port = 8080` and `hohenheim.proxy.https_port = 8443` in
`settings/local.dry` (the `proxy.*` group is Hohenheim's own, so it lives under
the `hohenheim` key). Clients see port 80/443 unchanged.

### Option 4: `authbind`

Legacy fallback: `authbind --deep java -jar hohenheim-server.jar`. Only helps
with `bind()`, nothing else. Option 1 supersedes it.

## Root grants

Hohenheim runs as an unprivileged service user and reaches for root through
`sudo -n` in one place: the privileged helper (nftables and the volume root).
`tools/install-host.sh` writes the matching sudoers file and validates it with
`visudo -cf`; the grant is narrow, not the blanket `NOPASSWD: ALL` earlier
versions of this document described.

- **nftables** (`proxy` or `firewall` role). `NftRunner` goes through the
  privileged helper's `nft-apply` verb (a ruleset on stdin, refused whole
  unless every line adds, flushes or deletes something inside an
  `inet hohenheim_*` table) and its `nft-list` verb (one of those tables or a
  chain in it, plus Incus's own `bridge incus` table, read-only). There is no
  bare `nft` grant: `nft -f <file>` as root reads any file and loads any
  ruleset. A re-run of the installer removes the pre-helper
  `/etc/sudoers.d/hohenheim-nft` once the helper is in place; until then a
  controller whose installed helper lacks the verbs falls back to
  `sudo -n -- nft` per verb, so deploy the new jar first and re-run the
  installer second.

- **Volume root** (`instances` role or `--volume-root-size`). Btrfs subvolume
  and quota operations and the ownership fixes that go with them run as the
  same helper's volume verbs, each confined to the volume root the installer
  baked into it. The helper is the only file the root grant names:

  ```
  # /etc/sudoers.d/hohenheim-helper
  hohenheim ALL=(root) NOPASSWD: /usr/local/libexec/hohenheim/hohenheim-helper
  ```

  The pre-helper `/etc/sudoers.d/hohenheim-volumes` grant is removed by the
  installer like the nft one.

Containerised workloads are isolated by their runtime (Docker or Incus), not by
a uid drop on the host.

The unit's `KillMode=control-group` asks systemd to reap everything left in the
service cgroup when the service stops. That is lifecycle cleanup, not a
security sandbox.

## File descriptor limits

As a reverse proxy, Hohenheim opens many concurrent connections. The default
per-process limit (usually 1024) is not enough under load. Raise it.

- **Systemd:** `LimitNOFILE=60000` in the `[Service]` block (see below).
- **Shell:** `ulimit -n 60000` before launch.
- **System-wide** (`/etc/security/limits.conf`):
  ```
  hohenheim soft nofile 60000
  hohenheim hard nofile 60000
  ```

## Installation

### 1. Get the source

The Java rewrite lives on the **`java-rewrite`** branch. GitHub's default branch
for this repository is still `master`, which holds the original
Node.js/AlchemyMVC Hohenheim, so a plain `git clone` checks out the wrong
project:

It builds inside the [Zenit workspace](https://github.com/11ways/zenit-workspace),
as `apps/hohenheim`, beside two other apps whose published parts it takes:
`constateur`, the program that measures a server, and `spamservice`, its client
and its server. The workspace's own manifest names framework repositories only,
never an app, so all three are cloned by hand from the workspace root:

```bash
git clone -b java-rewrite https://github.com/11ways/hohenheim.git apps/hohenheim
git clone -b master https://github.com/11ways/constateur.git apps/constateur
git clone -b java-rewrite https://github.com/11ways/spamservice.git apps/spamservice
cd apps/hohenheim

# Build (uses zenit-dev; do not invoke ./gradlew directly)
zenit-dev build
```

The build produces `build/libs/hohenheim-<version>-server.jar`.

### 2. Install the host

`tools/install-host.sh` turns a fresh Debian host into a Hohenheim node and is
THE install procedure: it does the host preflight, base packages, JDK, optional
Docker CE, the service user, the directory layout, the narrow sudoers grants,
the btrfs volume root, the seeded settings files, port 53 handling, the systemd
unit (heap sized from `MemTotal`), the migration run, and the service start plus
a `/api/health` wait. Every step checks its own precondition and skips when it is
already satisfied, so re-running it on a live host is a no-op that prints what it
found.

```bash
sudo ./tools/install-host.sh \
    --jar build/libs/hohenheim-<version>-server.jar \
    --roles proxy,dns,firewall,instances \
    --main-url https://panel.example.com \
    --admin-email ops@example.com
```

Run `./tools/install-host.sh --help` for the full option list, and
`--dry-run` (which does not need root) to print the plan without executing
anything. The roles are `proxy`, `dns`, `firewall`, `stacks`, `databases` and
`instances`; an unknown role name is refused rather than ignored. The admin
listener defaults to `127.0.0.1:3000` because the panel is meant to be published
through the proxy, and the first administrator is created afterwards through the
panel's own `/setup` page. The rest of this README documents what the script
automates; [`docs/deploy-native.md`](docs/deploy-native.md) is the long-form
version of the same procedure.

### Directory layout for a production install

```
/opt/hohenheim/
├── hohenheim-server.jar          # fat jar (rename the built artifact)
├── public/                       # static assets (shipped with the repo)
├── settings/
│   ├── local.dry                 # every setting: hohenheim.*, auth.*, notifications.*, ... (not tracked)
│   └── local.dry.example         # reference
├── data/                         # instance volumes, backups, build contexts
├── hohenheim.db                  # SQLite database (auto-created)
└── logs/                         # access + domain-miss logs
```

## Configuration

Every setting lives in `settings/local.dry`: Zenit's own (the admin listener
included) and Hohenheim's under the `hohenheim` key. For a developer machine,
copy [`local.dry.example`](settings/local.dry.example) to `settings/local.dry`
as it is: it runs the admin UI on 3000 (trusting forwarded headers only from
loopback), the public listeners on 8080/8443 (ports below 1024 need a
capability) with no proxy trust keys or PROXY v2 peers, and Let's Encrypt off.
Change or delete keys from there; the examples below list the rest.

A `.dry` file is DRY (JSON): it has NO comments, so never comment a key out,
delete it instead (its default applies). The `//` notes in the blocks below are
explanation only. A settings file that does not parse stops the boot, naming
its line and column. `settings/local.dry` is loaded after `settings/default.dry`,
so its entries win, and `ZENIT__GROUP__KEY` environment variables override both,
e.g. `ZENIT__HOHENHEIM__PROXY__HTTP_PORT`. `local.dry` is gitignored: it pins
machine-local ports and paths and often carries proxy trust keys.

An install from before this layout had `settings/hohenheim.dry`: the first boot
moves its keys under `hohenheim` in `settings/local.dry` and keeps the old file
as `settings/hohenheim.dry.bak-<timestamp>`. A `HOHENHEIM__*` variable refuses
the boot, naming its `ZENIT__HOHENHEIM__*` replacement.

Most-useful keys:

```
{
    // Zenit admin UI
    "network": {
        "port": 3000,                      // admin UI port (default 3000)
        "trusted_proxies": "loopback"      // peers whose forwarded headers are trusted
    }
}
```

The default trusts forwarded headers only from a proxy on the same machine. Before
placing the admin listener behind a proxy on another host, set `trusted_proxies` to
that proxy's literal IP or CIDR. Hostnames are deliberately refused so request-time
trust decisions can never trigger DNS.

Hohenheim's own keys, under `hohenheim` in `settings/local.dry` (shown without
that wrapper):

```
{
    // Which subsystems this installation runs. A disabled role does not start,
    // declares no scheduled tasks and removes its admin surfaces. All default
    // to true; every one of them requires a restart to change.
    "roles": {
        "proxy":     true,   // public listeners, sites, domains, certificates, access lists
        "dns":       true,   // zone store, federation, authoritative server (dns.enabled still gates the listener)
        "firewall":  true,   // ban enforcement and spamservice reputation
        "stacks":    true,   // managed Docker stacks (needs a reachable Docker daemon)
        "databases": true,   // managed database provisioning and backups
        "instances": true    // the instance tier (needs a reachable Docker daemon)
    },

    // Reverse proxy
    "proxy": {
        "http_port":  80,                  // public HTTP
        "https_port": 443,                 // public HTTPS
        "force_https": true,               // redirect HTTP to HTTPS globally
        // What a hostname no site serves gets (also in Settings): not_found (the 404 page),
        // forward (proxied to unknown_hosts_forward), redirect (to unknown_hosts_redirect),
        // site (served by the site whose slug is unknown_hosts_site) or drop (no response).
        // An older file's fallback_address is moved to unknown_hosts_forward at boot, with
        // unknown_hosts: forward written beside it unless the file sets an answer.
        "unknown_hosts": "forward",
        "unknown_hosts_forward": "http://localhost:8081",  // where forward sends them
        "ipv6_address": "",                // optional extra listener
        "trusted_proxy_keys": [],           // secret X-Hohenheim-Key values accepted from HTTP proxies
        "proxy_protocol_trusted_sources": [], // literal IP/CIDR peers allowed to send inbound PROXY v2
        "connection_prologue_timeout_seconds": 5,
        "max_pending_connections": 1024,
        "max_public_connections": 10000
    },

    // Let's Encrypt
    "ssl": {
        "letsencrypt_enabled": true,
        "letsencrypt_email":   "ops@example.com",
        "letsencrypt_staging": false,      // flip to true for testing
        "dns_hook_command":    "",         // script for DNS-01 wildcard certs (optional)
        "dns_propagation_seconds": 30
    },

    // Authoritative DNS server (optional; off by default)
    "dns": {
        "enabled":       false,
        "bind_address":  "0.0.0.0",
        "port":          53,
        "rate_limit_per_second": 20
    },

    // Storage
    "storage": {
        "data_path": "data"                // git checkouts land here
    },
    "database": {
        "path": "hohenheim.db",            // SQLite file (used when url is blank)
        "url":  "",                        // JDBC URL to use another engine, e.g. jdbc:postgresql://host/hohenheim
        "engine":   "auto",                // auto | sqlite | duckdb | postgres | mysql | mariadb | firebird | cockroach
        "username": "",
        "password": ""
    },

    // Security / native IP banning
    "security": {
        "domain_miss_threshold":      5,
        "domain_miss_window_seconds": 300,
        "domain_miss_ban_threshold":  25,
        "domain_miss_decay_per_hit":  2,
        "visitor_limit_at_once":      30,  // requests of one visitor in flight at one address, more waits; 0 = no limit
        "visitor_limit_per_minute":   400, // requests one visitor may start at one address in a minute; 0 = no limit
        "watched_limit_at_once":      20,  // the same for visitors from hosting, VPN, Tor, proxy and abused networks;
        "watched_limit_per_minute":   400, //   0 = the ordinary limit
        "crawler_limit_at_once":      30,  // the same for a verified search engine or other crawler; 0 = no limit
        "crawler_limit_per_minute":   200,
        "bans_enabled":               true,
        "never_ban":                  [],  // one operator IP, CIDR or hostname per item
        "nftables_enabled":           false,
        "spamhaus_drop_enabled":      true,  // refuse the networks on Spamhaus's DROP list
        "ssh_countries":              [],    // two-letter codes: only these open SSH and SFTP; empty = everywhere
        "refused_countries":          [],    // two-letter codes: nothing here answers a new connection from them
        "nftables_ports":             "80,443",
        "auto_ban_ttl_hours":         720,
        "auto_ban_person_hours":      1,
        "auto_ban_repeat_days":       365,
        "auto_ban_budget_per_hour":   50,  // cap per sliding hour on bans over what this server sees
        "shared_ban_budget_per_hour": 3000, // the same for bans over what the other servers reported
        "default_event_weight":       1,
        "reputation_ban_event_categories": "spam,auth,proxy",
        "reputation_ban_threshold":   25,
        "reputation_positive_event_weight": 10, // same-category negatives offset per positive
        "reputation_ttl_seconds":     3600,
        "reports_name_this_server":   true // false: the spam service hears no server, site, path or person of the house
    },

    // Access & stats logging
    "logging": {
        "access_to_file":     true,
        "access_path":        "/var/log/hohenheim/access.log"
    }
}
```

`trusted_proxy_keys` used to be documented as a comma-delimited string. Existing
files using that representation are read for migration, but all new values are
stored and edited as DRY arrays.

### TLS passthrough and PROXY v2

The `hohenheim:tls_passthrough` upstream kind routes an encrypted TCP stream by the
SNI hostname in its TLS ClientHello. Hohenheim does not terminate, inspect, or
modify the backend TLS session. Its settings are `forward_host`, `forward_port`,
`connect_timeout`, and `proxy_protocol_v2`. The backend owns its
certificate and protocol stack, so passthrough domains cannot use Hohenheim
certificates, ACME issuance, paths, header rules, HSTS, access lists, or HTTP auth.

TCP 443 is handled by one Layer-4 listener. Exact SNI routes win over wildcard
routes, which win over regex routes. Conflicting declarations at the same
precedence reject the connection. Unknown or absent SNI is sent to Hohenheim's
internal TLS-termination listener when certificates are available; otherwise it
is rejected. Route reloads publish the HTTP and pre-TLS tables as one generation.

Inbound PROXY v2 is optional and accepted only when the socket peer matches
`proxy_protocol_trusted_sources`. Entries must be literal IPv4/IPv6 addresses or
CIDRs; hostnames are refused. A peer outside that list that sends a PROXY header is
disconnected. Direct clients remain valid without a header, so deployments that
require every connection to carry proxy identity must firewall the public listener
to the configured proxy peers.

It applies to BOTH public ports, not only TLS. Setting
`proxy_protocol_trusted_sources` to a non-empty list moves the plain HTTP
listener behind the same Layer-4 front: Undertow binds a loopback port and the
public port resolves connection identity first, so the recovered source drives
bans, access logs and `X-Real-IP`/`X-Forwarded-For`, and the recovered
destination drives per-domain `listen_on` matching. With an empty list (the
default) the HTTP port stays a direct Undertow listener with no extra hop.
Unix-socket mode is unaffected: the socket bridge already is that front.

When a passthrough site enables `proxy_protocol_v2`, Hohenheim prepends a PROXY v2
header containing the original source and destination before replaying the exact
ClientHello bytes. Enable this only for a backend listener explicitly configured
to accept PROXY v2; an ordinary TLS listener will reject the prefixed stream.
Connection, DNS, malformed-ClientHello, loop-prevention, and trust-boundary
failures are rate-limited in the Hohenheim log.

A TCP stream (`stream` upstream) takes the same `proxy_protocol_v2` setting, off by
default. On, every TCP connection to the upstream starts with a PROXY v2 header carrying
the client's real address and port and the public address it connected to (TCP4 or TCP6,
the client's family); off, the upstream sees the proxy as the client. On a host with IPv6 a
stream's public port listens on every IPv4 and IPv6 address (one dual-stack socket), so IPv6
clients reach it too. The setting is refused on a stream that forwards UDP: PROXY v2 is never sent over
UDP.

File format is Protoblast's **DRY** (extended JSON with comments). See
`HohenheimSettings.java` in the source for the authoritative list.

## Admin UI

Once running, the admin UI is at:

```
http://<host>:3000/
```

(or whatever you set `network.port` to). The nav has four groups: **Deploy**
(projects, sites, instances, stacks, databases, templates, git providers),
**Networking** (DNS zones and records, certificates, access rules, protected
paths, auth providers), **Security** (users, roles, IP bans, spamservice) and
**System**. The per-instance console and shell live on the instance record,
not on a site.

While no user exists the panel redirects to `/setup`, where the first
administrator is created.

## HTTPS & certificates

Two paths:

- **Let's Encrypt (automatic).** Enable with `ssl.letsencrypt_enabled = true`
  and set `ssl.letsencrypt_email`. Certificates are obtained via ACME (acme4j)
  and stored in the SQLite DB. Renewal happens automatically in a scheduled
  task. The request form accepts an optional per-certificate account email;
  each distinct email gets its own ACME account (and key pair), with the
  global email as the default.

- **Upload your own.** Use the Certificates page in the admin UI. Paste PEM
  fullchain + private key, then assign the certificate to a domain. No
  filesystem-path convention is required in the Java port — certificates live
  in the DB, not under `temp/letsencrypt/etc/acme/live/<domain>/`.

- **Wildcard certificates (DNS-01).** A `*.example.com` certificate cannot be
  issued over HTTP-01; it needs a DNS-01 challenge. The certificate-request
  page accepts wildcard hostnames and offers three ways to answer the
  challenge:
  - **Manual** — Hohenheim shows the `_acme-challenge` TXT records to paste at
    your DNS provider, then you click "Verify". One-shot: a manually issued
    wildcard cert does **not** auto-renew.
  - **Command hook** — set `ssl.dns_hook_command` to a script that publishes
    the TXT record (invoked as `command present|cleanup <name> <value>`); this
    auto-renews. `ssl.dns_propagation_seconds` (default 30) is how long to wait
    before asking the CA to validate.
  - **Hosted DNS** — if you run Hohenheim's own [DNS server](#dns-server) and
    it is authoritative for the zone, it publishes the TXT record into its own
    zone, serves it instantly, and auto-renews with no external credentials.

  A single order can carry the apex, `*.example.com`, and `*.dev.example.com`
  as SANs. Note a wildcard covers exactly one label: `*.example.com` matches
  `a.example.com` but not `example.com` itself or `a.b.example.com`.

Per-domain options:

- `force_ssl` — redirect that domain's HTTP to HTTPS.
- `hsts_enabled` — emit `Strict-Transport-Security` (only on HTTPS responses,
  per RFC 6797).
- `exclude_from_letsencrypt` — exclude from ACME enrollment (useful for `localhost`
  or internal hostnames).

## Upstream kinds

A site answers exactly one question: what its hostnames resolve to. The
built-in upstream kinds live in
`src/server/java/be/elevenways/hohenheim/server/upstream/kinds/` and are
discovered at compile time, never registered by hand:

| Kind               | Purpose                                                |
|--------------------|--------------------------------------------------------|
| `static`           | Serves static files from a directory.                  |
| `redirect`         | Sends an HTTP redirect to a target URL.                |
| `address`          | Forwards to an upstream HTTP/HTTPS server (TCP address or unix socket). |
| `instance`         | Serves the hostname from an instance this deployment manages; the site names it through `sites.instance_id` and the routing build resolves that instance's published loopback port. |
| `tls_passthrough`  | Passes the original TLS stream to a backend selected by SNI (see below). |
| `stream`           | A public port of the proxy's own host relayed unread (TCP, UDP or both) to an address and port; optionally a PROXY v2 header first (see above). |
| `dev-namespace`    | A wildcard namespace (`*.dev.example.com`) that remote dev servers register into over the [dev tunnel](#dev-tunnel). |

See [`docs/architecture-upstream-kinds.md`](docs/architecture-upstream-kinds.md)
for the plugin contract.

The older `node`, `alchemy`, `java`, `command`, `docker` and `dead` site types
are gone: what a site RUNS is no longer a site question. The `proxy` type is now
`address`.

## Instance kinds

What runs is an **instance**. Instance kinds are discovered the same way
(`InstanceKinds` + `InstanceKindHandler`):

| Kind                 | Purpose                                                |
|----------------------|--------------------------------------------------------|
| `application`        | The authored half of a deployed app: source, build, runtime image, variables, volumes, declared port, retention. Each deploy generates a `release` instance. |
| `release`            | One immutable per-deploy container. Health-gated swap, one retired release kept for rollback. |
| `docker_container`   | A Docker container on an inventoried host.             |
| `system_container`   | A system container on an inventoried Incus host.       |
| `vm`                 | A KVM virtual machine on an Incus host, provisioned through cloud-init user-data. |
| `workspace`          | A persistent development box: one container per workspace, on Docker or Incus. |
| `database_container` | The engine container a managed database lowers onto. Written only by the record that owns it: a `dedicated` database, or the shared **database engine** serving many logical databases. |
| `stack_service`      | One service of a compose-style stack.                  |

### Shared memory and processes of a container

An `application`, a `docker_container` and a `workspace` on a Docker server take two limits a headless browser runs
into, beside their memory and CPU:

- `shm_size_mb`: the size of `/dev/shm`, 64 MB when empty. What it holds counts inside the maximum memory.
- `process_limit`: the most processes the container may hold, threads included, from 64 to 4194304. Empty keeps the
  installation's `hohenheim.security.container_pids_limit` (512); a number takes its place for that app alone, also
  above it. It is a security cap, so only an administrator sets it. A tenant can make an app from an approved template
  that sets one, but no other one above the installation's; an app a tenant restores from a backup starts at the
  installation's, unless its template sets that very limit. A workspace on an Incus server takes one too; empty sets
  none there.

An application's releases, previews and pre-deploy command get a change at the next deploy; a running
`docker_container` or workspace on Docker is made anew when it is saved. A static site, a stack service and a managed
database have neither; a shared database server of more connections than that cap holds gets a higher one by itself. A build keeps its own cap (`hohenheim.builds.pids_limit`), which only ever lowers the
installation's.

### A background worker beside an app ("Image from app")

A worker that must run the same build as an app (a queue consumer, a scheduler) is a `docker_container` whose
**Image from app** (`image_app_id`) names that app. It runs the image of the release the app serves, with its own
command, variables, limits and volumes, and leaves Container image and Image tag empty. After every deploy or
rollback of the app it is stopped and started again on the new version, unless an operator stopped it. One record is
one container, and every start holds the record's claim, so there are never two at once. Operators only: a tenant
can neither set nor clear the reference. What it does NOT do:

- It is stopped with SIGTERM and 10 seconds of grace before SIGKILL, like every container stop.
- It follows a few seconds after the app's switch, not atomically: the new app and the old worker run together for
  that moment, and during the command before a deploy the old worker runs against the changing database.
- It keeps running when the app is stopped.
- It cannot be moved to another server (move, evacuation) while it follows; the app cannot change server or kind,
  and cannot be deleted, while a container follows it. A backup of it restores onto the container itself, never as a
  new record (a copy would be a second worker).

The app and the worker share variables through an Environment of their project; the worker reads them at its next
start, which every deploy is.

## Git-backed provisioning

A git source is a property of the **application** or **workspace** instance, not
of the site. An application builds its source into an image in a sandbox on the
control plane (nixpacks or a Dockerfile) and deploys the result as a release; a
workspace checks the source out and builds it inside its own container, as its
own uid.

Webhooks: `POST /api/webhooks/git/<segment>` (`GitWebhookHandler.PREFIX`)
triggers a deploy. The handler is intercepted on the proxy port before
hostname routing, so the forge signature IS the authentication; every refusal
short of a verified signature is the same 404. A push relayed by a forge carries
the `webhook` deploy trigger, which may not start a workload an operator stopped.

Build hooks: an application's Build hooks tab mints named secret URLs,
`POST /api/hooks/build/<token>` (`BuildHookHandler.PREFIX`), intercepted the
same way. The URL is shown once (only a keyed digest of its token is stored); a
POST answers 202 and deploys in the background under the `hook` trigger with the
hook as the release's principal, so the Deploys tab reads "Build hook <name>".
Unknown and revoked tokens share one 404, and neither a hook nor a push starts a
stopped workload. A hook answers over HTTPS only (a plain-HTTP POST is refused
with 403 before any lookup), and its URL is shown with an https address only
where a working certificate covers one of the app's names, else as a bare path.
Revoking or regenerating a hook declines its accepted deploys that have not
started yet (each is recorded as refused); a deploy that already started
completes. Each hook is budgeted per client and, for accepted POSTs only, across
all clients, and an application holds a capped number of accepted hook deploys
not yet started (429 with a Retry-After).

## Managed databases

Hohenheim can create and manage databases (PostgreSQL, MySQL, Redis, MongoDB) on an
inventoried **server**, attach them to an **instance** (their credentials are
resolved at deploy time and injected into that workload's environment, never
baked into stored settings), back them up on a schedule, and restore them. A
record describes a provisioned container, so name, engine, db
name/user/password, ephemeral flag and server are frozen once it exists; the
resource ceilings can be corrected afterwards, and the image only to another tag
of the same line (the same repository and major version, such as
`pgvector/pgvector:0.8.7-pg19` for `pgvector/pgvector:pg19`), from the next
recreate. Anything else means destroy and recreate. A new database or database
server stores the image it runs: the one named, else the engine's current default
(PostgreSQL: `pgvector/pgvector:pg19`, PostgreSQL 19 with the `vector` and
`pg_trgm` extensions made in every new database by the engine's root user, which
owns them, wherever the image offers them; the database's own user, never a
superuser, uses them, and an app's own `CREATE EXTENSION IF NOT EXISTS pg_trgm`
is a notice). A database stores the extensions it was made with, and its deploys
never add another: one stored before they were stored keeps `vector` alone. A
record stored before images
were stored runs the image it always ran (`postgres:17-alpine` for PostgreSQL),
so no database changes major version by itself: a move or a restore lands only on
the same line, and going to another version is a backup, a new database of that
image and a restore. Hohenheim's PostgreSQL dumps leave out `vector`, which only a
superuser can make, where `pg_dump` can (17 and on), and every load blanks the
statements about the extensions it makes itself that a dump still holds, but for
`CREATE EXTENSION IF NOT EXISTS pg_trgm`, which a database's own user may run:
it makes `pg_trgm` in a database made without it. A load refuses, before
anything changes, a dump that drops such an extension in one statement with
others, a statement whose first words come more than 64 KiB in, and a dump that
sets `standard_conforming_strings` otherwise than on.

Each record has a **placement**: `dedicated` gives it an engine container of its
own, while `shared` (the default where the engine supports logical databases)
makes it a logical database with its own user on a shared engine process, so ten
small databases cost one engine footprint instead of ten. A host may hold any
number of shared engines, of every engine and version; a shared database names
its engine by code, or goes on the oldest shared engine for everyone on its host
that runs its image line, one being made when none does. A shared database runs
its engine's image, whatever it named. See
[`docs/shared-database-engines.md`](docs/shared-database-engines.md).

### Database backups and restore

Every dump (the nightly `BackupDatabases` task at 03:00, "Back up now", and the
automatic backup an in-place restore takes first) is encrypted with the
field-encryption keyring (AES-256-GCM) and stored on the **backup target** named
by `database.backup_target`. A dump counts as stored only after the target
re-hashed it and the sha256 matched; each one is a record listed on the
database's **Backups** tab, and `database.backup_retention` (default 7) keeps the
newest complete dumps per database, removing older ones from the target.
`database.backup_target` is **required**: while it is unset every dump fails
(the `BACKUP_FAILED` alert, "Back up now" offered dead with the reason). A
filesystem target keeps the dumps on this machine; an ssh target keeps them on
another host. `database.backup_path` is now only the staging directory. An
install that already has managed databases and no `database.backup_target`
when it upgrades gets a filesystem target, `local-database-dumps`, at
`database.backup_path`, and the setting names it until `settings/local.dry` or
the environment sets another one; when that directory cannot be written no
target is made and the dumps fail as above.

From the Backups tab an operator restores a complete dump **into a new
database** (same engine and image, dedicated placement; the source keeps
running) or **in place** (a fresh dump of the database is stored first, then
its contents are replaced). A dump of another kind, or one whose artifact is
missing or does not match its recorded checksum, is refused before anything is
created or overwritten. A dump outlives its database, so the dump of a deleted
database still restores into a new one. The Restore tab's upload is an
in-place restore too: it stores a fresh dump first. A PostgreSQL load runs in
one transaction, so a failed one leaves the database as it was; a failed MySQL,
MongoDB or Redis load may leave it mixed, and the failure names the pre-restore
dump to restore from. One database's dumps and restores never overlap.

Dumps written before the target existed (`<backup_path>/<database>/*.sql`,
`.rdb`, `.archive`) are not moved, listed or pruned: they stay on disk,
unencrypted, restorable through the Restore tab's upload, and are removed by
hand once the target holds enough dumps.

## DNS server

Hohenheim can optionally act as an **authoritative** DNS server for zones you
host — never a recursive resolver — so you can stop relying on a hosted DNS
control panel. It is **off by default**. Full design notes:
[`docs/authoritative-dns.md`](docs/authoritative-dns.md) and
[`docs/dns-federation.md`](docs/dns-federation.md).

Enable it under `hohenheim` in `settings/local.dry` (the `dns.*` group is
Hohenheim's own; a top-level `dns` block is ignored):

```
"dns": {
    "enabled":       true,
    "bind_address":  "0.0.0.0",   // interface to bind (UDP + TCP 53)
    "port":          53,          // change if you front it with a redirect
    "rate_limit_per_second": 20   // per client-network response-rate-limit; 0 disables
}
```

Binding port 53 needs the same `CAP_NET_BIND_SERVICE`
[described above](#privileged-ports). Changing `dns.*` requires a restart; zone
and record edits do not.

In the admin UI (Networking -> DNS Zones) you create a zone (origin, SOA
contact, TTLs), then manage A/AAAA/CNAME/NS/MX/TXT/CAA/SRV records on its
**Records** tab. A **Zone file** tab imports and exports standard master-file
text, so you can migrate an existing zone from another provider by pasting its
export.

**What you still need from outside Hohenheim:**

- Delegate the domain at your **registrar** to Hohenheim's nameservers (with a
  **glue record** giving the nameserver's IP, since it lives inside the zone).
- Open **UDP and TCP 53** from the internet to the host.
- A stable public IP and no carrier-grade NAT.
- At least **two** authoritative nameservers for production (see federation).

### DNSSEC

Flip `dnssec` on a zone and Hohenheim signs it online (ECDSA P-256), publishes
the apex DNSKEY, builds an NSEC chain, and serves RRSIG/NSEC only to
DNSSEC-aware resolvers. The **DS record** to lodge with your registrar is shown
on the zone's Zone-file tab; a daily task re-signs before signatures expire.
Enable DNSSEC and verify externally (`dig +dnssec`, an unbound instance) for a
few days **before** lodging the DS — a bad DS takes the domain down for
validating resolvers.

### Federation (hidden primary + secondaries)

For redundancy and to keep your home/office box's port 53 closed to the world,
run a **hidden primary** that owns the zones and a **public secondary** (a VPS
running Hohenheim, or an off-the-shelf NSD/Knot) that answers the internet.
Replication is standard **AXFR/TSIG/NOTIFY**: configure a DNS peer with a TSIG
key and attach it to a zone as a secondary. The primary NOTIFYs on every
change; the secondary pulls. A secondary Hohenheim instance can also act as a
central editing surface, forwarding record edits to the owning primary over an
authenticated HTTPS peer API. See
[`docs/dns-federation.md`](docs/dns-federation.md).

### Dynamic DNS

An A or AAAA record can be marked **dynamic** to get a per-record update token.
Point any dyndns2 client (router firmware, `ddclient`, ex-FreeDNS setups) at:

```
GET /nic/update?hostname=<fqdn>&myip=<ip>
```

with the token as the HTTP Basic password (`myip` is optional — the caller's
public IP is used when omitted). Replies are the standard
`good`/`nochg`/`badauth`/`nohost` lines. The token is stored so it stays
visible on the record's form and can be re-copied any time. The endpoint is
public and rate-limited per IP.

## Dev tunnel

Run a dev server anywhere — a laptop behind NAT, an LXC container, another
machine — and have it appear on a public `https://<name>.dev.example.com`
subdomain with a valid (wildcard) certificate, ngrok-style. Create one
**dev-namespace** site carrying the wildcard domain; it mints a `zdev_`
registration token. Any Zenit app then registers itself over an outbound
WebSocket using that token (via `dev_tunnel.*` settings, or `zenit-dev`'s
machine config) and is instantly reachable. Because Hohenheim remains a true
reverse proxy (TLS terminates at Hohenheim; requests arrive with
`X-Forwarded-*`), the dev app needs no code changes to be HTTPS-aware. Design
notes: [`docs/dev-tunnel.md`](docs/dev-tunnel.md).

## Notifications

Hohenheim can send notifications (certificate expiry, deploy results, attached-database problems, and an app that
stopped answering its site and answers again) to configured channels. Manage them under the Notifications page; a
channel receives the event types it lists, and every event when it lists none. An app alerts once when its site,
after it was seen answering, has not answered for two minutes, and once when it answers again; an app that was
never deployed, is switched off, stopped or deploying never alerts, and sites that forward to an outside address,
serve a folder or redirect are not watched. A schedule alerts once when the system switches it off (saying why, as
its read does, and the dashboard names it on its app until it is switched on again or deleted), once when its runs
start failing, whatever its steps do, and once when they work again.

## Native IP banning

Hohenheim scores hostile behaviour per source IP and bans natively -- no
fail2ban needed (the old fail2ban domain-miss log was removed).

**Architecture.** A deployed [spamservice](../../javaweb/spamservice) is the
single canonical IP-reputation and security-event authority; Hohenheim keeps
only the BAN side: the ban decision, ban rows, nftables enforcement, the ban
admin UI, and a local threat scorer for the signals only the proxy sees
(domain misses, and what a served site answers a guesser or a scanner). Managed sites and Hohenheim itself push their security
events to spamservice; Hohenheim additionally PULLS reputation from it to
ban IPs that abuse hosted apps (see below). Hohenheim's own ingest endpoint,
reporter tokens, event store and Security Events admin list were deleted --
spamservice replaced them.

**Local scoring.** Unmatched-domain scans (bots hunting `admin.`,
`wp-login.`, ...) plus this instance's own security events (failed logins,
lockouts, rate-limit and CSRF violations) and the served sites' answers (next
paragraph) are weighted and counted per IP in a sliding window. A good answer
(2xx or 304) that a site itself gives to an ordinary request forgives
`domain_miss_decay_per_hit` of the oldest points; an answer Hohenheim gives, a
redirect, an error and a request a signal watches forgive nothing. Crossing
`domain_miss_ban_threshold` (25) inside
`domain_miss_window_seconds` creates an automatic ban. Manual bans (with a duration or permanent) are created
from the admin UI under Security -> IP Bans, which is also where bans are
lifted; the dashboard charts bans created over the last 30 days.

**Guessers and scanners at served sites.** A request is judged once it is
answered, by the signals in `proxy/signal/` (one class each; a new kind of site
is a new class):

| the visitor | the site answered | event | points |
|---|---|---|---|
| asks for a file no visitor asks for (`/.env`, `phpinfo`, `/actuator`) | anything but the file: a refusal, an error, a redirect | `proxy.probe` | 9 |
| asks for one that holds passwords, a repository, a dump or a key | the same, but no redirect | `proxy.secret_file` | 9, and see below |
| asks for WordPress, phpMyAdmin, Outlook, Solr or another program's inside pages | 404 or 410, so the site does not run it | `proxy.probe` | 9 |
| asks a WordPress site for its users, each different question once a day | anything; a number only where no page came | `proxy.probe` | 9 |
| puts attack text in the address, names itself as an attack tool, or uses CONNECT or a method no list has | anything; a method only when refused | `proxy.attack` | enough for a ban |
| posts to `/` without a browser name, never served anything here | 4xx | `proxy.suspect` | 9, once a day |
| calls itself Googlebot or Bingbot from an address known not to be theirs | anything | `proxy.suspect` | 9, once a day |
| posts to `/wp-login.php` | 200, the form again | `auth.site_login_failed` | 3 |
| posts to `/xmlrpc.php` | 200, which WordPress says to a right and a wrong password alike | `site.login_attempt` | 2 |
| posts to either | 401 or 403 by the address's own access rule | `site.login_attempt` | 2 |
| signs in at an app that says itself how it ended | a header saying so, whatever the status | `auth.site_login_failed` for a wrong password or a locked account | 3 |
| the same, to an account nobody has | the same | `auth.site_login_unknown_account` | 6 |
| sends a form with no valid token to such an app | the same | `http.csrf_failure` | 2 |

**Apps that say it themselves.** A Zenit app knows what its answer does not show: a wrong password, an account
nobody has. The proxy asks every app with `X-Zenit-Tell-Security-Events` and takes `X-Zenit-Security-Events` out of
every answer (`proxy/AppWord`), so no visitor reads it or can ask for it. A container with a TCP port gets two
variables when it is made, unless the app sets them itself: `ZENIT__NETWORK__TRUSTED_PROXIES` (this server's address on
the container's own network, so the app sees who its visitors are) and `ZENIT__SECURITY_EVENTS__TELL_PROXY`. They come
with an app's next
deploy; an app that already runs is not restarted for them. An app outside a container (in a virtual machine or a system
container, or at an address elsewhere) gets neither: set both there, and only while nobody reaches it but through
this proxy. An app that sends its events to a spam service itself, as a mail server does, says nothing here. Never put
a stream before such an app's HTTP port: a stream is passed on unread, headers included.

The first secret file closes the websites for that address for an hour, and the second within seven days, at any
server, is a ban over everything (`SiteProbes`, in the spam service's client library). It holds only for an address the
spam service says is one visitor's: an exit many people share, a delivery network, an address nothing is known of and one
somebody signed in from keep the three probes. What a browser says a page asked for (`Sec-Fetch-Site`) is a probe
at most, or a picture on any page could ban its readers. Attack text in search fields and tags is not read. A
question asked again where a redirect leads counts once. `proxy.suspect` is never added up over days or servers: a webhook
set up wrong does the same.

A page load forgives none of these; they only leave with the window. A
sign-in the site accepts forgives that visitor's own failed ones at that site.
So the third probe inside the window bans, the ninth failed sign-in, or the
thirteenth sign-in whose outcome cannot be told. A site that serves such a file
makes nobody a scanner. A GET of `/xmlrpc.php` counts
for nothing: crawlers follow a page's link to it. Limits known today: a guesser
sending twelve or fewer xmlrpc posts per window is not told from a phone app,
and an access rule on `/xmlrpc.php` is the way to close it.

**How much one visitor may ask.** A visitor (an IPv4 address or an IPv6 /64) has
at most 30 requests in flight and starts at most 400 a minute at one address,
whatever serves it. More a minute is answered 429 with a `Retry-After`; more at
once waits its turn, in the order it came, because a browser asks a whole page in
one go and never asks a refused picture again. A request that waited 10 seconds
while none of its visitor's ended, or 60 in all, or finds 150 of its visitor's
(2,000 of everybody's) waiting already, is answered 429 as well. All of it
happens before any password work, access list or app is
reached, so an app never has more of one visitor than the limit. What costs none
of those (a redirect, a preflight) is not counted. A visitor who leaves gives his
turn up within a second; one who still sends over HTTP/1.1 (an upload) keeps it until
it comes.
Each address counts apart. The numbers are `visitor_limit_at_once` and `visitor_limit_per_minute`; an address
may hold its own (`limit_at_once`, `limit_per_minute` among its settings), empty
follows the setting and 0 sets no limit. The minute refills continuously: a
visitor who asked nothing for a while may start 400 together, then about 7 a
second. A request holds its place until it ends, an upload and a long download
included; a WebSocket and an event stream give theirs back when their answer
starts, since they are held open on purpose. A refusal never counts towards a
ban. This installation's own visitors (`ProtectedVisitors`, below) have no limit.

**An address where nothing counts for a while.** For an event with many people behind one
connection an address may hold a moment, `uncounted_until` among its settings. Until then nothing
asked there counts against whoever asks it: no look-up, no points, no report and no limit, as for
this installation's own visitors. Passwords are still tried at most 60 times a minute where the
address asks for a sign-in, as from those visitors too. Who is banned already stays out, a country the address refuses
stays refused, and what the same visitor asks at another address counts there. It ends by itself.

**What the spam service knows of a visitor.** The background look-up below also
says what an address is, and `VisitorFacts` keeps it in memory for the last 20,000
visitors: the crawler it is verified as, by the addresses its operator publishes
or by its operator's own network (never by what a request calls itself), its
network's kind and its country. A verified crawler has a limit of its own
(`crawler_limit_at_once`, `crawler_limit_per_minute`, which an address may also
hold), and is never scored, reported or banned automatically. A visitor from a
network known for hosting, VPN, Tor, proxies or abuse has the stricter
`watched_limit_*`, and so have visitors from the countries an address names in
`stricter_countries` (two-letter codes). An address with its own ordinary limit is stricter for them
by as much as the settings are. These lists only ever change a limit: none is a
reason to refuse or ban. Whoever nothing is known of (not looked up yet, no
answer, no spam service, one too old to verify crawlers) is an ordinary visitor.
The traffic page's visitors and `traffic_read top=visitors` say what is known in
words ("Verified Googlebot", "Hosting network").

**Ban granularity.** IPv4 actors are banned by exact address. IPv6 actors are
banned by their **/64 network**: a single v6 actor typically controls the
whole /64, so per-address bans would be useless against address rotation.
Every entry point (threat scorer, reputation policy, manual admin bans)
normalizes a v6 target to its `<network>/64` key -- that CIDR string is what
the ban row stores, what the proxy/TLS checks match (O(1), the incoming v6
address is normalized to the same key), and what the kernel gets as a prefix
element (the v6 sets carry `flags interval`). Spamservice mirrors this by
rolling reputation up per /64 server-side. The exception is a /64 a server of
ours shares with strangers, as at hosting companies that give each server one
address: there every visitor is scored and banned by its exact address
(`ProtectedVisitors.keyOf`), and what another server reports of that /64 as a
whole bans nobody.

**How much a ban refuses.** A ban over what only a program does refuses everything,
wherever it was seen: with `nftables_enabled` the kernel drops every packet of the address
(TCP, UDP and ICMP, IPv4 and IPv6), to the server itself and to what stands behind it
(published container ports, guests, forwarded ports), connections already open included. The
rules stand before routing and at each network card, so a guest on the office's own network
is covered too. Dropping an address also drops the answers to connections this server opens to
it. Without nftables the proxy refuses it at every site and stream, UDP included. A ban over
what a person could have done stays where it was seen: one from the sites closes the proxy and
`nftables_ports`, one from SSH closes `nftables_ssh_ports`, and neither closes the other. A ban
by hand refuses everything unless you choose less. Switching `bans_enabled` or
`nftables_enabled` off takes every rule out of the kernel at once.
How wide and how long an automatic ban is, over this server's own events or another's, is
decided in one place (`BanLadder.sentenceOf`); a ban stores what that was decided from, so one
in force can be judged again when more is learned of its address (`BanService.judgeAgain`).

**Addresses many people share.** The exits of a relay or VPN (the spam service marks them from
Apple's and Cloudflare's published lists) and the servers of a delivery network (Cloudflare's and
Fastly's own lists: a copy comes with the program, and where `nftables_enabled` is on a newer one
is fetched every day and kept in `data/delivery-networks.txt`) are banned for an hour, and a day
when they come back, from the websites or from SSH alone, whoever's evidence it is. A ban of the
websites names only the ports visitors come in on, so downloads this server fetches through such a
network keep working. A ban in force is narrowed when the address turns out to be one of these, and
its reason says so. By hand, everything is refused for a delivery network's server.

**Reputation-informed banning.** While the spam service this Hohenheim uses
(Settings, Abuse protection) answers, every client IP the proxy sees that is
neither banned nor this installation's own (below), at a web request or at a TCP
connection relayed unread (a stream's port, TLS passthrough), is (asynchronously,
throttled per IP, cached `reputation_ttl_seconds`) looked up against
spamservice. For each category in `reputation_ban_event_categories` (event-type
category = the prefix before the first dot: `spam`, `auth`, `http`, `ws`,
`proxy`), the contribution is `max(0, negative count - positive count *
reputation_positive_event_weight)`. The category contributions are summed,
and a net score at or above `reputation_ban_threshold` creates a regular
auto-ban row (the /64 for v6). Positive events only offset negatives in the
SAME category, so an auth success cannot forgive spam; the default weight is
10 and 0 disables positive credit. A file probe weighs 9 instead of 1, as in
the local score, so three probes seen by one server ban the address on every
other at its first request there; another server's verdict (below) bans alone. `site` (sign-ins whose outcome cannot be
told) and `http` are stored and readable but in no default. Nothing the
server's own, linked or never-ban addresses do is reported. Event recency and dataset risk flags
(vpn/hosting/tor/proxy) are NEVER ban signals -- only behavior reported by
trusted clients counts. The lookup fails open: a slow or down spamservice
never blocks a request and never bans anyone.
An address looked up on either side is refused on both. A UDP datagram looks nobody
up: its source can be forged.

**How long an automatic ban lasts.** One ladder of four steps (`BanLadder`): 1 hour
(`auto_ban_person_hours`), a day, 30 days (`auto_ban_ttl_hours`), a year
(`auto_ban_repeat_days`). What a person could have done (failed sign-ins, SSH passwords
and keys, rate limits, anything nobody judged) starts at the bottom; what only a program
does (a ban over everything: file probes, names this server does not serve, XML-RPC calls, SSH user sweeps, or
failed sign-ins on average under three seconds apart) starts at 30 days. Banned again over
what was seen at the same place (the sites or SSH) within a year after its last automatic ban ended, an address climbs one
step, and it never stands lower than its number of earlier bans would have put it. A ban
over other servers' reports never climbs and is no earlier ban either: 30 days when what
only a program does reaches the threshold by itself, else a day. Who may be behind an
event type is declared beside its weight in `ThreatScorer`; an address is a program's
when more than half of its points are of what only a program does. The ban's reason says
what was seen and which time this is.

**Failed logins over SSH and SFTP.** Nobody fails those often, so few are enough, and the
tries at every server count together over seven days (`FailedLogins`, one rule here and at
the spam service). One try is one connection that did not get in, however many passwords
or keys it offered. A user name nobody has, at a server's own SSH or at Hohenheim's SFTP,
closes SSH and SFTP for an hour on every server; the second one is a ban over everything,
30 days, everywhere. A password tried at a server's own SSH weighs the same where that SSH
accepts none ("Passwords over SSH" in `docs/deploy-native.md`), from the moment that started
(`SshPasswords.refusedHereSince`). Any other failed login under a name that exists at a server's own SSH bans
the same way at the third, unknown names counted along, and sshd's "maximum authentication
attempts exceeded" at once. A customer's own SFTP account with a wrong password or key is
not this rule and keeps its weights in `ThreatScorer`, and so does a real password under a
wrong name or mount. A server bans at the try itself (`LoginTries`); what the others add
to it comes with the question below. Spared are the server's own, linked and never-ban
addresses, verified crawlers and every address somebody signed in from within 30 days, at
any server, site or SFTP; an address the spam service knows many people share keeps its
short ban. No hourly budget holds these bans back. When a spam service is connected but
says nothing of the address, SSH closes for an hour instead and the next try asks again.
Without a spam service a server goes by its own seven days, which it reads back at each
start from sshd's journal and, for a name asked over SFTP, from the ban that followed.
Until it could read there who signed in, it bans nobody over this rule and says so on the
dashboard.

**One server's verdict holds on all.** A ban over what only a program does is reported to
the spam service as one event: `proxy.attacker_banned` for one from the sites,
`ssh.attacker_banned` for one from SSH. Every 30 seconds each Hohenheim asks which were
reported since (`SharedVerdicts`, `GET /v1/verdicts`) and bans those addresses from
everything before they come, its own left out; the first question after a start or over a new
connection goes back as far as the spam service counts reports. Spam or failed sign-ins
reported without a verdict close the sites alone: such an address can be a real mail provider. A ban over other servers' reports is never reported again.
A spam service that does not know the question (404) is asked again every ten minutes;
until then the look-up of a visitor still finds the verdict.

**A look-up without an answer is asked again.** A refused, failed or dropped look-up says
nothing of the visitor: he is looked up again at his next request, after one second and
doubling up to a minute (or as long as `Retry-After` says), while a spam service that does
not answer gets one question at a time.

**A lift reaches the others.** When a person lifts the last ban of an address in a scope, the
spam service is told that what this server and its apps reported of it up to then no longer
counts there (`SharedLifts`, `POST /v1/withdrawals`). Lifting a ban over everything ends every
ban of the address and takes both verdicts back. The hourly security
sweep says it again for a week until it is confirmed. A spam service that knows no scopes
refuses a lift of one: it is told of everything only when a ban of the sites or of everything
was lifted and no other ban held the address, and of the rest once it is updated. The same sweep asks what the others
took back, and ends this server's own ban over the shared reputation when what is left no
longer reaches the threshold, or narrows it to the sites when what is left is only what a
person could have done. What other servers saw themselves stays, and so do their own
bans over it.

**People we know.** An address (IPv6: its /64) from which somebody signed in used this
Hohenheim's panel or tools within the last 30 days is never banned automatically, and only
their sign-ins are reported. One from which somebody got into a served site, here or
(through the spam service) on another server, is spared what a person could have done and every
ban over logins at SSH, not what else only a program does. The server's own SSH counts as the
panel, its SFTP as a site. `known_addresses` holds the address and those days, nothing
about who, and forgets them after 30 days. Such an address is not one of our own: a ban by
hand works, a site's limits hold, and no server's sshd exempts it.

**A lift holds.** After a person lifts a ban, no automatic ban of that address
over what is seen where the lifted ban held (the sites, SSH or both) is made for 24 hours, whatever the score says, and none
over the shared reputation for as long as the spam service counts reports
(`reputation.window_days`, 7), since a lift takes no other server's report back. The
lifted ban never counts as an earlier one; a person banning it again ends the hold.

**Safety rails.** Loopback, private/link-local ranges, the server's own
addresses and every linked server (by its address in Servers, resolved in the
background as below), its name servers and the spam service it uses can never be
banned, are never scored and are never looked up (`ProtectedVisitors`, the one
answer). An address that becomes protected after its ban leaves the kernel at once. On top of that, `never_ban` is an operator
allowlist of IPs, CIDR ranges and hostnames (e.g. `["203.0.113.7",
"198.51.100.0/24", "home.example.net"]`) that refuses both automatic and manual
bans -- **add your own home/office IPs (or your dynamic-DNS hostname) there
before enabling enforcement in production**. Hostname entries are for
dynamic-IP operators: they are resolved (A + AAAA) ONLY in the background
(immediately after a settings edit, plus the SecuritySweep task at boot and
hourly -- never on a request or ban path); a failed resolution keeps the last
successfully resolved addresses protected, and a resolved IPv6 address protects
its whole /64, as a home's or an office's. A server's own IPv6 address protects
that /64 only where the server's network card holds the network (a /64 on the
card); held as a single address (/128) it protects that address alone. A linked
server says which it is in its status answer (`HeldNetworks`); until it did, its
one address is protected. Because v6 bans cover a /64, a protected address
ANYWHERE inside a /64 vetoes banning that entire range. Finally, automatic
bans of addresses that may be ordinary visitors have a budget per sliding hour, enforced at the ban-service
funnel so every trigger is covered: `auto_ban_budget_per_hour` (default 50) for what this
server sees itself, and `shared_ban_budget_per_hour` (default 3000) for what the
other servers reported, so neither uses up the other's and a mistake in a ban rule, a compromised trusted
reporter or a spamservice bug cannot convert into a mass ban of every visitor.
An address that did nothing here but attack (refused at least eight different things within the scoring window, no
good answer before it and at most half as many good answers inside it, `AnsweredVisitors`) is banned regardless and
spends nothing; that is only said of an address once the server remembers an hour of answers and served somebody
else in that window, so a start or an outage falls back to the budget, as does an address seen at SSH alone. Bans taken over from the other servers wait for
room and are made later; for the others, the next applies. Exhausting the budget suppresses
further bans of its kind until the window has room again and is logged loudly (slog
`security.auto_ban_budget_exceeded`, once per window, plus a tally of the
suppressed attempts) -- and, once per window, notified to the configured
notification channels (`auto_ban_budget_exhausted`). Manual bans from the
admin are never budget-limited.

**Degradation alerts.** Hohenheim fails open everywhere, so silent
degradation is notified instead: sustained spamservice failure (reputation
lookups or per-site report provisioning failing >= 5 consecutive times over
>= 5 minutes) sends ONE `spamservice_outage` notification and ONE
`spamservice_recovered` when calls succeed again -- never a stream. So does a
spam service that answers most and leaves a tenth or more of at least 100
look-ups within 15 minutes without an answer, over once at most a twentieth is.

**Enforcement.** Banned IPs are refused at the proxy (HTTP 403; HTTPS is
refused at the TLS handshake, before a certificate is served; a TCP stream's
new connection is closed before the app is dialled). What is open when the ban
lands goes on until it ends, unless the kernel drops it (below). Every
enforced IP has a ban ROW: the threat score only triggers ban creation, so
anything refused is visible and liftable under Security -> IP Bans. ACME
HTTP-01 challenge paths (`/.well-known/acme-challenge/*`) are served even to
banned IPs, so certificate renewal survives a mistaken ban. With
`nftables_enabled` the ban is ALSO installed in the kernel: Hohenheim owns
the nftables table `inet hohenheim_<installation>`, with one pair of timeout sets for each
thing a ban can refuse (exact IPv4 addresses, and IPv6 /64 prefixes in a set with `flags
interval`). `banned_all_*` is dropped whole by the chain `banned_all` (prerouting hook,
priority -300, before connection tracking) and by a `banned_card_<interface>` chain at the
ingress of each network card (kernel 5.10 or newer). `banned_*` and `banned_ssh_*` are
dropped by the chain `banned` (input hook, priority -10) on the TCP ports in `nftables_ports`
(default `80,443`) and `nftables_ssh_ports` alone, so a forgotten password never closes SSH
(22) or DNS (53). Timed bans use per-element
timeouts, so the kernel expires them on its own; the bans table stays the
source of truth and is resynced into the kernel at boot.

**Networks run by criminals.** Hohenheim refuses the networks on
[Spamhaus's DROP list](https://www.spamhaus.org/blocklists/do-not-route-or-peer/) (credit: The
Spamhaus Project), which it reads itself once a day; `spamhaus_drop_enabled` off stops it. They
are no bans: they stand in no list of bans, count nowhere as one and are reported to nobody. With
`nftables_enabled` the kernel drops every packet of them (sets `listed_v4` and `listed_v6`, chains
`listed` and `listed_card_<interface>`, which count), the answers to connections opened INTO such a
network included; the proxy refuses them either way. A network is let in as a whole when it holds an
address of this installation, one on `never_ban`, a linked or needed server, a server of Cloudflare
or Fastly, or an address somebody signed in from. A new list replaces the old one only when it is
whole. One that could not be renewed for a week is reported and stays in force until a month went by.
The list, the last try and the count lie in `spamhaus-drop` in the data directory.

**Sudoers requirement.** nftables enforcement applies and lists its rulesets
through the privileged helper's `nft-apply` and `nft-list` verbs as root
(`/etc/sudoers.d/hohenheim-helper`, see [Root grants](#root-grants)). All
nft failures are logged, never fatal: dev machines without sudo/nft run fine
with `nftables_enabled` off (the default).

**Operator setup.** Choose the spam service in Settings, Abuse protection: run
one on this Hohenheim (Hohenheim puts it online as an app from its "Spam
service" template, on this server's loopback, and holds its key itself; start,
stop, logs, backups, memory and port are on that app's page; its database, its
encryption keyring and its settings lie in the app's data folder, so a deploy and
a backup keep them; after an update of Hohenheim it is deployed again with the
spam service that Hohenheim carries) or use one at an
address with a key (Save tests it first and stores nothing unless it answers and
accepts the key). Hohenheim's own events use an installation reporter derived
from that key, which installs zenit's remote sink directly. Those events also
feed the local threat scorer for immediate banning regardless of remote
reporting. `spam_service_set`, `spam_service_test` and `settings_read
section=spam` do the same for an assistant.

Per-workload reporting (`ZENIT_SECURITY_REPORT_URL` /
`ZENIT_SECURITY_REPORT_TOKEN` injected into a managed zenit app, provisioned
into spamservice under the external id `hohenheim:site:<id>`) is built in
`server/security/SecurityReportEnv` but is **not wired to a spawner today**:
`SecurityReportEnv.forSite` has no caller outside its own test since the
per-site process lane was deleted. Only `reconcilePersistedReporters` runs.

**Migrating from fail2ban.** Remove the old jail so stale bans do not linger:
delete `/etc/fail2ban/jail.d/hohenheim.conf` and
`/etc/fail2ban/filter.d/hohenheim.conf`, run
`fail2ban-client reload` (or stop fail2ban entirely if Hohenheim was its only
jail), and drop the `/var/log/hohenheim/domain-misses.log` entry from
logrotate. Then add your operator IPs as separate `security.never_ban` items and set
`nftables_enabled: true` in production.

**/etc/logrotate.d/hohenheim**

```
/var/log/hohenheim/access.log {
    daily
    rotate 7
    compress
    missingok
    notifempty
    copytruncate
}
```

## Systemd

`tools/install-host.sh` writes this unit for you and sizes the heap from
`MemTotal` (40%, rounded to a 64 MB step, clamped to 512-2048 MB). The example
below is for a host the installer does not cover.

`/etc/systemd/system/hohenheim.service`:

```ini
[Unit]
Description=Hohenheim reverse proxy
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=hohenheim
Group=hohenheim
WorkingDirectory=/opt/hohenheim
ExecStart=/usr/bin/java -jar /opt/hohenheim/hohenheim-server.jar
Restart=always
RestartSec=5
StandardOutput=journal
StandardError=journal
SyslogIdentifier=hohenheim
Environment=JAVA_TOOL_OPTIONS=-Xmx1g

# Privileged ports — option 1 (recommended)
AmbientCapabilities=CAP_NET_BIND_SERVICE

# File descriptors
LimitNOFILE=60000

# Reap the daemon and its remaining descendants when the service stops
KillMode=control-group

# Hardening
NoNewPrivileges=false           # must be false if sudo-based uid switching is used
ProtectSystem=full
ProtectHome=read-only
PrivateTmp=true

[Install]
WantedBy=multi-user.target
```

Enable and start:

```bash
sudo systemctl enable --now hohenheim.service
sudo journalctl -u hohenheim -f
```

Tune:

- `User=` / `Group=`: the unix user Hohenheim runs as (it is the subject of the
  sudoers files under [Root grants](#root-grants), and needs the `docker` group
  when Docker workloads run here).
- `WorkingDirectory=`: where `hohenheim.db`, `settings/`, `data/` live.
- `ExecStart=`: swap in `/opt/hohenheim-jdk/bin/java` if you picked option 2
  for privileged ports.
- `Environment=`: heap size, timezone (`TZ=Europe/Brussels`), proxy vars, etc.

### Keep `NoNewPrivileges` in mind

If you enable `NoNewPrivileges=true` systemd will block `sudo` from raising
privileges. That breaks the helper grant (nft and volumes). Leave it `false`.

## Troubleshooting

- **"Permission denied" binding 80/443.** You didn't pick a privileged-port
  strategy. Re-read that section.
- **`libjli.so: cannot open shared object file`.** You copied only the `java`
  binary. Copy the whole JDK directory (option 2).
- **`sudo: a password is required` in the log.** A sudoers file under
  `/etc/sudoers.d/` is missing or does not cover the binary being run, or
  `NoNewPrivileges=true` is set in the unit. Re-run `tools/install-host.sh`,
  which writes and validates them.
- **`EMFILE: too many open files`.** Raise `LimitNOFILE`.
- **Let's Encrypt fails with rate-limit errors in testing.** Enable
  `ssl.letsencrypt_staging = true`.
- **Site returns 503 for several minutes after a deploy.** The application's
  first build is running in the sandbox; the site starts answering once the
  release container passes its health gate. Watch the build operation on the
  instance record.
- **Admin UI works but proxy doesn't.** Check `hohenheim.proxy.http_port` in
  `settings/local.dry` — if it's `80` and you didn't grant
  `CAP_NET_BIND_SERVICE`, the listener never came up. `journalctl -u hohenheim`
  will show the `bind` error.

## Development

```bash
zenit-dev build          # compile everything
zenit-dev test           # unit tests
zenit-dev test --browser # Playwright end-to-end tests
zenit-dev start          # run locally
```

Never invoke `./gradlew` directly; `zenit-dev` wires Zenit, Hawkeye, Plumage
and Protoblast together with the right classpath and live-reload hooks.

See [`CLAUDE.md`](CLAUDE.md) for internal architecture notes.

## License

Same as the Node.js original: GPL v3.

## Credits

Originally conceived by [Eleven Ways](https://elevenways.be). Thanks to
[Félix "passcod" Saparelli](https://github.com/passcod) for releasing the
`hohenheim` name on npm.
