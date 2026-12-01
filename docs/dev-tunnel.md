# Dev tunnel: remote dev sites on wildcard subdomains

## What it does

A "Dev namespace" site in Hohenheim owns a wildcard domain. Remote dev servers --
typically Zenit apps started with `zenit-dev start` on a laptop or LXC container
anywhere -- open an OUTBOUND WebSocket to Hohenheim's admin server
(`/ws/dev-tunnel`), say which namespace they mean, and claim a subdomain name. From
that moment `https://<name>.<namespace wildcard>` is served by that dev machine,
with TLS terminated at Hohenheim by the namespace's wildcard certificate.

There are two kinds of namespace, and ONE endpoint with exactly two declared ways
to say which one is meant (never a third):

- A PERSON's own namespace. Each account gets one, at `*.<handle>.<dev base domain>`
  (the setting `hohenheim.dev.base_domain`, e.g. `dev.11ways.be`). Roel's project
  `folio` is served at `https://folio.roel.dev.11ways.be`; Matthias' `folio` at
  `https://folio.matthias.dev.11ways.be`. The dev server presents the person's own
  API key (`znit_...`, carrying the scope `hohenheim.dev.tunnel`) as the upgrade's
  `Authorization: Bearer` header; the register frame then carries no token. The
  namespace is made on the person's first registration.
- A namespace that belongs to NOBODY (an operator's, e.g. `*.dev.kumulus.11ways.be`):
  dev servers present the namespace's shared registration token in the register
  frame, over an anonymous handshake. This is the path that shipped first and it is
  unchanged.

Multiple names are live concurrently under one namespace; nothing is provisioned
per dev site. A name with no live registration renders a branded 503 "dev site
offline" page. Re-registering a name replaces the older registration (the newest
dev server wins; the replaced client is told and stops reconnecting). A name is
ONE DNS label directly under the wildcard (`a.b.<wildcard base>` is no name).

## A person's namespace

Decisions (2026-12-01, not to be reopened without the owner):

1. Names are nested: `<project>.<handle>.<base>`. Each account gets ONE dev-namespace
   site whose domain is `*.<handle>.<base>`; the one-label rule stays as it is.
2. A person registers with a PERSONAL API key carrying the dedicated scope
   `hohenheim.dev.tunnel` (a permission: the key works only when its owner holds it
   AND the key's scopes cover it). The endpoint signs the account in from the bearer
   header (`WebSocketEndpoint.Builder.bearerWhenPresented`: a public socket that reads
   a presented bearer credential; one that signs nobody in is refused 401 at the
   upgrade). The namespace-token path stays for namespaces that belong to nobody.
3. The handle is a stored fact of the account in Hohenheim (`dev_handles`: one DNS
   label, unique, one per account). It is set once by default from the account's name
   through the slug fold (`SlugText`); a collision is refused naming the handle, never
   a silent suffix. Changing it is the explicit operation `change_dev_handle`, which
   moves the namespace (its domain row, its DNS rows, its certificate) and closes the
   tunnels served under the old handle.
4. A cap on names live per account (`hohenheim.dev.names_per_account`, default 10);
   newest-registration-wins per name as before, and re-registering a live name never
   counts twice.

What the first registration (or the `ensure_dev_namespace` operation) does, all of it
refused BEFORE the first write when it cannot be done whole:

- refuses while `hohenheim.dev.base_domain` is unset, saying so;
- takes the handle (refused when another person holds it);
- checks the DNS: the base's zone must be served by this server as primary with its DNS
  server running (the wildcard's A/AAAA rows `*.<handle>` are then written there, attributed to the site,
  because once `_acme-challenge.<handle>.<base>` exists a parent wildcard such as
  `*.<base>` no longer answers below `<handle>`), or the operator's DNS hook
  (`hohenheim.ssl.dns_hook_command`) must be set (the operator's DNS then answers the
  wildcard). Neither: refused naming the zone and the hook;
- makes the dev-namespace site, owned by the person (his manage grant), with its one
  domain row `*.<handle>.<base>`;
- after the commit, in the background, places the EXISTING certificate order
  (`request_certificate`, DNS-01 through the internal publisher or the hook) for the
  wildcard, only while Let's Encrypt is on and no certificate covers the wildcard yet.
  The order is placed as the system (purpose `dev_namespace`), which the certificate authority treats as unattended
  work: it needs no admin permission or manage grant, and the wildcard must still be served by the namespace's own
  domain row. An order that reaches the CA and fails stays on its certificate row (Certificates, its renewal error),
  as every order's failure does; an order refused BEFORE the CA (Let's Encrypt or the DNS hook switched off in the
  meantime, the name no longer served) writes no certificate row and leaves only a server log line
  (`Dev namespace certificate for *.<handle>.<base> refused - ...`).

