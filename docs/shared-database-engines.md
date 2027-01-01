# Shared database engines

Engine processes on a host serving many managed databases, instead of one engine
container per managed database. A host holds any number of them, of every kind and
version; a shared database names its engine, or goes on the oldest one for everyone
of its kind and image line (repository and major version) there, one being made when
none runs that line.

## Why

A dedicated managed database record owns exactly one
`hohenheim:database_container` instance. On robbedoes, with every record dedicated, that meant six Mongo containers
booking 512 to 1280 MB each (3,840 MB of the host budget) for roughly 650 MB of real
use: a Mongo process idles at ~120 MB and WiredTiger floors its cache at 256 MiB below
a 1.5 GiB cap whatever the cap says, so five small engines cost five floors. One engine
holding six logical databases costs one.

## Vocabulary

- **Engine kind** (`DatabaseModel.ENGINE`, tokens `postgres`/`mysql`/`redis`/`mongo`):
  the software. Unchanged, one home, drift-tested against `ManagedDatabase.Engine`.
- **Database engine** (`DatabaseEngineModel`, table `database_engines`): a RUNNING
  engine process on one host, operator-owned, that hosts logical databases. It owns the
  `database_container` instance the way a dedicated database record used to. There is
  at most one per (host, engine kind) that the allocation funnel creates on demand; an
  operator may create more by hand (a second Mongo on a host for a different major
  version, say) and pick one explicitly.
- **Placement** (`DatabaseModel.PLACEMENT`, tokens `dedicated`/`shared`): whether a
  managed database is its own engine container (still fully supported) or a LOGICAL database on a shared engine. `DatabaseModel.ENGINE_ID` is the
  resolved binding of a shared record; the two are one fact
  (`DatabaseModel.isShared(row)` reads placement, and a before-validate hook refuses a
  shared row without an engine or a dedicated row with one). Rows that predate the
  column carry a null placement and read as dedicated, which is exactly what they are.
- **Engine host** (`EngineHost`, server-side): the one resolution every operation goes
  through. For a dedicated record it is the record itself (its own container, its own
  root credentials); for a shared record it is the engine row. Injection, backup,
  restore, readiness, networks and destroy all ask `EngineHost.serving(databaseRow)`
  and never look at the placement themselves.

## Which engines share

`ManagedDatabase.Engine.supportsLogicalDatabases()`: Mongo, MySQL and PostgreSQL do
(each has a real per-database namespace with per-database credentials); Redis does not
(its "databases" are numbered slots under one password with one keyspace ACL model),
so a Redis record is always dedicated and a shared placement is refused by name.

The default placement of a new record is `shared` for an engine that supports it and
`dedicated` otherwise. An ephemeral (tmpfs) database is always dedicated: the tmpfs is
a property of its own container.

MySQL and PostgreSQL ride the same mechanism because it is generic (a create-database
plus create-user script per engine, an exhaustive switch). In production only the Mongo
records were moved; the two WordPress MySQL records stay dedicated until an operator
moves them (one row action each, see below).

## Credentials

A shared database gets its OWN user, created on its own logical database, with rights
on that database only:

| Engine   | Created as                                                      | Connection URL     |
| -------- | --------------------------------------------------------------- | ------------------ |
| Mongo    | `db.getSiblingDB(name).createUser({roles: [dbOwner on name]})`  | `?authSource=name` |
| MySQL    | `CREATE USER 'u'@'%'` + `GRANT ALL ON name.*`                   | `mysql://.../name` |
| Postgres | `CREATE ROLE u LOGIN` + `CREATE DATABASE name OWNER u`          | `postgres://.../name` |

The user is ENGINE-UNIQUE, never a fixed spelling. MySQL and Postgres users are
engine-global (only Mongo scopes them per database), so two records both called
`app` on one engine re-credential each other on every create and one credential
reaches both databases -- observed 2026-09-02 on robbedoes when the second
WordPress record moved beside the first. Three rules keep that impossible:
`DatabaseService.requireLogicalFree` refuses a create whose logical name or user
another record on the engine already holds (`database_logical_name_taken`,
`database_logical_user_taken`); a tenant allocation names its user after its
database (`sqlIdentifier(label)`), never `app`; and the move lane renames a
dedicated record's user to its database name when the target engine already has
that user (logged as `DB-MOVE: ... renames its user`), while a taken logical
NAME is a move refusal by the same key (`moveRefusal`), so the restore can never
land inside another record's database.

The engine's root credentials live on the engine row (`root_user`, encrypted
`root_password`) and are used only by the controller: engine readiness, creating and
dropping logical databases, dumps and restores. A workload never sees them. A dedicated
record's `db_user` IS the engine root (unchanged); its Mongo URL keeps `authSource=admin`.

