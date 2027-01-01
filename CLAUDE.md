# Hohenheim

Reverse proxy / app manager. Routes hostnames to typed upstreams, supervises the containers and virtual machines behind them, handles Let's Encrypt TLS, auth, and a web admin UI. This is the Zenit-based rewrite of the original Node.js/AlchemyMVC Hohenheim. Locally it is the `master` branch, which tracks `origin/java-rewrite`; the REMOTE `origin/master` is still the Node original, so never push this history there or pull from it.

## Stack

- Java 25, Gradle (source sets: `common`, `client`, `server`, `browserTest`)
- Zenit (web framework), zenit-cms (admin panel), zenit-forms, zenit-auth,
  Hawkeye (templates), Protoblast (utilities), Plumage (UI components)
- TeaVM compiles `client` + `common` to `public/cms.js` (the zenit-cms shell
  hardcodes `<script src="/cms.js">`)
- SQLite via `sqlite-jdbc` (file: `hohenheim.db`)
- acme4j for Let's Encrypt, BouncyCastle for PEM
- Playwright for browser tests

## Layout

- `src/common/java` shared between server and client (TeaVM)
- `src/common/templates` Hawkeye `.hwk` files, namespace `hohenheim`
- `src/common/scss` styles
- `src/client/java` browser code (TeaVM-compiled)
- `src/server/java` Undertow-backed server, entry point `be.elevenways.hohenheim.server.ServerMain`: `ServerZenitRuntime.run`
  over `HohenheimHost` (lanes and pre-boot, shared with every test boot), then its declared `bootSteps`; `stopSteps` is the stop
- `src/browserTest/java` Playwright end-to-end tests
- `docs/` design notes (see `architecture-upstream-kinds.md` for the upstream-kind registry
  and `shared-database-engines.md` for managed-database placement)
- `tools/install-host.sh` THE host install procedure (idempotent, `--help`, `--dry-run`);
  `docs/deploy-native.md` is its long-form companion. Never hand-write an install step the
  script already performs -- fix the script. Root work on a host (btrfs volumes, Spamservice
  directory ownership) goes through the helper the script installs
  (`server/host/PrivilegedHelper`, one sudoers line naming one file); never grant a bare
  root binary such as chown or rm.

## Build and run

Use `zenit-dev` for all build/test/run cycles. Do not invoke `./gradlew` directly
(a harness hook refuses it; do not work around the hook).

- Prefer the zenit-dev MCP tools (`zd_build`, `zd_test`, `zd_verified`,
  `zd_test_log`, `zd_status`, `zd_wait`): they return the verdict as DATA.
  Never judge success from output text, and never pipe `zenit-dev` through
  `tail`/`grep` -- the pipe replaces the load-bearing exit code.
- Before running any test, check `zd_verified` / `zenit-dev verified`: a green
  receipt at the current worktree fingerprint IS the verification, including one
  produced by another agent. `reused: true` in a result IS a pass; bypass only
  with `--repeat <mode> --reason "..."` when investigating flakiness or
  environment drift.
- "attached to j-..." means an equivalent run is already executing and this one
  shares its result; never kill or re-issue it.
- verdict PASSED_BUT_STALE means sources changed mid-run: the result proves the
  tree the run STARTED from. Finish edits, then run once.

### The live lane (a skip is not a pass)

Most of this suite needs a real host: a Docker socket, a private netns, an
enrolled Incus or ssh host. Those tests gate themselves, and a gate that
silently aborts used to make a run of nothing look green.

- Ask through `test/live/LiveLane` -- `require(Need.X, condition, reason)` or
  `requireImage(docker, ref)` -- NEVER a bare `assumeTrue`. The need is what
  makes the skip visible; a prose-only abort is invisible to the report by
  construction (it lands under `unclassified`).
- Every forked JVM prints a LIVE LANE REPORT naming what it skipped and why,
  and `zd_test` reports the skip COUNT as data. Read both.
