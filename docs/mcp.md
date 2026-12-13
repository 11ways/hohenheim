# Tools for assistants (MCP)

Hohenheim serves one MCP server for AI assistants at `/zn/mcp/hohenheim`, over
the Streamable HTTP transport, on the same address as the admin panel.

## Connecting

1. Sign in and open `/account/api-keys`.
2. Create a key with the **Hohenheim assistant** preset. The preset adds the
   scope `mcp:hohenheim`, which admits the key to the server, and lets the key
   follow your own access: it can do what you can do, and no more.
3. Point the assistant at `https://<your panel address>/zn/mcp/hohenheim`, with
   the key sent as `Authorization: Bearer <key>`.

A key without `mcp:hohenheim` is refused at the door, whatever else it holds.
The key is shown once; revoke it on the same page.

## What the tools are

- `read` reads any record in full by its code: every field and kind setting of
  the form the reader's own panel shows (an operator the admin form, a customer
  the /manage one), a setting at its default marked so, a related record by its
  code and name, a secret only as set or not set. Use `list kind=variable of=AP33`
  for an app's own variables. `history` tells what happened to one record, and `list`
  lists the records of one kind (`list` with `kind` `address`, `app`, `server`,
  `user`, ...), each by its code, a page at a time; most kinds take a search
  word, so a hostname or an app's name leads to its code in one call.