A person's tunnel closes at once when his key is revoked or re-scoped, his account is
disabled or loses the permission, his namespace site or its domain changes (a handle
change, an admin's disable) or the base domain changes. A person's namespace answers no
registration token: a token stored in its settings registers nothing, so the owner's
permission, his key's scope and the cap cannot be bypassed.

The person's operations, each offered as an assistant tool and over the REST API, each
acting on the CALLER's own namespace only:

| Operation | Tool | REST (`znit_` key) |
| --- | --- | --- |
| `hohenheim:ensure_dev_namespace` | `dev_namespace_ensure` | `POST /api/v1/dev/namespace` |
| `hohenheim:read_dev_names` | `dev_names_read` | `GET /api/v1/dev/names` (name, url, since, from; live, cap) |
| `hohenheim:release_dev_name` | `dev_name_release` (`name`) | `POST /api/v1/dev/names/release` (`name`) |
| `hohenheim:change_dev_handle` | `dev_handle_change` (`handle`) | `POST /api/v1/dev/handle` (`handle`) |

A released name's dev server is told so (a final error) and stops reconnecting.
An administrator sees every person's namespace in the sites list (it is a site); its
Dev sessions tab says whose namespace it is.

## How traffic flows

The proxy remains a full HTTP reverse proxy: TLS + SNI, hostname routing,
banning, access log and header forwarding all run exactly as for any site.
Undertow's proxy engine forwards the request (with `X-Forwarded-For/Proto/
Host`) to a per-lease loopback bridge (`DevTunnelBridge`); each bridged TCP
connection becomes one multiplexed stream over the registration WebSocket
(4-byte stream id + payload frames, DRY control frames, 512 KiB per-stream
credit windows, TCP half-close propagation). The zenit `DevTunnelClient`
mirrors each stream onto a local TCP connection to the app's own HTTP port, so
HTTP keep-alive and WebSocket upgrades work end-to-end without any HTTP
re-implementation inside the tunnel.

The Zenit app sees an ordinary proxied request from loopback and its existing
trusted-proxy handling does the rest (`getRemoteIp()`, `isEffectivelyHttps()`,
request origin). The client also adopts the announced public origin as
`network.main_url` when unset.

## Operator setup

For personal namespaces:

1. Set `hohenheim.dev.base_domain` (Settings, Apps).
2. Serve the base's zone from Hohenheim's own DNS as primary, or set the DNS hook.
3. Grant the people who may have one the permission `hohenheim.dev.tunnel`; each mints
   a personal API key with that scope.
4. On each dev machine, set the Zenit settings `dev_tunnel.enabled=true`,
   `dev_tunnel.url=wss://hohenheim.example/ws/dev-tunnel`, `dev_tunnel.key=znit_...`
   and optionally `dev_tunnel.name` (default: a slug of the application name), or the
   `ZENIT__DEV_TUNNEL__*` environment variables. A set `dev_tunnel.key` wins over
   `dev_tunnel.token`.

For a namespace that belongs to nobody:

1. Create a site of type "Dev namespace" (a registration token is minted
   automatically; it is a secret field on the site's settings).
2. Add the wildcard domain (`*.dev.example.com`) to the site.
3. Issue a wildcard certificate for it (DNS-01; the internal publisher makes
   this fully first-party) -- SNI picks it up automatically.
4. On each dev machine, add to `~/.config/zenit-dev/config.json`:
   `{"devTunnel": {"url": "wss://hohenheim.example/ws/dev-tunnel", "token": "zdev_..."}}`.
5. `zenit-dev start` in any Zenit project registers as `<project-name>` and
   prints the public URL (`--tunnel-name=<slug>` overrides, `--no-tunnel`
   skips). Non-zenit-dev apps set the `dev_tunnel.*` Zenit settings (or
   `ZENIT__DEV_TUNNEL__*` env vars) directly.

The live registrations are visible on the site's "Dev sessions" tab, each with the
address its dev server connected from.

## Protocol and altitude notes

- The tunnel protocol (control vocabulary, frame codec, stream pump, credit
  window) and the client live in ZENIT (`be.elevenways.zenit.server.devtunnel`)
  as the generic front-proxy-registration mechanism; Hohenheim implements the
  server half (lease registry, bridge, dev-namespace site type). A future
  non-Hohenheim proxy can reuse the client unchanged.
- Registration with a token is in-band (first control frame, constant-time token
  compare, 10s auth window) over an anonymous handshake; registration with a key is
  signed in at the upgrade, and the register frame then carries no token. The
  protocol version stays 1: the register frame only lost a required field, and an
  old client with a token keeps working against this server.
- Heartbeats: client pings every 30s; either side drops the connection after
  90s of silence. The client reconnects with backoff (1s..30s) until stopped
  or replaced.
- Localization stance: admin UI strings (tab, fields, empty states) are
  microcopy (en+nl). The proxy-side offline page is non-localized English,
  matching the proxy's existing 404/502 pages which render outside any locale
  context.

## Known limits (deliberate)

- The per-lease loopback bridge accepts only connections owned by Hohenheim's own
  uid (the kernel's socket tables, `LoopbackPeers`), exactly like UnixSocketBridge: a
  local process of another account is closed before a stream opens. A process running
  AS Hohenheim's uid can still dial it, below the dispatcher's access-list/auth gates.
- Unregistered tunnel connections are capped (32 concurrent) and dropped
  after a 10s auth window. Only FATAL refusals (bad token, invalid name,
  missing wildcard domain) stop the client's retry loop; transient failures
  (registration timeout under load, a bridge allocation hiccup) are flagged
  as such on the wire and the client reconnects with backoff.
- Server teardown hard-aborts the transport (with a 2s backstop after the
  close handshake), and each connection's serial receive lane is bounded
  (overflow drops the connection), so a peer that sends but never reads
  cannot pin a blocked send or heap-buffer frames indefinitely.

- Leases are in-memory: a Hohenheim restart drops them and clients re-register
  on their next reconnect attempt (within ~30s).
- One WebSocket per dev site; a very chatty site shares that connection's
  ordering lane (head-of-line) -- irrelevant at dev traffic levels.
- The offline page and lease registry are per-instance (no clustering), like
  the rest of Hohenheim's process state.