- `requireImage` PULLS a missing image rather than skipping: a cold image cache
  on a working daemon is one command away from running the test.
- A host that can satisfy a need DECLARES it:
  `zenit-dev test ... --define hohenheim.live.require=docker-socket,netns` (MCP:
  `zd_test` `define: ["hohenheim.live.require=docker-socket,netns"]`) turns a skip
  for those needs into a FAILURE. It must be `--define`: a bare `-D` or
  `GRADLE_OPTS` reaches the gradle daemon only, never the forked test worker, so
  the declared need silently stays a skip and the run still reports green. A
  declared property is part of the run identity, so a declaring run never reuses a
  plain green receipt. Unset means report-only, which is the default
  because whether a skip is a defect is a property of the HOST, not the test.
- Every live-capable test class carries `@Tag("slow")` and is listed (by name or
  by the `*Live*`/`*Incus*` globs) in `.zenit-dev.json` nonHermeticClasses.
  Ordinary `zenit-dev test` excludes them (the default lane finishes in
  minutes); `zenit-dev test --all` runs everything, and any `--class` filter
  also runs slow classes. Run the full `--all` suite before a release or after
  touching the docker/incus/remote-host layers -- a live test nobody runs is
  worse than a slow one. `SlowLaneGuardTest` enforces the tag + declaration
  pair, so a new live test cannot silently land in the default lane.

## Architecture notes

- The admin UI is a zenit-cms panel served at `/admin` (`server/cms/HohenheimPanel`):
  `PanelResource` entries built from parts (`server/cms/*Parts`) for sites/domains/certificates/access lists/auth
  providers/databases/servers/notification channels, zenit-cms's readonly
  `ActivityAdmin` parts over the framework activity log, the framework
  `SettingsPage` at `/admin/settings` (the `hohenheim` group and the framework
  mount, both editing `settings/local.dry`; DIFF-based save, secrets masked, restartRequired
  metadata drives the restart toast; a group deep-links by its path, e.g.
  `/admin/settings?section=capacity` or `?section=database.backup`), and record tabs
  (`ResourceTabs`: `ChildList`, `RecordTab.Rendered`) on sites (Domains, Protected paths on every non-passthrough site, Deployments on a site whose
  instance carries a git source, Dev sessions)
  and databases (Restore). `HohenheimSettings` is the `hohenheim` group of
  `Zenit.SETTINGS_VALUES` (`hohenheim.proxy.http_port`, `ZENIT__HOHENHEIM__*`);
  the zenit plugin points each test lane's `zenit.settings.root` into build/. Mutations are
  recorded by zenit's `ActivityLog` (enabled in `settings/default.dry`;
  behaviour verbs via `ActivityLog.withAction`) and routing-relevant writes
  rebuild the proxy via `ProxyReloadHooks` on the global model-hook tier --
  there is no per-resource audit/reload plumbing. Host-declared endpoints
  beside the panel (downloads, uploads, process control, terminal WS) live in
  `HohenheimEndpoints` + `HohenheimHandlers`.
- A site has ONE typed UPSTREAM: what its hostnames resolve to. Upstream kinds are
  registered via `UpstreamKinds` (common) + `UpstreamKindHandlers` (server); each kind
  declares its settings schema (which drives the discriminated settings sub-form in the
  CMS) and its request handler. Adding a kind means implementing one class -- no edits to
  existing dispatch code. See `docs/architecture-upstream-kinds.md`.
- The seven kinds live in `src/server/java/be/elevenways/hohenheim/server/upstream/kinds/`:
  `StaticUpstreamKind`, `RedirectUpstreamKind`, `AddressUpstreamKind`,
  `InstanceUpstreamKind`, `TlsPassthroughUpstreamKind` (a `TlsPassthroughProvider`, not an
  HTTP handler), `StreamUpstreamKind` (a `StreamProvider`, relayed by `StreamRelays`) and
  `DevNamespaceUpstreamKind`. The request-handling PLUMBING stays in
  `server/sitetype/` (forwarder, targets, health, bridges, `StaticFileHandler`) -- read
  that package name as "request handling", not as "site type".