## Every seam, and what changed

| Seam | Dedicated (unchanged) | Shared |
| --- | --- | --- |
| Provision | own instance deployed, readiness probed | engine ensured running (created on demand, serialized per engine), then the logical database + user created idempotently |
| Env injection | host = own container handle | host = the ENGINE's container handle, port = engine port, `authSource` = the database |
| Link networks | (instance, database) network joins the workload and the database's container | same network shape, the ENGINE container is the member; two workloads sharing one engine still cannot reach each other |
| Capacity booking | own instance at its cap | nothing: the engine instance is booked once, at its own cap (`Engine.sharedFootprintMb`, 1024 MB default, operator-resizable on the engine) |
| Backup (nightly + download) | dump inside own container with own root creds | dump of ONE logical database inside the engine container with the engine's root creds (`mongodump --db`, `mysqldump db`, `pg_dump -d db`) |
| Restore | client inside own container | same, scoped to the database (`mongorestore --nsInclude db.*`) |
| Readiness probe | own container | engine container, root creds |
| Resize | record's ceilings recreate its container | refused on the record (fields hidden, notice names the engine); the engine row is resized instead |
| Destroy | verified container removal, data volume optional | logical database and user DROPPED on the engine (refused when the engine is unreachable, record kept as `destroy_failed`); the engine stays |
| Engine end of life | n/a | an engine is deleted explicitly by an operator, refused while any record still points at it. It does NOT die with its last database: recreating an engine costs a minute and a port, and a booking that flaps with the last delete is worse than an idle 120 MB process |

## Moving a dedicated database onto a shared engine

`DatabaseService.moveToSharedEngine(name)`, offered on the Databases list as the
"Move to shared engine" row action (dedicated, active, engine supports it). It runs
in the background with the record `provisioning` while it works:

1. Stop every live workload attached to the database (their injected address is about
   to change; a write between the dump and the switch would be lost otherwise).
2. Dump the dedicated database, streamed, to `<backup_path>/moves/<name>/<stamp>.<ext>`.
   This file is the rollback and is never pruned by the nightly task.
3. Resolve or create the shared engine of the record's image line on the same host
   (a dedicated record naming no image runs `postgres:17-alpine`, so it lands on a 17
   engine) and ensure it runs.
4. Create the logical database and user with the record's OWN credentials, restore the
   dump into it, and compare the engine's content fingerprint on both sides
   (`dbHash` for Mongo, `CHECKSUM TABLE` per table for MySQL, per-table row md5 for
   Postgres). A mismatch aborts before anything is switched.
5. Flip the record to `shared` + the engine id, destroy the old engine instance (the
   named data volume is KEPT as a second rollback; remove it by hand once satisfied),
   rejoin the link networks with the engine container, redeploy every workload stopped
   in step 1 so it picks up the new address.
6. Any failure before step 5 restarts the stopped workloads against the untouched
   dedicated engine and leaves the record `active` with the failure text in
   `failure_reason` (an attention item names it).

## Tenants and quotas

A tenant allocation (`TenantDatabases.allocate`, the `/manage` create form, a
template-declared database) takes the default placement like every other create, so a
tenant's Mongo/MySQL/Postgres database is a logical database on the OPERATOR's shared
engine. Consequences, all deliberate: the tenant's record is charged to the tenant's
DATABASE quota (`MAX_DATABASES`, `DatabaseQuota`) exactly as before; the tenant's
INSTANCE quota is NOT spent (a shared database is not an instance) and the engine's
memory is booked once against the operator's bucket, because the operator chose to
share one process; the engine row and its credentials are never visible to a tenant
(the tenant panel shows the placement token only); and a tenant still cannot write any
column of its record outside the funnel (`tenant_field_frozen` wins over the placement
invariant by hook order). A Redis allocation stays dedicated and keeps spending an
instance slot.

## Panel and API

- Databases list: a Placement column and an Engine column (empty = dedicated); the
  create form's Placement select (default shared) and an optional explicit engine pick;
  memory/CPU ceilings are hidden on a shared record.
- Database engines list (Deploy group, beside Databases): name, engine, host, status,
  the databases it hosts, memory; create (engine, host, image, ceilings), resize (same
  recreate lane as a dedicated database), delete (refused while used).
- REST verbs (`DatabaseApi`): `GET /api/v1/databases`,
  `POST /api/v1/databases/{id}/move-shared` (admin), `POST /api/v1/databases/{id}/delete`
  and `GET /api/v1/engines` (admin), plus `hoh database list|move|delete` and
  `hoh engine list`. Same gates as the panel -- the move's eligibility IS
  `DatabaseService.moveRefusal`, which the row action's visibility reads too. See
  `docs/paas-api.md`.

