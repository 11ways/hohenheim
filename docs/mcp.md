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
  code and name, a secret only as set or not set; an app's variables are read
  with `app_list_variables`. `history` tells what happened to one, and `list`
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
  button, so an assistant can never do more than its key's owner, and a tool
  the key's owner may not use is not listed.

Records are named by short codes, never by internal ids: `S14` is an address
(what visitors reach, at one or more hostnames such as `D5`), `AP33` an app, `SR2`
a server (a machine apps run on), `Z8` a domain (a DNS zone), `C12` a certificate,
`RL5` a deploy. A Hohenheim is one installation of this program; linked ones work
on each other's records by these codes. The connection's instructions name every kind's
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
(`app_deploy`, `app_roll_back`), answers at once with the code of its run
(`RUN12`). The `run_read` tool reads that run: its status, its steps and how it
ended. A run is read by whoever started it and by whoever may read its app,
nobody else; to anyone else its code names nothing.

Some panel actions have no tool yet, and say why on the operation itself: the
ones that open a shell or a screen in the browser, the ones that reveal a secret
(passwords, private keys, tokens), the ones whose input is a file's raw body
(putting a file into an app's volume: SFTP does that, below), the ones on records
that carry no code (single DNS records and bans), and the background work whose
run another customer could read (an address's rollback, putting a service online). The
restores have tools: `backup_restore` (an app's backup), `snapshot_restore` and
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
in_place=true app=AP26 path=/data/ledger.sql.gz` (or `address=S14`). It answers a run code: the run stores a fresh
dump of the database first (so it needs a backup target), brings the file into the dump staging area (inflating a gzip
there),
and loads it with the engine's own client, never through the server's memory. The dump is refused before anything
is written when it is larger than `database.max_dump_mb` or its staging disk has no room for it and the reserve kept
free, and when it creates or switches to a database of its own (`pg_dump --create`, `pg_dumpall`, `mysqldump
--databases`). Hohenheim hosts PostgreSQL, MySQL, Redis and MongoDB; a dump loads into a database of its own
engine. The Restore tab's upload runs the same operation.

## Bringing a game in

The order of calls an assistant makes for one game app with a database (codes are examples):

1. `template_set` / `read TP9`: the template the game is made from; `app_create_from_template template=TP9
   variables=[{key, value}]` makes the app (AP26), never started.
2. Over SFTP as `<email>.AP26`: upload the world as one archive, then `file_move code=AP26 archive=extract
   path=/data/world.tar.gz to=/data` and follow its run with `run_read`.
3. `database_set name=ledger engine=mysql` makes the database (DB12); `read DB12` until it is Running.
4. Over SFTP: upload `ledger.sql.gz` into the app's volume; `database_dump_restore code=DB12 in_place=true
   app=AP26 path=/data/ledger.sql.gz`, then `run_read` until it ends; `file_delete` the dump file.
5. `app_database_set app=AP26 database=DB12` attaches it; `app_deploy code=AP26` starts the game on its files.
6. A proxy: `proxy_backend_set` names the game app on its proxy, with its try order and fallbacks.

A secret goes in but never comes out: a template's secret answer and a database's password are taken and never
echoed. An app's plain variables are set and removed with tools, and `app_generate_secret` has the server make a
secret for a key that holds none; its value is never shown, and it never replaces an existing value.