- Every other tool is one operation the panel already places (deploy an app,
  renew a certificate, switch an address off), named after the kind of record it
  acts on and what it does (`address_pause`, `certificate_renew`). Its description
  is the operation's own written description, the text the panel shows beside
  the same action, and its arguments are named and described in its schema.
  A template's questions (the variables an app made from it asks) are listed
  by `read` of the template. A choice that applies only beside another (a
  certificate order's DNS publisher, for a DNS challenge) still lists its values.
- Each call goes through the same gate, checks and history as the panel's
  button. A tool being listed does not grant access to a record. Use
  `describe code=AP33` to see which calls apply now.

Records are named by short codes, never by internal ids: `S14` is an address
(what visitors reach, at one or more hostnames such as `D5`), `AP33` an app, `SR2`
a server (a machine apps run on), `Z8` a domain (a DNS zone), `C12` a certificate,
`RL5` a release. A Hohenheim is one installation of this program. Only a
master administrator can act through a link, within the key's scopes. For
ordinary record calls, name records of one installation at a time (see
[linked servers](cluster.md#assistants)). The connection's instructions name every kind's
letters, and say once what the `version` argument of a changing tool does: the
version a read showed (`v8`), so a record changed since is refused instead of
overwritten.

Words renamed keep answering. A tool, a kind or an argument called by the name it
had before the board's words (FO137) still runs, and its answer says once, first,
what it is called now (`site_pause` is `address_pause`, `kind=host` is
`kind=server`, `dns_zone=` is `domain=`). One old name is refused instead:
`address_set`, because "address" now names a site; its refusal names
`hostname_set`, the tool that sets a site's hostnames.

Work that outlives a call, such as deploying an app or rolling it back
(`deploy code=AP33`, `roll_back code=AP33`), answers with the code of its run
(`RUN12`). The `run_read` tool reads that run: its status, its steps and how it
ended. Creating an app does not deploy it. A rollback needs a retained
release; `roll_back code=AP33 drop=true` discards that release instead.
Use `app_deploy_list code=AP33` for the app's deploy history.

Some panel actions have no tool yet, and say why on the operation itself: the
ones that open a shell or a screen in the browser, the ones that reveal a secret
(passwords, private keys, tokens), the ones whose input is a file's raw body
(putting a binary file into an app's volume: SFTP does that, below).
The restores have tools: `backup_restore` (an app's backup), `snapshot_restore` and
`database_dump_restore` (a stored dump, or a dump made elsewhere, below).

Files in bulk, binary ones and whole trees included, go over Hohenheim's own SFTP server
(Settings, Connect with SFTP): the login is `<email>.<code>` (`ada@example.com.AP26`, or
`.S14` for an address's own files), signed in with the account's SSH key (`ssh_key_set`) or an
API key as the password. It reaches what the Files tab reaches, a stopped or never-started
app included. A whole tree comes in as ONE archive: upload a .tar, .tar.gz or .zip over SFTP and unpack it where it
lies with `file_move archive=extract` (the Files tab's Extract here), which judges the whole archive before a byte is
written and lands every file owned as the app runs; `archive=pack` packs a folder into a new archive to take out.
A file of any size moves; a transfer is refused only when the server's spool disk would drop under its 2 GiB reserve.

A database dump made elsewhere comes in the same way: put the file (a `pg_dump` or `mysqldump` of ONE database,
plain or gzip) into an app's volume or an address's files over SFTP, then `database_dump_restore code=DB12
in_place=true app=AP26 path=/data/ledger.sql.gz` (or `address=S14`). It answers a run code.
The run stages and checks the file (inflating a gzip there), stores a fresh dump of
the database before replacing its contents (so it needs a backup target),
and loads it with the engine's own client, never through the server's memory. The dump is refused before anything
is written when it is larger than `database.max_dump_mb` or its staging disk has no room for it and the reserve kept
free, and when it creates or switches to a database of its own (`pg_dump --create`, `pg_dumpall`, `mysqldump
--databases`). Hohenheim hosts PostgreSQL, MySQL, Redis and MongoDB; a dump loads into a database of its own
engine. The Restore tab's upload runs the same operation.

## Bringing a game in

The order of calls an assistant makes for one game app with a database (codes are examples):

1. `template_set` / `read codes=["TP9"]`: the template the game is made from;
   `app_create_from_template template=TP9 name=ledger-game variables=[{key, value}]` makes the app (AP26), never started.
2. Over SFTP as `<email>.AP26`: upload the world as one archive, then `file_move code=AP26 archive=extract
   path=/data/world.tar.gz to=/data` and follow its run with `run_read`.
3. `database_set name=ledger engine=mysql` makes the database (DB12); `read codes=["DB12"]` until it is Running.
4. Over SFTP: upload `ledger.sql.gz` into the app's volume; `database_dump_restore code=DB12 in_place=true
   app=AP26 path=/data/ledger.sql.gz`, then `run_read` until it ends; `file_delete` the dump file.
5. `app_database_set app=AP26 database=DB12` attaches it; `deploy code=AP26` starts the game on its files.
6. A proxy: `proxy_backend_set` names the game app on its proxy, with its try order and fallbacks.

A secret goes in but never comes out: a template's secret answer and a database's password are taken and never
echoed. Use `variable_set owner=AP26` with `set=[{key,value}]` for plain values,
`secret=[{key,value}]` for secrets, `unset=["KEY"]` to remove a key or
`generate=["KEY"]` to make a secret without replacing an existing value.
Deploy again to apply changes. System-owned values are hidden too.

## Signed links

To create a signed path or replace its secret, sign in with a local account that manages the address on
the installation that holds it. A call through the master cannot receive a new secret.
Create the path with `protected_path_set address=S14 path=/beta signed_link=true`.
Once the path exists, you can also sign through the master with the required permissions:
`address_link_make protected_path=<code> path=/beta/file minutes=10`.
The answer includes a usable link, not the signing secret. Anyone with the link can
use it until it expires or its key stops working. A viewer cannot sign or rotate.
Use `protected_path_set code=<code> signed_link_secret=replace` alone to rotate;
the new secret waits for the requesting account on the Signed link tab. Use
`signed_link_secret=end_old` to invalidate links signed with the previous secret.

## Moving to another server

`app_move code=AP33 to=hohenheim hohenheim=<server>` moves an app to another Hohenheim of the cluster;
`app_move code=S14 to=hohenheim hohenheim=<server>` moves an address of its own (one serving no app) the same
way, with its names, certificates, redirects, protected paths and every file it serves, keeping its code. Both
answer the move's run code; follow it with `run code=RUN..`. Ask it on the master: a managed server's own tools
say to move it from the master. An address that serves an app moves with its app. A protected path lands guarded
by the access list of the same name on the other server; when that server has none, the move is refused first.
The signing secret of a signed link stays with the access list here: links signed here work there only when the
namesake list there holds the same secret.

## Trash and permanent deletion

`delete code=AP33` or `delete code=S14` moves the record to the trash.
Administrators use `app_restore code=AP33` or `address_restore code=S14` to recover it.
An app comes back stopped, without its former container, database attachments or
schedules. Deploy it and switch its addresses back on. Deleting with `with_data=true`
also destroys volume data; restoring the app cannot recover it. An address must
be able to reclaim its names and ports. On a live address, `address_restore`
restores a revision instead.

Only on a trashed record, `delete code=... permanent=true` removes it for good,
including an address's own files or an app's snapshots and folders. App backups
remain separate. Other deletes, including databases and backups, can be irreversible.