## Design choices

- Engine survives its last database (see table above).
- Shared engine default footprint 1024 MB for every sharing engine: UNMEASURED for a
  multi-database load, chosen because WiredTiger only starts using more than its
  256 MiB floor above a 1.5 GiB cap and MySQL's own default is already 1024; an
  operator resizes the engine row when a measurement says otherwise.
- Generic mechanism, Mongo-only production migration.
- A shared record may not declare an image that differs from its engine's
  (`database_image_engine_mismatch`); blank means the engine's.

## What the production moves taught

Five of robbedoes' six Mongo records and starfleet's `skeleton-mongo` moved
through the panel action.

- The restore half streams: `ManagedDatabase.restoreFromFile` pipes the dump
  into the engine's own client over an exec's stdin
  (`DockerClient.execWithStdin`), and because the exec pipe has no half-close
  the client is spelled `head -c <size> | client` -- the byte count is the EOF.
  The first spelling read the whole archive into the heap; a 5.3 GB mongodump
  archive (1.3 GB on disk) killed the move thread with an OutOfMemoryError.
- A move's compensation catches `Error` too, and resets the record to `active`
  BEFORE it redeploys the consumers it stopped: a deploy refuses a database
  that is not active (`database_not_ready`), so the other order left the
  workload stopped after a refused move.
- `database.max_dump_mb` bounds the ARCHIVE, which for Mongo is uncompressed
  BSON (roughly four times the WiredTiger footprint). Size it accordingly
  before moving a large record.
- A row written before M009 reads as `dedicated` at load (afterFind); the
  stored column stays null.

## Moving on a full host, and over-cap dumps

- **A full host does not refuse the move that frees it.** The engine's
  reservation runs inside `InstanceCapacity.withPendingRelease(host, booked)`,
  a per-thread CREDIT on the host limit worth exactly what the dedicated
  container about to be destroyed holds. The bucket is still charged for both
  until that container's row is soft-deleted (the migration window's "booked on
  both" rule); a move that fails after the reservation leaves the host over
  budget by at most the credit, the survivable direction. A host that fits its
  dedicated containers fits the engine that absorbs them. Pinned by
  `CapacityPendingReleaseTest` (the primitive) and the live move journey's
  step 2c (a host one megabyte short).
- **An over-cap binary dump is refused before any byte moves**, naming the
  number: `requireUnderCap` stats the archive inside the container and answers
  `Dump of 'x' is N MB, over the configured cap of M MB; set database.max_dump_mb
  to at least N (nothing was transferred)`. The mid-stream cap stays as the
  backstop for the SQL text lanes, whose size is only known at the end.

Deliberately NOT built: deriving the engine ceiling from the records it absorbs
(the engine's memory is an operator decision the resize action already owns), and
a "move everything" host action (six confirmations with a site check between
them is the right shape for something that stops and redeploys every workload).

## Connections

A server refuses an app a connection when none is free, so the number it takes is a setting of the server
(`connection_limit` on its `database_container` instance, PostgreSQL, MySQL and MariaDB only). It is given on the
container's start command and used from the next start a person or a deploy makes; saving it touches nothing that
runs. A container that comes back by itself after a reboot is the one it was, with the number it was made with.

Left blank it is worked out (`ManagedDatabase.ConnectionRules`): the engine's own number (100, or 151 for MySQL and
MariaDB) up to 1 GiB of memory, then one more per 6 MB (PostgreSQL), 5 MB (MySQL) or 14 MB (MariaDB) above it, what a
working connection was measured to take, of the memory the cache below leaves. A person may set any number the engine
starts with, and is told when it is more than that.

How much memory a PostgreSQL server keeps its data in is set the same way (`cache_mb`): a quarter of its memory when
left blank, never under PostgreSQL's own 128 MB, given as `shared_buffers` with `effective_cache_size` at three quarters.
MySQL and MariaDB keep their own 128 MB: at 1 GiB their base and connections leave no room for a quarter
(`ManagedDatabase.Engine.takesCache`).

Each connection is a process or a thread of the server, so one that takes more than the installation's
`hohenheim.security.container_pids_limit` (512) holds is made with a process limit of its own: its connections and 64
beside them (`DatabaseContainerKind.withProcesses`). It changes with them, at the same restart.

`EngineConnections` asks each running server every minute what it takes and who holds it. An alert goes out once when
fewer connections are free than one busy app opens (24, or a quarter of a small server's) for five minutes in a row:
a deploy runs its app twice for less than that. An app whose last lines say it was refused one is failed in words
naming its database; who holds the connections is said to administrators alone.