- What a site RUNS is no longer a site question: the workload kinds (`docker`, `node`,
  `java`, `command`, `alchemy`) were deleted on 2026-08-22 and their successor is the
  INSTANCE kind (`hohenheim:workspace`, `hohenheim:application`, ...). A site that serves
  one names it through the real `sites.instance_id` column, and the git SOURCE lives on
  that instance's settings, never on the site.
- The console of an instance is the KIND SETTING `console_kind` (`ConsoleKind`, one home):
  `plain` = output on the socket, commands through the form; `tty` = the primary process
  behind a real pseudo-terminal, keystrokes + resize on the socket (the Janeway console).
  See `docs/interactive-console.md`; never a second interactive lane beside
  `InstanceConsoles.attach`.
- A template DECLARES the managed databases its instances need
  (`instance_template_databases`); create-from-template allocates them through
  `TenantDatabases.allocate` on the instance's host and attaches them under the declared
  env prefix. The seeded WordPress templates are the reference consumer
  (`docs/wordpress.md`); never a hand-attached database in a seeder or a second
  allocation lane.
- A managed database has a PLACEMENT (`DatabaseModel.PLACEMENT`): `dedicated` owns its own
  `hohenheim:database_container` instance, `shared` (the default where the engine supports
  logical databases) is a logical database with its own user on a `DatabaseEngineModel`
  engine, one per (host, engine kind). Server-side there is ONE resolution --
  `EngineHost.serving(row)` / `DatabaseInstances.handleOf(databaseId)` -- and no operation
  reads the placement itself. See `docs/shared-database-engines.md`.
- A stored server record (`HostModel`) is never saved whole: several sweeps and people write it at once. A named column
  goes through `ServerRecords.saveSet`, a key of its `capabilities` through `ServerRecords.change`, asking no machine inside it.
- The SSH trap (`server/trap`) is a decoy in a process of its own, run from this jar as its own user in a sealed unit
  (`tools/install-host.sh --ssh-trap on|off`), off by default. No class of it may start a program, open a connection
  or read this machine (`SshTrapJourneyTest` lists what it may name); it shares nothing with the controller but its
  spool, read through `TrapSpoolReader`. Whether a server is a trap is `SshTrapPlace`'s answer alone.
  `security/SshTrap` keeps it in a sealed machine of its own (`SshTrapMachine`) and leads only blocked IPv4 addresses' port 22
  there (`NftService.ledToTrap`, one transaction, closed on any failure). What it wrote is a stranger's text: `SshTrapBook` stores
  it through `StrangerText`, and no page links it nor does a tool give it unmarked.
- What is started after an SSH sign-in (`security.ssh_recording`) is Debian's auditd in a unit of ours (helper `ssh-recording`), read by
  `SshRecorder` from files in memory and stored by `SshRecords` alone. A command passes `SshRecords.blanked` before anything else
  sees it: never store, send or log one that did not.
- A model's look at those lines (`security.ssh_check`, off by default) is `SshChecks` over zenit-ai's `DecisionLane` (key, model and
  route on the panel `/ai`, `HohenheimAi`), a stretch of work at a time. It blocks nothing, tells nobody until a person switches
  `ssh_check_tells` on, and "not checked" is never fine. Its rules and questions are `SshQuestions`, its kinds `SshWorkKinds`.
- Handlers are long-lived: created when a site loads, updated on config change, destroyed on removal. Not per-request.
- ClientMain registers nothing by hand: models self-register at class-load (the generated `BlastAutoLoadInit`), and record sources are the server's alone (`HohenheimRecordSources`, `AdminSources`, `ManagePanel`). The one explicit call is `HohenheimChannels.init()`, before `ClientZenitRuntime.main`, because the stats channel must exist before a Stats tag opens a link.

## Tasks, roles and operator visibility

