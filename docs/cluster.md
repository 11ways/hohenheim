# Linked Hohenheim servers

One master panel can manage several linked installations. This page describes how
they join, how the master lists and opens their records, which calls it can carry
and what happens when a link stops answering or ends.

## Words

- **Server**: one complete Hohenheim install, with its own database, panel, certificates, apps and accounts.
- **Master**: the server whose panel manages another. **Linked server**: a server it manages.
- A server has at most one master. A server with a master manages no other servers, and a server that manages
  others cannot get a master. Each refusal says so in words.
- A server's own name is the setting `hohenheim.cluster.name` (Settings, Installation). Left empty, the server is
  named after its machine's host name up to the first dot. The master also needs its own https address,
  `network.main_url`: the managed server calls it there.

## Joining

1. On the server that will be managed, an administrator opens Servers and presses **Let another Hohenheim manage
   this server**, beside **Add a Hohenheim server**; it is unavailable, with the reason, on a server that already
   has a master or manages others. A join code of twelve letters is shown once, large, in the card under the list,
   in groups of four with Copy and until when it is valid (ten minutes), owned by that account (core `OneTimeCodes`;
   only a keyed digest is stored, in `linked_server_codes`). A reload shows it no more; the card then says a code is
   waiting.
2. On the master, **Add a Hohenheim server** takes a name, the other server's https address and the code.
3. The master calls the other server's **join**. Inside the one transaction that redeems the code, the managed server
   makes its row of the master, takes its code numbers from it (see "One code per thing") and renumbers; any failure
   rolls all of that back and refuses the join. Both servers then hold a row in `linked_servers`: the master one with
   role `manages`, the managed server one with role `managed_by`.
4. The two commit apart: the managed server before it answers, the master after the answer arrived. So each row is
   made unconfirmed and both sides say "Joining, not confirmed yet" until a status call proves the other side holds
   it (`confirmed_at`): the managed server's row is confirmed by its master's status call, or by its master answering
   its own; the master's row only by the managed server answering the master's call, so a confirmed master row means a
   confirmed managed row. The master's add makes that call at once, so a join that went well is confirmed before the
   add answers. When it cannot be confirmed, each side undoes its own row by itself, nobody repairs anything: the
   managed server undoes a join not confirmed within five minutes at its next failing check (its master's row goes,
   its numbering goes back to its own sequence as leaving does, the renumbered codes keep their new numbers and their
   old spellings), and the master forgets an unconfirmed row as soon as the other side refuses its key. A server whose
   join was undone can be joined again with a fresh code. The master's add that heard no answer says so, and that
   the other server undoes a join it took within those five minutes.

Every creation of a link row, the join answered on the managed server and the add on the master, runs one at a
time under one core lease (`hohenheim:cluster_link`), its checks inside it: one master, a managed server manages
nobody, the name (ignoring case) and the address are free. Two joins at the same instant never both succeed; the
second is refused in words.

Each side keeps the key it presents (encrypted) and only a keyed digest of the key it accepts. A key proves which
server asks; it grants no permission. Each side also pins the other's controller identity
(`ControllerIdentity.token()`).

## The calls on the wire

Every call is a `POST` with a JSON body over https; redirects are never followed and the certificate is verified.
Linked servers are reached on the public internet only, unless the host declares
`hohenheim.cluster.allow_private_networks` in its host network declaration.

| Call | Path | Credential | Answer |
| --- | --- | --- | --- |
| join | `/api/cluster/join` | the join code in the body | `name`, `token`, `build`, `protocol`, `time` and the key the master presents from now on; or `refusal` |
| status | `/api/cluster/status` | `Authorization: Bearer <link key>` | `name`, `token`, `build`, `protocol`, `time` |
| leave | `/api/cluster/leave` | `Authorization: Bearer <link key>` | `left`; the called side deletes its row |
| generations | `/api/cluster/generations` | the key of this server's master | `generations`: per shared kind (model id) its stored generation |
| rows | `/api/cluster/rows` | the key of this server's master | one page of one kind's rows: `before`, `after` (the kind's generation around the page), `rows` (`key`, `code`, `title`, `document`) and `next` |
| changed | `/api/cluster/changed` | the key of a server this one manages | `asked`; the master syncs that server |
| codes | `/api/cluster/codes` | the key this server presents to its master; at joining also the master's `ticket` in the body | `blocks`: per prefix `prefix`, `first`, `last`; or `refusal` |
| codes granted | `/api/cluster/codes/granted` | the key of this server's master, which found this server put back to an earlier state; `granted`: per prefix the highest number it ever granted it | `closed`: how many blocks this server closed; or `refusal` |
| call | `/api/cluster/call` | the key of this server's master | `answer`: the carried call's answer as its surface's data; or `refusal` |
| run | `/api/cluster/run` | the key of a server this one manages | `told`; the run the master carried there takes the state |
| traffic | `/api/cluster/traffic` | the key of this server's master | `op` `opening`: what this server's plate of the master's world map starts from; `op` `watch`: an event stream that stays open, one event a second (see "The traffic of all servers") |
| frames | `/api/cluster/frames` | the key of a server this one manages | `taken`: whether the master's live view goes on |
| move | `/api/cluster/move` | the key of a server this one manages, and the `order` the master gave the move's call | `op` `ticket`: `ticket`, `half`, `host`, `address`, `token`, `server` of the server the app lands on; `op` `repoint`: `repointed`; or `refusal` |
| move open | `/api/cluster/move/open` | no key: the move's single-use `ticket` (30 minutes, for one app from one server) and a `proof` made with the move's agreed key | `transfer`: the open transfer's own token; 401 for a missing or expired ticket, 403 for a spent one, another app, another server or a wrong proof |
| move part | `/api/cluster/move/part` | the open `transfer`, the part's `offset` and base64 `data` | `received`: bytes held so far; 409 when `offset` is not that |
| move land | `/api/cluster/move/land` | the open `transfer` and the archive's `sha256` | `landing`: the landing is ordered and runs on its own; 409 when it was ordered already or the archive is not whole |
| move landing | `/api/cluster/move/landing` | the open `transfer` | `state` `open` (never ordered), `landing` with the `step` it is at (stored words), `landed` with `code`, `host`, `ipv4`, `ipv6`, `left_behind` (sites landed without their access gate), or `failed` with `refusal`; nothing stays on a failure; 401 once the transfer is gone (a restart, or its end kept 30 minutes) |
| move abort | `/api/cluster/move/abort` | the open `transfer` | `aborted`; whatever arrived is removed |
| connection | `/api/cluster/connection` | the key of a server this one manages, and the `order` the master gave the carried write it runs | `handed` and `home` (the home's name); or `refusal` |
| connection hand | `/api/cluster/connection/hand` | no key: the single-use `ticket` the server asking minted (ten minutes, one connection) and a `proof` made with the hand-over's agreed key | `received` and `token` (the receiving server's controller identity); 401 for an unknown or expired ticket, 403 for a spent one, another connection or a wrong proof |
| challenge | `/api/cluster/challenge` | the key of a server this one manages or is managed by, its link confirmed here | `op` `holds` (`name`): `holds`; `op` `publish` (`name`, `value`): `holds` and `served`, once this server's own name server serves it and its zone's secondaries were waited for; `op` `cleanup` (`name`, `value`): `removed`; 400 for a `name` that is no `_acme-challenge` name or a `value` that is no ACME digest |
| sftp | `/api/cluster/sftp` | the key of a server this one manages | `vouched` true with `person`, `name`, `locale`, the master's word (`permissions`, `capabilities`, `scopes`) and `again` (how to ask again without a secret); or `vouched` false |
| recorded | `/api/cluster/recorded` | the key of a server this one manages or is managed by, its link confirmed here | `op` `ask` (`may_be_checked`, as with `rows`): `kept` (whether the caller is kept to chosen people here) and `have` (up to which change its copy is here); `op` `rows` (`standing`, `last`, `sign_ins`, `programs`, at most 300 together, and `may_be_checked`: whether a model of the keeper may look at them also while the caller is kept to chosen people; left out it is no): `kept` and `have`; 400 for a row that cannot be read, of which nothing is kept |

The join body carries `code`, the master's `name`, `base_url`, `token`, `build`, `protocol`, `key` (the key the managed
server presents to the master) and `ticket` (see "One code per thing"). A join refusal answers one of `no_such_code`,
`expired`, `too_many_tries` (429), `has_master`, `manages_others`, `busy`, `master_older`, `master_newer` (409),
`unreadable` (422) or `codes` (502); `master_older` and `master_newer` say the two speak another link protocol and
which of them to update; `busy` means another link or change is under way there at this moment (the link lease, or
the codes lease held past its wait during the join), `codes` that it could not take its code numbers
from the master. Wrong codes from one address spend a failure budget of five tries per fifteen minutes; once it
is spent, no code is looked at. An unknown key answers 401 and names nothing.