A role-owned `ScheduledTask` declares its schedules through
`HohenheimRoles.schedulesWhen(List.of(...), Role...)`, never a bare list. A bare
list compiles, discovers and reconciles fine and then RUNS on nodes that do not
host the capability -- `TaskService` knows nothing about roles and almost no
executor self-guards. The genuinely node-agnostic tasks (`BackupControlPlane`,
`CheckForeignKeys`) use a bare list on purpose; `KeepSshPenalties` runs exactly where the minute
reading (`ObserveInstanceMemory`) does not, and keeps the memory guard running there too. Activity pruning is no Hohenheim task
any more: zenit's own `ActivityPruneTask` reads `activity.retention_days`, which
`HohenheimSettingsBoot.applyFrameworkDefaults` seeds to 90 days. Reading
roles before `HohenheimSettingsBoot.load()` throws; tests get their snapshot
from `HohenheimServedApp` (their served app's pre-boot) unless they need a restricted set,
which they capture themselves before booting.

Declaring a task obliges naming it in `HohenheimTaskBootstrapTest`: its `PINNED`
list is compared for EXACT equality against the discovered `TaskCatalog`, so a
new task fails the suite until a human has looked at it. Nothing else there is
hand-maintained -- which tasks must reconcile into `system_task`, which must fire
at boot and which must stay quiet are all derived from the tasks' own
`ScheduleKind` declarations, so a pin and a declaration cannot disagree.

`HohenheimAccess`'s gates and the `TenantWrites` invariants FAIL CLOSED on work with no
`ExecutionIdentity`. A request's continuation runs as its caller; a lane that is the
system's own work (a pool, a signed webhook, a deploy the request only asked for)
declares `ExecutionIdentity.runAsSystem` where it starts, never by leaving the thread
bare. Test bodies run as the operator (`OperatorIdentity`); a test's raw thread carries it
through `ExecutionContext.wrap`.

A failure state an operator must find without looking lands on an
`AttentionCollector` item or `Alerts.send`. A getter, a log line or an internal
state field is not visibility: the Aug 2026 six-day HTTPS outage had accurate
state in `getHttpsState()` that reached neither (it now feeds
`AttentionCollector.failedProxyListeners`). Status pages, the activity log and
flash toasts are operator-visible but pull-only or action-scoped -- they do not
make a background failure find anyone.

A new alert event is a constant plus an `ALL` entry, and that is the WHOLE
declaration -- the OPPOSITE of the task pin. Coverage is derived:
`NotificationAdminTest` asserts the rendered vocabulary `isEqualTo(ALL.size())`,
and the admin select and validation both read `ALL`, so no test edit is owed. To
test one end-to-end: inline `NotificationDispatcher` + `webhook://default` + a local
`HttpServer`, per `CertExpiryAlertTest`.

## Migrations

The INSTALL schema starts from one baseline migration plus `M002_AfterBaseline` (`2026_10_23_000001`, published
on kuifje and robbedoes 2026-11-08, pinned), `M003_CertificateSigningRequests` (`2026_11_19_000001`) and
`M004_SiteOutages` (`2026_11_23_000001`, both published on kuifje and robbedoes 2026-11-23, pinned) and
`M005_LinkedServers` (`2026_11_23_000002`), `M006_SharedRecords` (`2026_11_23_000003`) and `M007_LinkConfirmations`
(`2026_11_24_000001`, all three applied on starfleet, robbedoes and kuifje 2026-11-24, pinned) and
`M008_StreamPortLists` (`2026_11_25_000001`, applied on starfleet, robbedoes and kuifje 2026-11-25, pinned), then
M009 to M032, published and pinned (`HohenheimMigration`'s doc says where each was applied);
M033 to M035 (`M035_BackupPlaces`) are published too; `M036_SshChecks` is the open one. The baseline is
`src/common/java/be/elevenways/hohenheim/migration/M001_HohenheimBaseline.java`
(version `2026_10_21_000001`, name `hohenheim_baseline`: the workspace's squash-baseline
convention), GENERATED on 2026-10-21 by folding
the operations of the 001..019 chain (`InitialMigration`, M002..M019) into the
final schema; the before/after schema dumps diff empty
(`docs/migration-squash-2026-10-21/`). The chain's data steps vanished: a fresh
install has no rows for them and every live install applied them. Older comments
and docs still cite `InitialMigration` and `M0xx` class names as provenance;
those citations are history, not files you will find.

- Live installs (kuifje, robbedoes, starfleet, daystrom) recorded 001..019, not
  the baseline's `2026_10_21_000001`. They ADOPT the baseline without running it
  through zenit core's baseline mechanism: the baseline declares
  `replaces("001", ..., "019")` (the COMPLETE old chain, no 005), so the next
  `--run-migrations` records it with its checksum and deletes the old rows in one
  transaction (`--dry-run` prints `baseline be.elevenways.hohenheim: would adopt ...`).
  A database holding only part of that chain is REFUSED with nothing written,
  naming the missing versions. `MigrationIntegrityTest.aDatabaseThatAppliedTheSquashedChainAdoptsTheBaselineAndAPartOfItRefuses`
  pins both; `HohenheimBaselineSnapshotTest` pins baseline schema == chain schema
  against the chain's `SchemaSnapshot` rendering (`src/browserTest/resources/hohenheim-chain-019.schema`,
  history: never regenerated).
- The baseline is IRREVERSIBLE (`irreversible(...)`): a rollback is refused
  before any down() runs.
- Every APPLIED migration is FROZEN (2026-08-29). A deployed install's
  `zenit_migrations` row stores each applied migration's structural checksum, so
  editing an operation in one makes the next `--run-migrations` rehearsal REFUSE
  under `database.migration_integrity=fail`. The rule is ONE declared fact plus a
  committed table: `MigrationIntegrityTest.DEPLOYED_THROUGH` is the highest
  version every install that must keep booting has applied or adopted (`HohenheimMigration.PUBLISHED`,
  `2026_12_31_000001` (M035) since the live servers applied it on 2027-01-01; the baseline was pinned from the day it landed),
  and `src/browserTest/resources/migration-pins.txt` carries one
  `<class><TAB><digest>` line per migration at or below it. Editing a pinned
  migration fails the build naming both digests; a migration below the mark with
  no pin fails it as "deployed but unpinned" and the failure prints the lines to
  paste. A deploy that applied migrations raises the mark and adds the pins
  (`tools/deploy-host.sh` reminds it); a pin is never regenerated to make a red
  build green. Comments and formatting are outside the digest.
- A chain has at most ONE migration newer than its last published (live-deployed) version.
  M001 to M035 are published and frozen (`HohenheimMigration`'s doc says where each was applied);
  `M036_SshChecks` is open, and further schema changes edit it until a live deploy publishes it. A block added to the open migration
  after a deploy applied it must be one the reconcile can judge (an added table or column, never a changed column),
  or the next deploy rehearsal refuses: publish it and start the next migration instead.
  Use the ORM DSL (`alterTable` + `addColumn`/`dropColumn`), never raw SQL.
  Existing rows are real, so a column added to a populated table is nullable or
  carries a default, and a backfill is a `builder.data(...)` step -- never a
  hand-written `execute(sql)`. Its `down()` undoes its `up()`.
- Default records are the `Seeder` SPI's job (SEED boot stage), never an
  INSERT in the migration -- `SpamserviceInstallationSeeder`, `RuntimeImageSeeder` and
  `LocalHostSeeder` are the examples.

## Conventions

- Follow the Hawkeye skill for `.hwk` templates; follow the Zenit skill for endpoints, models, migrations, settings.
- Never duplicate document-level boilerplate across templates — use `extend`.
- Before using a framework feature, find an existing working example in this repo or in the Zenit/Hawkeye/Plumage sources.
- Fix the framework rather than working around it in app code.