The status answer also carries `apps` and `sites`: the server's own counts, as its dashboard (Apps) and its Sites
list count them for an administrator, and `only_look`: whether its master may only look there (see "What a master may
do on a server it manages"), and `sftp`: the address SFTP answers at there, null while it does not run, which the page
of an app there names to a person without an account there. A rows body carries `model`, `after` (the previous page's `next`, or null) and
`limit` (the master asks 200 rows a page; a page answer is read up to 32 MiB). Generations and rows answer only this
server's master: a request with no key, with an API key or any other bearer that is no link key, or with a wrong key
answers 401; a server this one manages, presenting its own valid key, answers 403. Changed and codes answer only a
server this one manages (codes also the server a valid ticket names) and 403 to its master. A refusal names its
reason's code alone.

Challenge is how a server orders a DNS-01 certificate for a name of a zone a server it is linked with answers as its
primary (`LinkedChallenges`, behind the internal publisher's `LinkedZones`): the asking server asks its linked servers
in order which holds the zone, has that one write the TXT value and remove it after the order, a renewal the same.
The answering server writes only into a zone it is the primary of, stamps the row as the internal publisher stamps its
own (`managed_by` acme, `generated_by` acme, declared by the linked-server kind) and sweeps such a row left over an
hour (`ProbeLinkedServers`). An order's refusal names what is missing: no link, the linked server refusing the key,
a linked server silent, or no zone of any of them holding the name.

A certificate ordered so is renewed over HTTP-01 while no zone takes its challenge (its zone left with the link, or its
server is silent), unless it names a wildcard; the next renewal asks for the zone again.

A call body carries `person` and `name` (the person as the master knows them), the master's word (core `MasterWord`):
`permissions` (the declared permissions the caller holds there, see "Assistants"), `capabilities` (per model, the
record capabilities the caller's credential covers there) and `scopes` (those of the caller's key on the master, none
for a person signed in there), then `surface` and `call`: what is carried, as data of core's one carrier (`PeerCalls`).
Surface `zenit:mcp_tool` is an assistant's tool call (`server`, `tool`, `arguments` as the assistant sent them; answer
`text`, `error`, `images`, `structured`); surface `zenit:operation` is an operation of a panel's button (`operation`,
`subject`, `invocation`, `relay`, and `surface`, the placement it was asked from on the master, which it runs under
here; answer `done` and `run`, or `refusal` with `reason` and `words`), or a stop asked on the master of the run it
started (`stop`: the invocation; answer `stopped`). The master's `Accept-Language` carries the caller's languages.
Call answers only this server's master (401, then 403 as generations); a body it cannot read is 400, a surface or call
this build does not serve 404, and scopes not admitting it 403. A call may take up to three minutes. A run a carried
operation started tells the master every state it records (run: `invocation`, `state`), pushed as it happens, the
latest one per run when several wait; only a server this one manages may, and only of a run carried to it (404
otherwise).

Surface `zenit:channel` is a live view of a linked server's thing (core `RelayedChannels`): `op` `open` (`channel`,
`subject`: the thing's key there, `stream`), `message` (`stream`, `message`) or `end` (`stream`); answers `opened`,
`taken` or `ended`, or `refusal` as an operation's. These calls are prompt: they wait the ten seconds of a status
call, never a tool's three minutes, and an open of a server known silent is refused before it is sent. The linked
server pushes the frames of an opened view to its master with frames (`stream`, `frames`: at most 64, in order,
`ended`), one push of a view on its way at a time, at most 256 frames waiting behind it; past that, or when the
master answers `taken` false (the view ended there, or it knows no such view of that server), the view ends there.

### The link protocol

Two linked servers work together whenever they speak the same link protocol: one number (`LinkProtocol.VERSION`,
in the `cluster` package), whatever their builds. A build is information on the Servers page, never a verdict: a
different build alone refuses nothing, raises no attention item and changes nothing a page offers.

- Each side says its number where it says its build: `protocol` in the join body, the join answer and the status
  answer, and the header `Hohenheim-Link-Protocol` on every other call. A build that sends no number (the builds
  before it) speaks protocol 1.
- Join, status and leave are answered in any protocol, so two servers in different protocols still learn of each
  other and can part. Every other call in another protocol is answered 409 with `refusal` `other_protocol` and the
  called side's own `protocol`, before its key or body is read; the caller reads that as the other side's protocol.
- A server whose status answer names another protocol is in the state "Speaks an older link protocol" or "Speaks a
  newer link protocol": nothing is carried there, every call is refused before it is sent in words naming which server
  to update, the dashboard raises one attention item at once saying so, and no outage alert is sent. Its next answer in
  this protocol ends it.
- A thing the other side does not know (a call, a surface, a tool, an operation, an op, a field of a call) is refused
  there for that call alone, nothing changed: an unknown path, surface, tool, operation or op answers 404 with `error`
  `unknown call` and a body it cannot read 400, which the caller says as "<server> does not know this call yet:
  update <server> to use it". A known call naming something that is gone answers 404 with its own `error` (`no such
  order` for a move or hand-over order that expired or was forgotten in a restart, `no such run`), never said as
  "update": a move says the order is gone, a hand-over that the master did not answer; an answer naming no `error`
  this build knows reads as one the other side did not give.
  Every op the move endpoint does not declare (`ticket` and `settle`) is answered 404 `unknown call` before any
  order is looked at. A tool a carried call names that the managed server does not serve is "not known" only for a
  caller offered every tool of that server (a key admitting the whole server); for a key narrowed to some parts it
  answers "unknown tool", as a tool hidden from that key does, so the answer shows the key nothing it may not see.
- A move whose archive format the target does not read is refused before anything stops: the plan names `manifest`,
  the format the source writes, and the target's ticket answer names `reads`, the newest it reads (a target that
  names none reads up to format 4). A target on this build refuses such a plan before it makes anything; for an
  older target that mints a ticket anyway the master refuses that ticket, so the order stays unspent and passes no
  Git connection, and the source refuses it again for an older master. A folder the app gets after the plan makes
  its archive a newer format than announced: the target refuses that archive by its own manifest when it opens it,
  before it makes anything, and the app starts again where it was.
- The number is raised only when a shape that crosses the link changes so that the other side would misread it. A
  drift test (`LinkedServersJourneyTest`, `src/browserTest/resources/link-protocol.pin`) renders every such shape
  from the home declaring it (the call paths, the header, the 409 answer, the join, status and carried-call
  envelopes, the shared rows, the move plan, ticket, settle and repoint bodies, the archive formats, every op, the
  join refusals, the carried-call refusals, the link failures, the call errors and every shared kind with its
  fields) and fails on a change until its author records whether an older server ignores or refuses it (the number
  stays) or misreads it (the number is raised by one). What it does not render is listed at the head of the pin.

## Checking each other

Every minute the task **Check the linked Hohenheim servers** (`hohenheim:probe_linked_servers`) asks every linked
server of both roles for its status: the master checks the servers it manages, and a managed server checks its
master. The servers are asked at the same time, at most eight at once: up to eight silent ones, each waiting one
call deadline of ten seconds, cost those ten seconds together, not one after another. A failing server is asked
every minute too, so its return is noticed within a minute. **Check now** asks at once.

| State | When |
| --- | --- |
| Reachable | it answered the last status call with the identity that joined, in this server's link protocol, whatever its build |
| Joining, not confirmed yet | the join is made here, and no status call between the two has proven the other side holds it |
| Not checked yet | it was never asked |
| Does not answer since ... | nothing was sent, nothing came back in time, or nothing readable came back |
| Refuses this server since ... | it answered, refusing this server's key |
| Not the server that joined | it answered with another controller identity: another database answers there |
| Speaks an older link protocol | it answered in an older link protocol: it must be updated |
| Speaks a newer link protocol | it answered in a newer link protocol: this server must be updated |
| Restored to an earlier state | its database was restored: a kind it shares holds an earlier state than the master keeps |

The Servers page says "Does not answer since ..." from the first failed call. The alert (`linked_server_down`) and
the dashboard's attention item come only once the server has failed for two minutes, the same grace a site outage
waits (`Alerts.DOWN_AFTER`), and at once after "Not the server that joined". One more alert follows when it answers
again (`linked_server_recovered`), only when the first was sent. Another link protocol is an attention item at once,
naming the server to update, and sends no alert. After "Not the server that joined" nothing more is sent to that
address, not even by Check now
or Remove, until an administrator adds the server again.

## What the master remembers

A master keeps its own lasting record of everything a server it manages has, so it knows what should be where also
while that server is silent. The record is core's (`PeerRecords`, tables `zenit_peer_records` and
`zenit_peer_models`): no model of Hohenheim reads it, so the master's own proxy, nameserver, certificates,
supervisors, backups and tasks never act on another server's things.

What is shared is declared per kind (`SharedWithPeersBehaviour` on the model): a kind a person or an assistant
declares, which says what should exist. Shared: access lists and their rules, backup targets, build hooks, database
engines, databases, DynDNS credentials, dynamic DNS names (the names a server keeps current, with the state of its
last report), DNS peers, records, zones and zone secondaries, environments, game domains,
proxy backends, Git connections, apps (instances) with their attached databases, links to other apps, devices, files,
quotas, variables and volumes, app templates with their databases, files, variables and volumes, notification
channels, projects, protected paths,
runtime images, hosts with their storage areas, site sign-in providers, sites with their addresses and redirects,
stacks with their files and services, and the backups, snapshots, database dumps and backups of addresses' own files
(which say what exists of an app's or address's data). Not shared: what the system produces (artifact and build operations, artifact sources, blocked
addresses, certificates and their hand-overs to apps, install media fetches, app logs, port allocations, preview
deployments, reconcile findings, release operations, released
addresses, site outages and sessions, stack deployments, webhook deliveries, task sandboxes and their keys' records,
the group numbers removed shared folders gave back, where a guest asked for names before Hohenheim set them) and what
belongs to the install itself (its controller identity, its Spamservice installation, its system users, its people's
dev handles under its own dev base domain, its linked servers and join codes, its servers' local networks). A kind
added later is not shared until someone declares it; not declared yet are names added by hand to a network, shared
folders and the apps' uses of them.

The master takes in everything at once when a server is added, in the background. After that the managed server
tells its master after every committed change of a shared kind (changed; at most one call on its way and one
waiting), and the master syncs it: per kind it compares the generation (a counter every committed write advances)
and reads a changed kind's rows again whole, a page at a time. The minute check syncs after every good status answer
too, so a lost nudge heals within a minute. A server that does not answer is not retried in between. One sync per
server runs at a time (a lease per server); a nudge during a sync causes exactly one more after it.

The server's page (its name in the Servers list) shows its facts and, in a card under them, "What <master> remembers
of <server>": per kind, named by the reader's word for it (apps, hosts, templates), the number of records kept, each
opening the remembered codes and names fifty at a time, and since when the record is in step. The kinds stand in the
order the panel's sidebar declares their entries (a kind whose entry stands under another, like sites under Apps, at
that entry's place), then the kinds without a place there by their word. How changes arrive stands under that card. A
record's full definition is kept but never shown on a page.

When a kind's generation is lower than the one the master keeps, that server's database was restored to an earlier
state. Nothing is taken in for that kind, nothing kept changes and nothing is repaired: the Servers list shows
"Restored to an earlier state", the dashboard raises one attention item and one alert is sent
(`linked_server_restored`), once. Kinds one version shares and the other does not are named on the server's page
and never guessed.

That server's page then asks it, each time it is opened, what it has now, and says what only the master still
remembers. "Go on with what <name> has now" (administrators only, never an assistant) makes the master's record equal to
that: the dialog names what is forgotten, a press after that server lost anything else is refused, and so is one while a
lost app or address is half of a move between the two that has not ended. Nothing changes on that server; the mark is
cleared, so a later restore alerts again. A restored server's code counters went back too, so each
exchange while the mark stands, and going on itself, tells that server per prefix the highest number its master granted
it before the mark (codes granted): it closes its blocks up to there and takes fresh ones in one transaction, and told
again it changes nothing. A call that failed is made again at the next exchange, and going on waits for it. A server on
an older build answers 404 and goes on as it did. Not covered: what it numbered between its restore and that call, and a
second restore before anyone went on (it is no new mark, so numbers of the fresh blocks can be given again).

The master's database now holds the full definitions of the servers it manages (encrypted at rest with the master's
keyring), never their secrets: a password, key or token a field declares secret or encrypted, and a secret value
inside a JSON field, stays on the server that owns it, and whatever needs one (a database server's superuser, a
provider's token) runs there. Its backups still matter as much as theirs.

A shared kind that the system rewrites on a schedule makes the master read that whole kind again after each such
write. Known today, left as they are: hosts (the host probe stamps `last_seen_at` and the last error at every
probe) and their storage areas (every check stamps `probed_at` and the kind it found), apps (status reconciliation
stamps `status` and `status_observed_at`; the disk observation writes
`disk_used_bytes` and `disk_observed_at` every ten minutes), app volumes (`used_bytes`, `observed_at`, measured),
DNS zones (a secondary's refresh stamps `last_checked_at`, `last_transfer_at` and `serial`), DNS zone secondaries
(every transfer and notify stamps `last_axfr_*` and `last_notify_*`), build hooks (`last_triggered_at` at every call)
and backups, snapshots and database dumps (a scheduled run adds rows and moves their status), and dynamic DNS names
(every report stamps its answer, when and the next one, every five minutes by default).

### A linked server's recovery sheet

The page of a linked server's own machine has a tab **Recovery sheet** at the master too, for the administrators who are
shown that server. It is drawn from what the master remembers of the server's storages (`backup_target`: where, and the
name and moment of the newest recovery archive), so it is there when that server is not. The storage's key is not on it:
that is a secret, and the page says so. Whoever keeps the sheet of each server prints it at that server itself, where the
key is shown after a press and every showing is recorded (`RecoverySheet`; `recover-a-server.md`).

## Git connections of the cluster

A Git connection is one thing of the whole cluster with one code and one home: the server it was made on. A server
that needs it for an app holds a copy (`git_providers.home_token` and `home_name` name the copy's home; core
`SharedWithPeersBehaviour.heldWhereUsed`): the copy keeps the home's code, is read by every reader of a connection
(clone, build credentials, webhooks, pickers) as a connection made there is, is never served to the master (so the
master keeps one record of it, under its home, and `CodeHomes.peerOf` answers that home), and is changed or deleted
by nobody there: "Git connection deploy is a copy of a connection of Kuifje; change or delete it on Kuifje".

A move takes the connection an app builds from along: before the app stops, the server it leaves refuses in words an
app naming a connection it does not hold; the connection travels with its secrets inside the move's sealed archive
alone (never in the plan the master relays, a run's text or any record the master keeps), and the server it lands on
finds it under its code (its home, or a copy it holds already) or stores a copy, its secrets encrypted by its own
keyring at their save; the app's settings then name the connection as that server holds it, in every field its
kind's settings declare as a connection. A landing that fails, or one a stop cut off (taken back at the next boot),
takes back the copies it made; the server the app left removes its copy once nothing there uses it: no live app and
no app template names it in any field its kind declares as a connection (`GitProviders.appsNaming`, the same answer a
delete of a connection is refused by).

A move never widens what a thing may reach. The records it lands (the app, its sites, its Git connections) are saved
there under the name of the person moving it, an administrator, whose own write would mark every target trusted and
whose create plants no grant. So each carries the reach its home gave it instead (`OperatorTrustedWrites.carriedMark`:
whether the home lets it reach any address, or the controller's own files), and
the landing keeps exactly that mark: a tenant's connection aimed at a private address reaches the public internet
alone on the server it lands on too. Who may use a landed record is never more than before: a tenant's grants are
that server's own accounts and do not follow, so the record is the operator's there, and its `shared` flag travels
as its home holds it.

When a link ends, the copies a server holds of connections whose home it no longer reaches become its own: a
managed server leaving its master keeps every copy, and a master forgetting a managed server keeps its copies of
that server's connections and, once the removal committed, tells every other server it manages that this home left
(`home_left`), so their copies become their own too: they keep building, and their operators may change them. A
server that does not hear it keeps its copies read-only, still building.

A connection is given to an app on any server in one call or one write: `app_static_site_set code=AP12
git_connection=G5` names the app and its connection, and the connection's code decides nothing of where the call
runs (zenit-ai: a pick of a kind declared `heldWhereUsed` is a cluster-wide pick), so it runs where the app lives. A
write naming a connection that server holds no row of has it brought there before its input is read (core
`HeldWhereUsed.bringMissing`, the one question every write and the form's pick ask): a code is retired, never
deleted, so the code of a copy removed there still names its old key, and whether it names a row is read from the
rows. The server mints a single-use ticket and its half of an X25519 agreement and asks its master under
the order the master gave the carried write (every carried write carries one); the master judges nothing of the
secret: it adds the asking server's address and controller identity from its own link row and carries the order to
the connection's home as the person (`git_connection_hand_over`), or runs the home's part itself when it is the home.
The home judges whether that person may use the connection (it must be one its connection picker offers them there),
seals the connection's whole record under the agreement, bound to the ticket and the code, and posts it to the asking
server straight (connection hand); a master that is itself the holder is asked the same way. The copy lands with its
home's reach and `shared` flag, its secrets encrypted by the holder's keyring, and the home adds the holder to the
connection's `held_by`. Refused in words before anything changes: the home does not answer ("Kuifje holds Git
connection G5 and does not answer now; nothing was changed"), the master does not answer, the person may not use it,
the code names nothing, or a write on a managed server's own panel or tools (no master's order: "give it to this app
through Robbedoes"); a hand-over the home said it made that leaves no copy there is refused too ("Kuifje handed over
Git connection G5, but this server holds no copy of it now; nothing was changed"). The order a carried write runs
under brings only the Git connections that write names, each
once, while it lasts (ten minutes). The holder lands a hand-over only once its master's answer names the server that
sealed it (the home's controller identity, sealed with the connection and taken from the master's own link row):
anything else is refused ("Git connection G5 was sent by a server that is not Kuifje, which holds it").

The source pick of an app (its form) is the same pick: on the master it offers, to a person the master carries to
its servers (an administrator), the connections of every server it manages that it does not hold itself, by their
code under that server's name, beside its own connections and copies; picking one brings it through the same
hand-over when the form is saved, and the app stores the copy's own row (`GitProviderRefField` translates a posted
code, `GitConnectionPicks`). A managed server's own pick offers its own connections and copies alone. The master
draws no form of a linked server's app (only its overview opens), so a linked server's app is given a connection by
the tool.

A change at the home reaches every holder. A copy keeps the home's version of the connection (`home_version`, a
digest keyed with the home's own key over every value it stores and the reach it gives); every minute check, and at
once when the master's sync of the home took a changed Git connection (or one of the master's own changed), each
holder asks its home, through its master, whether its version is still the home's: a new key or token, a rename, a
changed reach or grant is handed over again whole the same sealed way, to a holder `held_by` names alone. A
connection deleted at its home is answered as deleted: the copy's secrets are wiped, `home_deleted_at` is set, its
app's source pick says "Git connection deploy (G5) was deleted on Kuifje, so nothing builds from it here any more;
give this app another connection" and every build refuses in those words. A move passing a connection on tells its
home which server holds it now; the master lets that through only for a move it ticketed, of that app from that
server to that one, once per connection (`AppMoveOrders.passable`): anything else is refused ("Haddock passed Git
connection G5 on in no move this master ordered, so its home was not told"). A home answers a renewal asked by a
server it did not hand the connection to in one sentence, whether the code names nothing there, a copy or one of its
own; "deleted" is said of a code that named one of its own whose row is gone, since who held it went with the row.
No call to another server runs while a database transaction is open (the hand-over refuses one). The master's
Git connections list and record page say where each of its own
connections is used ("Used on: Merlina, Feeny"): from what each server SAYS it holds, the state kind
`hohenheim:git_connection_held` (`GitConnectionHolds`: the code and version of every copy it holds), never from the
home's `held_by`, which is only the list of servers a renewal may be handed to. A managed server hears no other
server's word and draws no "Used on".

A holder keeps a copy while something there names it: at every minute check a copy no live app and no app template
names (`GitProviders.appsNaming`), changed longer ago than a hand-over's life and not made by a landing still under
way, is removed, and its home drops the holder from `held_by` (a write refused after it brought a copy, an app that
went, a template deleted). A home (or the master between) that does not hear such a let-go, or a move's passing on,
is told again at a later minute check (from one minute, doubling to half an hour) until it hears it; a copy held there
again first drops the let-go not yet heard. The words waiting to be told again live in the holder's process: a
restart before the home heard one leaves its name in `held_by`, never in "Used on".

A move between servers takes along the app's folders, settings, variables, files, sites, addresses, certificates,
redirects, protected paths, what guards them, databases and Git connections. What it does not take along refuses it
in words before anything of the app stops, naming the thing and what to do (`MoveLosses`): an environment grouping,
being made by another record here, schedules, build hooks, running previews and certificates handed to it. The backup
target of the app and of each database it takes along travels by its name; the server it goes to refuses at its
ticket, still before anything stops, when it holds no target of that name.

What guards a site or a protected path moves with it, or the move does not start (`MovedSites`). An access list that
only the moving sites and their paths name (no other site here, trashed ones included, and no other path) moves
along: its record, its rules in their order and nesting, their data as stored (a signed link's secret and the one it
replaced while that still works, a password's hash), its shared flag and their codes, the secrets inside the
encrypted archive and encrypted again by the receiving server's keyring at its save, the certificate's private key's
road. A link signed before the move opens on the new server with no one doing anything. A grant of a linked server's own
accounts on it does not follow, the master's does (`MovedGrants`). Which lists move along is decided once,
while the move holds its record (an address marked leaving; an app held by the move in this process until its
capture is done and it is stamped migrating), and stored on it (`move_access_lists`, beside its other move facts; an
app's on each of its sites, an empty set marking a site that travels) before the carry that is sent is made from that
set and judged against the ticket again. The retire, the settle of a lost answer, the boot and the take-back read that
set and the sites holding it, trashed or not, never a carry made again. While the move goes on (on the server it goes
to while it arrives too), such a list is held still: a person's change of it or its rules, its delete, a protected
path's change or delete, and a site, path or stream newly pointed at it are refused in the move's words on every
road. These gates read nothing while no record of that server is in a move (read once at its boot, then set by each
move): a plain save costs what it did before. Once the other server confirmed the landing, the server it left deletes
exactly those lists for good with their rules, in one transaction with letting go of the leftover's guards: a list
holds secrets and has no trash, and the leftover is never restored; a move back lands it again under the same codes.
A list a live record here names stays, and the outcome says so (only a build without the hold lets that happen), so a
move never leaves a site naming a list that is gone. The leftover holds no guard: its protected paths go and its own
list and provider are let go at the retire, so it never keeps a list that stays in use ("it protects /private") or
blocks its delete. An app's lists land in the transaction that ends its arrival: before it, no person can see or
write them, and a landing that fails leaves none. An access list other records
here name too stays here: the moving site or path lands guarded by the access list of the same name there. A sign-in
provider (a site's own, or one a moving rule names) holds an outside party's client secret and does the same: it
lands on its namesake there. The plan names the lists and providers by name (`access_lists`, `auth_providers`, and
the lists that move along by key in `access_lists_moving`), and the server it goes to answers which of those it lacks
(`access_lists_lacking`, `auth_providers_lacking` in its ticket answer), never its other names; a move needing one it
lacks is refused before anything stops, in words naming the site or path, the list or provider and the server, and
so is one landing on a name that server holds more than once (it refuses the ticket, naming it). A reference to a
record missing here travels as false, which no name equals: refused before the other server is asked for a ticket,
never landed open.
Nothing that guards a site is dropped with a line in the outcome; the
outcome names each list that moved along, and site by site and path by path the namesake that guards it now, since
that list holds that server's people. A server of an earlier build does not say it lands redirects and protected
paths (`carries` in its ticket answer), so a move of sites holding them is refused there in words; one that does not
say it lands access lists is sent none: a path lands on the namesake there as that build lands it (the list here
stays, as that build left it), and a site guarded by a list or provider of its own is refused, never landed open
(stricter than that build toward itself, which landed it open). A server of an earlier build moving a site guarded
by a list or provider of its own here marks it `@left_behind`: the landing is refused in words naming the site, and
the site is served on that server again as after any failed landing (stricter than that build, which landed it
open); the landing's `left_behind` answer is always empty. A site whose own access list was deleted is served
unchecked, as the list's delete dialog says, and a protected path naming a missing list is denied to everyone. A
template link binds to one server's catalog, so it is dropped by design and the run's outcome says so ("... runs
without one"). While the server a move left forwards the moved names, every certificate row there naming one stays as
it was, names included: the forward answers TLS with it and dials https for it, trusting besides the public
authorities exactly the chain that row holds (the other server answers with that very certificate, which may be
uploaded and signed by a private authority or by itself), the name still checked; no other upstream dials so. A row
naming only moved names has given up its code and is listed nowhere (`list kind=certificate`, the panel) until its
forward ends. The forward's end, in one transaction,
deletes a row naming only moved names and takes them off a row naming others too; a move without a forward does so at
once. Until then no other writer touches such a row: the daily sweep of unused certificates counts a name a forward
passes on as in use, and the renewal look selects no row naming one, whose HTTP-01 challenge the forward would carry
to the other server; it is due again at the first look after the end.

A move that has not established where its app or address is (the landing's answer lost, a take-back the other server
did not confirm, an app that would not start here again) ends its run abandoned, in its words followed by "The outcome
is unknown. Check what changed. Do not repeat this operation.": nobody repeats it blindly, and the settle finishes
it. A move taken back, or refused before anything stopped, stays a refusal.

An address of its own (a site serving no app) moves by the same move: the same order, ticket, keys, transfer, landing,
settle of a lost answer, forward, repoint and retire (`AppMoves.Run` with the address as its subject,
`InstanceOperations.MOVE_ADDRESS_TO_SERVER`, the tool `app_move` given its code, or the Move tab on the address's page,
operators only, its "to another server" card alone; on the master the tab opens for a managed server's address too).
the op `receive_address` of the move surface; a target of an earlier build answers it as an unknown call and the move
is refused before anything changes. It carries its record and settings, names, certificates, redirects and protected
paths, and every file it serves from every storage it reads (`MovedAddress`), every file's sha256 inside the encrypted
archive. The source writes nothing of the files and asks no room for them (the reason to move an address is usually
that its server is full): it packs the archive twice straight from the storages, once into a measure for its exact size
and sha256, which the transfer's open and landing order name, and once into the transfer as it sends it, a part at a
time (`OutgoingArchive`); both packs write the same bytes (one IV, one moment on every entry), only the second leaves
(`BackupCipher.Repeatable` refuses a second), and bytes other than the measured ones (a file changed in content or
size in between) end the move in its words before the landing is ordered, taken back. A move
of N bytes of files reads them twice on the source and stages the archive (about N, less what compresses) once on the
target beside the N bytes it lands; the wire is the app's. An app's archive is still staged on the source first and
read as before: sent once, then hashed once for the landing order.
Nothing stops: it is served on the source until it is served on the target, and from the
move's last look at its files on, a new upload is refused in words naming the move and the server (`SiteFiles`, then
its record's facts `SiteMoveFacts`, which every write but the move's keeps as stored). The target checks its room at
the ticket and again before it lands the files, lands the records arriving (disabled, so no build routes them, and
refusing every write to their files in the move's words), puts every file in its own site-files place, each digested as
it is put and held to the checksum the archive's whole read verified, counts them against what was sent, and only then,
in one transaction, enables the record, adopts the codes and ends the arrival: landed. A landing that fails, and the
settle or the boot of one a stop cut off, takes back exactly what it made (the record with its names, redirects and
protected paths, the certificates it noted it made, its files) and nothing that was there before; a leftover of an
earlier move away keeps its codes and gets back its slug, which a landing suffixes once, never twice. A landed copy is
evidence of the landing whether or not a person trashed it since, for an app and an address alike. The source then
forwards the names and retires the address in the one safe order: out of service first (no live record ever routes
to an emptied site), then its files from every storage it read them from (the point of the move is that the room
comes free), then its certificates, and last one transaction giving up its codes and turning its leaving fact
(`move_to`) into its moved-away fact (`moved_to`). Until that last write it is stored as leaving, and the settle and
the boot find leaving and arriving records in the trash too, so whatever failed in between is finished: a storage
that refuses a delete keeps it leaving, the outcome says the files are still there and that the server removes them
again, and the settle's backoff and each boot do so. Its record stays in the trash, which refuses to restore it while
it leaves and once it moved away. Every change of its files (a write, rename, delete, folder, unpack, pack into it, a
move of them to another storage; the panel, SFTP and the tools alike) passes one gate (`SiteFiles`) that refuses it
in the move's words while it moves away or still arrives; a file tool asks that gate as its availability, so it is
refused at once rather than waiting for the record the move holds; reads never wait. Refused before anything starts,
naming what to do: an address that is still arriving or already moving, a site that serves an app (it moves with its
app), a
static root that is a folder of the host, the panel's own address, and a move asked on a managed server's own panel
(it is moved from the master).

## What the master is told of how things are doing

The record says what things ARE; how they are DOING is state, kept beside it the same way. Each server offers, per
app of its Apps list, the facts that list draws (`AppFacts`: name, kind, address, host, HTTPS and the verdict, in
copy keys, never words), as the state kind `hohenheim:app_state` (core `SharedStates`, producer `AppStates`). It
travels the generations and rows calls, is told at once after every committed change of a shared kind and when a
site's outage latch turns, is compared at the minute check, and is kept in the same core tables under that kind,
left out of the kept counts. Its generation lives in the owning server's process, starting at that process's start,
so a restart only moves it forward. A master reads every server's apps' state with two statements: its links and
the kept state of all of them. A silent server's state stays as it last told it.

The master's Apps list draws its own apps and, for an administrator, every linked server's apps from that state
with its own cell code (`AppDirectory.everyServer`): a Server column and filter exist only while it manages a
server, a linked server's row says it has no page here yet and opens nothing, and a silent server's rows recede,
draw no state glyph (`HealthTone.SILENT`), say when it last answered and are named by the list's notice. A person who is
no administrator sees those the master's grants give them something on, in "Your services". The sidebar badge and the dashboard count
this server's own apps only.

### A managed server's own updates

Each server keeps its machines' updates itself (`SystemUpdates`): it reads them, installs its nights by its own switch and hour, and keeps
its installs. What its master shows without asking travels on the server's own shared record (`hosts`, the column `system`, read by
`SystemSummary`): how many updates wait, a restart, the last outcome. The page of a managed server is read where it lives through the
carried read `hohenheim:server_system` (`SystemHeld`: its state and installs, every installed package, or a rehearsal), and every
operation of `SystemOperations` runs there. An older server does not know the read; its record has no `system`, which says "not
read", never "up to date".

### How fast a managed server is

Each server tells its master, per machine of its records, the runs a row of the side-by-side Speed view reads and
what the machine said about itself, as the state kind `hohenheim:speed_state` (`SpeedStates`). A managed server's
Speed tab on the master is read where its machine lives, through the carried read `hohenheim:server_speed`
(`SpeedHeld`), while its link is reachable; Measure now, Stop and the weekly time are carried there. What the master
says of it comes from one vocabulary (`SpeedKnown`), judged by the link's state: reachable shows what it told as it
is; "Not the server that joined" shows nothing told as that server's; every other state shows what it last told,
with that state in its own words and when the master took that state (core keeps a told entry's last change, not
each later sync that found it unchanged). A server whose build does not know the read (a read it does not serve, or
a build before carried reads, which answers 404 unknown call) or does not tell the kind reads "Not known on this
build"; one that answers what this build cannot read, or breaks the master's bounds (at most six pages, a cursor
that moves on, 200 runs, 30 seconds), reads so, never an error page. Every value told or answered is taken by its
kind and range (a fact by its `Fact.Kind`, a weekly time's weekday 1 to 7, hour 0 to 23, minute 0 to 59), and what
fails is "not known". An older master does not declare the kind: its sync skips it as not declared here and keeps
nothing of it.

### What is started over SSH

A server that records what is started after an SSH sign-in (`security.ssh_recording`, off by default; `SshRecording`, `SshRecorder`)
keeps its own rows and hands every new or changed one over within a second (`SshRecordLink`): a managed server to its master, a master
to the linked server `security.ssh_recording_keeper` names, never one kept to chosen people. Each change has a number that only rises
and the keeper says up to which it has, so one that was away gets the rest. A copy never loses text and its counts never fall.

- A server kept to chosen people hands over nothing while its own `security.ssh_recording_sent_while_kept` is off, the default: it
  asks first, without content, and an answer that does not say is taken for kept. Root on the keeper reads what is stored there.
- A model of the keeper looks at the copies of servers managed from it (`SshChecks`, `security.ssh_check`), never at its own master's;
  one kept to chosen people only while its own `security.ssh_check_while_kept` is on, which each hand-over says (`may_be_checked`).
- Its rows are shown to whom `ServerSight` shows the server, and go when the link is removed.
- A sender says something each minute: five minutes of silence while its link answers is told (`linked_server_recording_silent`).

### The traffic of all servers

The master's world map draws a plate for each server it manages (`TrafficAsks`, over the channel `hohenheim:traffic_linked`). It holds
ONE answer a server open (`traffic`, `op` `watch`) however many people look, from the first who opens a map to the last who leaves;
the server counts nothing for it otherwise (`ToldTraffic`). A second crosses as one count a country, and what was stopped one by
one, at most 20, the rest counted (`TrafficWire`, the one home of the shape): a few hundred bytes at 42 requests a second and hardly
more at ten times that. Every viewer who joins has the opening asked once more (`op` `opening`).

- A server that does not answer, or whose held answer is silent for 12 seconds, reads "No answer" and is asked again every five
  seconds; one that answers 404 or 409 reads "Older version" and is asked again each minute. Nothing is drawn or guessed of either,
  the total says "6 of 7 servers", and a plate that comes back starts from a new opening.
- Whom a viewer is shown is asked every second (`ServerSight.managed`): whoever loses a server hears that it goes and nothing
  after, and its part leaves every total. A TV link shows what its maker is shown at that moment, and no address.
- Plates stand west to east, by the country of the address the server answers at until it tells its own. Its sheet leads to
  the report on its own Traffic page, at its own address; the TV page does not.
- Seconds are stamped with the master's clock. A call between two servers is told by its bare address and given its plate by
  the master; one from a server kept to chosen people stays a visitor's for every reader.
- A managed server's own map draws itself alone.

## One code per thing

A code (`AP12`, `S14`) names one thing in the whole cluster, the same on every server, with no server letter in it.
The master draws numbers from its own sequence per prefix and hands each server it manages blocks of them in
advance (core `CodeGrants`, `CodeBlocks`), so a managed server creates things while its master is off. Where a
server's numbers come from is one fact, read inside every allocating transaction: it has a master and holds a block
that master granted. Every allocation and every change of that fact hold the lease `hohenheim:cluster_codes` until
their transaction ends, so no creation ever straddles a join or a leave.

- **Joining**: the managed server counts its coded records per prefix and asks for a number for each plus one spare
  block, above the highest number any of its codes of that prefix holds (codes, presenting the master's `ticket`
  from the join body, since the master holds no row of it yet); the master raises its own sequence to that number
  first. The managed server keeps the blocks and gives every code a new number from them, in the join's own
  transaction. The old spelling of a renumbered code keeps naming its thing on that server, and a name made of a code
  follows it: an app answers on its links to its code and to every code it had before (`AppLinks`, `ap24.internal`), its
  older borg archives stay its own. A container made before the join answers to the old name alone until its app is
  deployed again. Two things change their spelling with the code: the group a shared folder has inside a sandbox's
  computer (`hohenheim-sf12`), at that computer's next start, and the ids the sandbox API shows for shared folders, where
  the old one is still taken. A join that took more
  than half the master's call deadline, or got no block of a prefix it asked for, is refused there, so the master
  never gives up on a join the managed server kept. Before joining, the join card says how many things get a new
  code (core `CodeBlocks.renumberedAtJoining`): every coded thing, exactly.
- **More numbers**: a prefix with fewer than half a block left asks one more block: after every creation on a
  managed server the numbers left are compared with that mark in the background, and the minute check that reaches
  the master asks too. A block is 100 numbers, 1,000 for a delivery (ND) and a reconcile finding (RF), and 50,000 for
  a task run (TR), of which a busy server makes some 36,000 a day: half a block of runs lasts more than half a day.
- **None left and the master silent**: a record is written at once without its code and gets one when a block
  arrives (core `CodeBlocks.hold` fills them, the next start too): an alert and its mail, an inbox item, a run, a
  backup, a snapshot, a dump, a certificate, a deploy with its release, whoever asked for it. Until then words name it
  "#" and its key (core `RecordCodes.nameUnjudged`). A kind whose code others keep as a name from its first moment
  declares that instead (`RecordCodeBehaviour.Allocated.requiredAtBirth`), and its creation is refused in words ("No
  numbers are left for new apps; this server gets more from its master when that answers.") and writes nothing:
  - an app a person makes or a sandbox takes as its computer (AP: its folder over SFTP, its archives, its name on
    other apps' links), never one Hohenheim generates, as a release or a preview;
  - a site (S) and a shared folder (SF): their folder over SFTP;
  - a database (DB): its dumps' archives;
  - a git connection (G): the name of every server's copy of it.
- **A link without blocks** (made before codes were cluster-wide; no such link exists): it keeps its own sequence
  and is never renumbered unannounced; it takes part once it is joined again.
- **Leaving**: when the link ends on the managed server, it goes back to its own sequence, raised above every number
  it holds or was granted; its codes stay.
- **Where a code lives**: the master answers it (core `CodeHomes.peerOf`): a shared kind's thing from its record of
  that server, any other code by the grant that holds its number, else its own.

The master records a join's grant void (core `CodeGrants.grantJoining`) and puts it in force in the transaction that
adds the joined server's row (`CodeGrants.joined`). A refused or abandoned join leaves a void grant: its numbers are
never handed out again, and the master answers that a code among them lives on no linked server.
A join the managed server kept while the master never recorded it (the master's add lost the answer) leaves the
managed server's codes in such a void grant as well: the master answers that they live on no linked server. The
managed server undoes such a join itself once it was not confirmed in time (see "Joining").

## Assistants

Connect to the master to work across installations. An ordinary call naming records
by code runs where they live: `read codes=["AP12"]`, `history code=S20`,
`variable_set owner=AP12 set=[{key,value}]`, `list kind=variable of=AP12` and
`run_read code=RUN8`. A local call sends nothing. A call naming records on one
linked server is carried to it; mixing servers in the same ordinary call is refused.
Cross-server moves have their own protocol. A list without an owner runs on the
master and can include kept records from linked servers (for example apps,
filterable by server). Linking does not make every tool available on every server.

A carried call runs on the linked server on the master's word: the master is the one place of accounts and rights,
and the linked server needs no account for the person and decides nothing of their rights. The master sends the
person's id and name as it knows them and its word: the permissions it says they hold (every declared permission the
caller holds there, already narrowed by the scopes of the key the assistant used), the record capabilities that key
covers there and its scopes; the linked server runs the call as a person spoken for (`SpokenForPrincipal`) holding
exactly that word, and anything the word leaves out is refused there. For an administrator of the master the word is
their permissions. For anybody else it is `records`: per kind and record key there, the rights the master's grants give
them, beside the one permission that opens `/manage`; everything else they hold was given for the master's own things.
They are carried only to a server on whose things something is given to them; any other code answers as an unknown one.
A server on an older build ignores `records`, finds no permission and refuses everything.

A right on a linked server's thing is given on the master, on the app's Access tab or with `share_set record=<code>
to=<person or project>`, and stands there as an ordinary record grant whose record id is `held:<link>-<key there>`
(zenit `HeldRow.subjectKey`); a project holds such a thing like its own. Core's `HeldRights` answers what a reader may do
with a kept row; the linked server judges the call again, over its own rows, when it arrives. What is shared with every
account there (an access list, a Git connection, a storage) is not shared with a person spoken for. Removing the link
ends every grant on what that server has, in the same step.

The grants follow a thing that moves, by its code (`MovedGrants`), an app's addresses, databases and containers with it.
That hangs on the thing leaving, not on an answer of the move: a linked server's record that goes in a sync, or this
server's own that a landed move takes out of service. When the new server has told of it, they go to its key there;
until then they wait under its code (`HeldRow.waitingKey`), give nothing, and the nightly sweep of grants on things that
are gone leaves them alone. Every sync looks again. A thing deleted on a linked server leaves in the same way, so its
grants wait too and are there again when it is restored; they end after seven days, once every linked server is in step
and none has the code.

The linked server's history names the person by the name the master gave, alone ("Ada", never after a kind), kept
there as a record of the master (`PeerRecords.keep`, kind `zenit:spoken_for`), through the master. A linked server's
key speaks for nobody on its
master. A silent server answers "Kuifje does not answer; nothing was changed"; a change sent without an answer says it
may or may not have been made. After a carried change the master brings its record of that server in step before it
answers.

A linked server's app opens on the master's SAME record page as a local one: a workload at
`/admin/instances/<server key>-<id>/page/overview`, a website at `/admin/sites/<server key>-<id>/...`, the record
being the master's kept row of it (zenit `KeptRow`, a `HeldRow`). Only the overview opens (`servesHeld`, drawn from
what that server told, its live memory and CPU gauges from that server's own stats channel relayed through the master:
the same element as a local app's, its link naming the app by its key among every server's, `RelayedChannels`;
only an administrator of the master opens it, and the view ends when that right ends, at the socket's next check, or
when that server goes silent); every other tab, the form and every verb that does not declare
`OperationFact.RUNS_WHERE_SUBJECT_LIVES` are absent. Start, Deploy, Stop, Restart, Roll back, App update and Move host
declare it, so the same buttons a local app shows carry the same operation to that server (`/api/cluster/call`), and a
silent server's app offers none. App update is offered on whatever that server tells it applies to (whether the app's
template has an update script is that server's to judge). Move host is placed on the page itself, its host chosen from
that server's hosts as the master keeps them (a local app's move stays on its Migrate tab, whose survey reads this
server's hosts). A linked server's stack opens nothing yet.

A thing is made on a linked server by that server's own create. A create from a template runs where its template
lives: the master's template catalog lists every linked server's templates beside its own (a Server column and filter
only while it manages a server), and a linked server's template offers its create as that server tells it offers
it, none while it is silent. The form the master draws asks that server's own choices from what the master keeps of
it alone (zenit `KeptRecords`: its hosts by name, its projects, the template's variables, and every record pick or
record id of a shared kind, such as Put something online's access list); the linked server resolves its own form
again and judges every value, and its refusal of a field lands on the master's field. A pick of a kind no server
shares (install media, certificates, ports) offers nothing there and is refused as "cannot be chosen from here". Hosts
and projects
are offered to an administrator alone: that is whom the master carries, and the linked server shows an administrator
every one of them. The new app takes its code from a block the master granted, so it follows the master's numbering,
and opens on the master once the master's record is in step. The tool `app_create_from_template` with a linked
server's template code is carried there the same way, and so are `put_online` and `put_service_online` on a linked
server's template (the service's run judged there before it starts). A change asked of a server already known
silent is refused before it is sent, in the words its pages say it with. An address (a site) is made on a linked server
by its kind's tool naming that server's host by its code (`address_static_files_set server=SR5`), the road an app's
create takes: carried there, its answer says `server: Kuifje`. On a server with no master `server` names only the host
Hohenheim itself runs on; on a managed server only its master's carried call may name it (a code typed there may be the
old spelling of a host there that is a host of the master now). `server` is an argument of the tools alone: the
panel's create form draws what it always drew. A create without a template (a database, a workload from its kind) is
not made on a linked server yet.

A person of the master signs in to a linked server's own SFTP as themselves (`<their address>.<code>`, their SSH key
or an API key of theirs on the master), with no account there (`ClusterSftp`, zenit-sftp's `SftpVoucher`): only when
no credential of that server matched and no enabled account there has the address, the linked server asks its master
(sftp), which answers for an enabled account of that address whose credential it is, only for a person it carries
there (the same judgement as a carried call), with its word for that credential. The session runs as a person spoken for,
asked again at most every ten minutes in the background: a no ends it, silence keeps the last yes for at most an
hour, asked again no sooner than thirty seconds after each silence. A server with no master asks nobody and reads
nothing more for it (whether it has a master is known to the process from its start). Each peer address may ask at
most twenty times in ten minutes, and a wrong password spends that peer's failure budget whatever the master could
say. The master gives each managed server ten password no's in ten minutes (`hh_cluster_sftp_passwords`, a yes
given back); past them it answers 429 unverified, which the managed server takes as an unreachable master.

Every proxy removes the whole `X-Hohenheim-*` family from every HTTP request it forwards, whoever sends it and on
every route, a linked server included (a TLS passthrough site's traffic is never read, so nothing is removed there);
only a trusted front's `X-Hohenheim-Key` is read first, as that front's credential, and a check's `X-Hohenheim-Ask`
proof, which keeps that ask out of the site's traffic and access log (`AskProofs`: per round, host and nonce, keyed by
the master's round keys handed with the round's `ask` call, accepted once).

## Who sees a linked server

A server the master manages is open (everyone whose rights reach it sees it: administrators, and people given something
on it, who see those things alone) or kept to
chosen people (`LinkedServerModel.KEPT_SINCE`; the people are grants on the server's record). A server that is added
starts kept to whoever adds it. `ServerSight` is the one decision, `ServerPeople.change` the one change, behind the card
"Who sees this server" on the server's page and the tool `linked_server_people_set`.

Anyone else finds nothing of a kept server on the master, administrators included:

- no row, count, filter, move target, alert, run or history line has it, and its page, codes and tools answer as for a
  server that does not exist. A saved list that picks it lists nothing. Nor is anything that was sent about it, to
  whomever, in the log of deliveries (`ServerSight.keepHistory`, which zenit-delivery's lists follow);
- where words must mention it, they say "another server", to a person and to another linked server alike, also after it
  is removed: the refusal of a certificate's order, which is kept with the certificate, says so to everybody. A linked
  server is told the name of no other one, nor where a kept one answers: only bare addresses never
  to ban (`spared` in the minute's status), without a word of whose they are;
- its addresses and watched things are asked from outside by the master and by itself alone (by itself alone where that
  master may only look), never by another linked server, and it asks none of theirs (`CheckRounds`). When one of its apps moves, from or to it, no third
  server is asked to repoint a DNS record: one in a zone of a third server is changed by hand;
- the rule the master writes in the VPN for private names, which every device on it reads, leaves out the address where a
  kept server answers them;
- a ban of its address, there as on the master, is refused in the words of any address that server works with, and
  whatever counts or draws our own servers takes who comes from it for a visitor like any other;
- a change of its people is one line in its own history and one message to everyone who saw it or sees it now; alerts
  about it leave the inbox of who no longer does;
- nobody gets past this through somebody's account: changing, merging, ending or signing in as an account that sees more
  than the actor does, its keys and roles, and pointing a sign-in provider elsewhere are refused;
- one of its people stays an administrator, so it can always be opened again.

The master's own work (checks, syncs, the proxy) goes on as for any server.

The recovery archive holds the database and the keyring, so in the clear it holds every link key. While a server is
kept, no archive is made without a passphrase (`KeptArchive`; the dashboard says so without a word of what is kept),
and the passphrase, its switch and the archive's storage are changed only by an administrator who is shown every linked
server. No address serves a folder or forwards to a socket that Hohenheim's own rights open (`HostPlaces`), nor a
recovery archive, wherever a storage of this machine keeps it, and no app is given a drive or the memory as a device
file. Root in a privileged system container is close to root on the machine, so while a server is kept, only an
administrator who is shown every linked server makes one, or makes an existing container one (`PrivilegedContainers`,
judged on the write: page, tool, template and restore alike). One that is privileged already can still be changed.

What it does not hide:

- whoever runs the master's apps as he likes: a sign-in server that runs there as an app says who everybody is, and
  root in a privileged system container is close to root on the machine;
- root on the master reads its database, and may change a settings file or environment variable that decides who signs in
  as whom. A server is hidden from accounts, not from the machine's owner;
- the one refusal about an account ("... or by somebody who may see as much as they do") hints that something is kept.
  Accepted;
- an app that moves from or to a kept server takes its address with it, and an address says which machine answers;
- the access log and the traffic report of the panel's own address: they count the calls of every link by address and
  path, one of `/api/cluster/status` a minute, without a word of whose they are. The report keeps totals alone, so one
  visitor cannot be taken out of them for one reader;
- what a server itself reports to a spam service it shares with others: it stands there under its own name, for whoever
  may open that spam service, until `security.reports_name_this_server` is off on that server. Keeping it changes no
  setting of it.
- a label somebody gave on the master itself, like the comment of an SSH key that opens it, and its bare address among
  the addresses the master's sshd never penalises;
- to the linked server that holds a Git connection one of its people gives to an app there: the two hand it over
  straight, so that server learns the address. That a server left, by an identity without a name, is told to every
  linked server.

## What a master may do on a server it manages

Everything, by default. On the managed server the setting `hohenheim.cluster.master_only_looks` (Settings, Linked
servers) lets its master only look. It exists for a server whose people do not all trust whoever runs the master's
machine: that person can take the key the master presents and say to be anybody, so only the managed server can refuse
him (`MasterReach`). While it is on, the managed server:

- answers its master's join, status and leave, generations and rows (what it has and how it does, never a secret),
  traffic, codes granted, and how a move under way ended (landing, abort);
- refuses every other call before reading it, 422 `only_look`, whoever asks: every start, change, console, log, file
  and read carried in a call, moves to and from it, Git connections handed over, DNS challenges, checks from outside,
  and SSH recordings handed to it for keeping. A call added later is refused until `MasterReach.LOOKS` names it;
- does for itself what a master does for the servers it manages (`MasterReach.masterDoes`): it leads the round of checks
  over its own addresses and watched things, tells its own people and closes what was open at the join, as it did before
  it had a master; its master asks it nothing and its lists say "Checked by its own server". It writes the VPN's rules
  for its names itself;
- hands its SSH recording to its master only when its own `security.ssh_recording_sent_while_kept` is on, whatever its
  master says of who sees it;
- lets nobody in over SFTP on its master's word, and ends the sessions that came in so at their next asking (ten
  minutes at most). A live view opened earlier ends with its next frame.

The status answer says so (`only_look`), and the master then offers nothing there: its pages show what it remembers
and say to work on that server's own pages. The setting is changed on that server alone; its master cannot switch it off.
Switch it on when no app is moving to or from that server: a move that waits for its other side then stays waiting.

It does not cover an account of the managed server that signs in through a sign-in server running on the master: its
administrators need an account of its own there. Its master still tells it which addresses never to ban.

## Removing

**Remove** asks the other server to forget the link (leave) and then forgets it here, whatever the answer:

- it answered: the link is gone on both servers;
- it did not answer: the link is gone here, and the other server keeps it until it is removed there too;
- another database answers at the address: nothing is sent, the link is gone here.

Removing a link also forgets, in the same step, everything the master kept of that server and every right given on its
things.

## After an update

Nothing to do: the new tables and columns start empty and an upgraded server is linked to nothing. A master that
is already linked reads its servers' counts at the next check and takes in their records at the next sync.
Two linked servers on different builds keep working together as long as they speak the same link protocol (see
"The link protocol"): an update of one server alone never refuses anything by itself. The builds before the link
protocol compared builds: such a server still refuses every call to a server on another build until it is updated
itself; an updated server reads it as protocol 1 and works with it at once. A rollback to such a build finds
nothing stored it does not read: the protocol states are stored only while two servers speak different protocols,
which no two builds do while the number is 1. A join from a master without the codes ticket is refused as
unreadable.
