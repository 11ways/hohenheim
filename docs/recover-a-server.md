# Recover a server after it, or its disk, was lost

For whoever is awake when it happens. Work from the top; every step says how to see that it worked. No file and no
database needs editing. No app or database whose data is missing starts on an empty folder: it stays stopped and is
named on the attention list of the dashboard until its data is back.

**Before it happens:** each server has a **recovery sheet**: in the panel under **Servers**, the page of that server,
**Recovery sheet**. It says where the server's backups are, with the key that opens that storage, the name of the newest
recovery archive, and the commands of step 1 with everything filled in. Save or print it and keep it outside that server;
the dashboard asks for it until somebody says that they keep it, and again when the storage or its key changes. Lost the
sheet and the server too? A master shows the sheet of a linked server, all but its key. The key is then with whoever made
that storage (the account of an S3 bucket, of an SFTP box), who can make a new one.

## 0. What is gone?

Look at the attention list. "The data of the apps on ... is not there" means that Hohenheim sees another disk than the
one the apps' folders were made on, or none.

| What happened | What you do | What starts |
|---|---|---|
| The disk is only disconnected, or did not mount after a restart | Nothing in the panel. Connect or mount it again. | The apps that waited, by themselves, within a minute or two. |
| You put the data on another disk yourself | On the server's page, **The data is on this disk** | The apps whose folders are on it, right away. |
| A disk with apps' data is broken and replaced, Hohenheim still runs | Steps 2 to 6 | No app or database that had data on the old disk, until you restore it. |
| The whole server is gone, or is reinstalled | Steps 1 to 6 | The same, and only after step 1. |
| The server is gone, and you need one app or one database now | Step 7 alone | Nothing. You get its files in a folder. |

Not sure? Then press nothing and look for the old disk first. A wrong press loses no data: with the old disk back,
press **The data is on this disk**.

## 1. Get Hohenheim itself running

Skip this step when Hohenheim still runs and only a disk with apps' data was replaced. Every command is typed as root on
the new machine. In CAPITALS is what stands on the recovery sheet; the sheet has the same commands with it filled in.

### 1a. Be sure that the old server is off, and stays off

**The Hohenheim you put back is the lost server from its first start, not a copy to look at.** It:

- reports to its master and takes its orders, and drives the other servers it manages;
- sends its alerts and its mail;
- asks for certificates, answers for its domains, and points its dynamic names at the new machine;
- runs its schedules, its backups and its deploys;
- writes to the same backup storages, and cleans up there what is past its days or its number.

Two that do so at once harm each other. So the old machine must be off for good: take out its disk or its network cable
if it could start by itself, or delete the virtual machine. Only want to look at one app or database? Then put no
Hohenheim back; step 7 needs none.

Its apps do no harm by themselves: they stay stopped until their data is back.

### 1b. Install Hohenheim

A machine with Debian 13, with the same mount points as before where you can. Put `hohenheim-server.jar` on it, of the
version the old server ran or newer (the sheet says which), and beside it:

    apt-get install -y unzip btrfs-progs
    lsblk
    mkfs.btrfs /dev/DISK
    mkdir -p VOLUME-ROOT
    echo "UUID=$(blkid -s UUID -o value /dev/DISK) VOLUME-ROOT btrfs defaults,nofail 0 0" >> /etc/fstab
    mount VOLUME-ROOT
    unzip -p hohenheim-server.jar hohenheim-host/install-host.sh > install-host.sh
    bash install-host.sh --jar hohenheim-server.jar --roles ROLES --volume-root VOLUME-ROOT

The apps' folders need a disk of their own. `lsblk` names the disks: `DISK` is an empty one, and `mkfs.btrfs` erases it.
`VOLUME-ROOT` is where the folders were, `/opt/hohenheim/data/volumes` unless the sheet says another. No disk to spare?
Leave out the lines from `lsblk` to `mount`, and add `--volume-root-size 100` to the last line: a file of 100 GB on the
machine's own disk holds them then. Without either, the apps get no folders at all, and nothing can be restored.

Each further storage area the old server had needs its `--area`, and workspaces, system containers and virtual machines
need `--incus-pool`; `bash install-host.sh --help` says how. `deploy-native.md` is the long form of this.

### 1c. Fetch the newest recovery archive

It is a file `control-plane/control-plane-<day>-<time>.zrec` in the server's storage; the time is UTC. The sheet names the
newest of when it was made, and the first command of each kind lists them all: take the last name. A new one is made each
night after the last backup of that night.

**An S3 bucket.** `rclone` reads it. Its settings go in a file, so the key is on no command line; the third line asks
it, and shows nothing while you paste it:

    apt-get install -y rclone
    umask 077
    read -rsp 'Secret key: ' KEY
    cat > /root/recovery.conf <<END
    [storage]
    type = s3
    provider = Other
    endpoint = ADDRESS
    region = REGION
    force_path_style = true
    access_key_id = ACCESS-KEY
    secret_access_key = $KEY
    END
    rclone --config /root/recovery.conf lsf storage:BUCKET/FOLDER/control-plane/
    rclone --config /root/recovery.conf copyto storage:BUCKET/FOLDER/control-plane/NAME.zrec /opt/hohenheim/tmp/recovery.zrec
    rm /root/recovery.conf

`force_path_style` is `false` where the storage's own page has **Bucket name in the path** off. Without a folder on the
sheet, leave `/FOLDER` out.

**An SFTP server.** First see the server's own keys: one of them must be the host key on the sheet. Then answer `yes` when
`sftp` asks; it may ask about another one of the list.

    ssh-keyscan -p PORT HOST 2>/dev/null | ssh-keygen -lf -

With a password:

    echo 'ls -1 FOLDER/control-plane/' | sftp -P PORT USER@HOST
    echo 'get FOLDER/control-plane/NAME.zrec /opt/hohenheim/tmp/recovery.zrec' | sftp -P PORT USER@HOST

With a private key, write it to a file first and name it with `-i`:

    umask 077
    cat > /root/recovery.key
    (paste the key, then Ctrl+D on an empty line)
    echo 'ls -1 FOLDER/control-plane/' | sftp -i /root/recovery.key -P PORT USER@HOST
    echo 'get FOLDER/control-plane/NAME.zrec /opt/hohenheim/tmp/recovery.zrec' | sftp -i /root/recovery.key -P PORT USER@HOST
    rm /root/recovery.key

Without a folder on the sheet, leave `FOLDER/` out; one with a space in its name goes between double quotes, with the
rest of its path. Never use `sftp -b`: it answers no question.

**A Borg repository.** The archive is one of its archives. The new machine signs in with a key of its own, so the line
that the third command shows must first be added on the repository's server, beside the one Hohenheim had:

    apt-get install -y borgbackup
    ssh-keygen -q -t ed25519 -N '' -f /root/.ssh/id_ed25519
    cat /root/.ssh/id_ed25519.pub
    borg list --short --glob-archives 'hohenheim-*-recovery-*' ADDRESS
    borg extract --stdout ADDRESS::NAME > /opt/hohenheim/tmp/recovery.zrec

Borg asks the passphrase on the sheet. It must be Borg 1.4, which Debian 13 has. A repository in keyfile mode also needs
its key: save the one on the sheet in a file and `export BORG_KEY_FILE=/root/repository.key` first.

**A folder on the old server.** Then the backups were on the machine that is gone. When its disk still works, put that
disk in the new machine, mounted at the same path:

    ls FOLDER/control-plane/
    cp FOLDER/control-plane/NAME.zrec /opt/hohenheim/tmp/recovery.zrec

When the disk is gone too, there is nothing to bring back. Choose a storage elsewhere before that day.

**Whichever it was**, give the file to the user `hohenheim`, who runs every command below:

    chown hohenheim: /opt/hohenheim/tmp/recovery.zrec

### 1d. Put it back, and start

    systemctl stop hohenheim
    hohenheim-offline --restore-control-plane /opt/hohenheim/tmp/recovery.zrec
    rm /opt/hohenheim/tmp/recovery.zrec
    systemctl start hohenheim

`hohenheim-offline` runs as the user `hohenheim`, who cannot open a file in `/root`; that is why the archive lies where it
does. Need step 7 too? Then do it before the `rm`.
It asks whether the old server is off for good, and puts nothing back until you type `yes`. Where nobody can answer it,
`--old-server-is-off` says the same. It does not ask on the server whose own archive it is.

The database, the keys and the settings of the old server are back then. What its own install wrote of the new machine
stays: the panel's port, its folders, its roles. What stood in `settings/local.dry` before is beside it in
`local.dry.before-restore`. An archive made by a version of before 2027-01-02 holds no settings; the command says so, and
they are set again in the panel under **Settings**, first of all how many backups are kept: with a lower number than
before, the first night removes the older ones.

A sealed archive asks for its passphrase. It is with whoever set it, outside every server: Hohenheim shows it to nobody
and it is not in the archive. Without it a sealed archive opens nowhere. An installation that keeps a linked server to
chosen people makes sealed archives only.

On a server that still has its storages, `hohenheim-offline --list-control-plane-backups` lists the archives, and the
restore takes one of those names too. On a new machine that command finds nothing: it knows no storage yet.

Then sign in to the panel as before. Its address still leads to the old server: point it to the new machine where its
domain is managed, or open the panel over SSH until then, with `ssh -L 3000:127.0.0.1:3000 root@NEW-MACHINE` and
`http://localhost:3000`. It worked when the panel shows your apps. They are stopped; that is right.

**Did this server have a master?** Then look at **Servers**: the master must answer. It gives a server the numbers of
everything new, and a server that was put back uses none of its former ones again, so without its master no database and
no app can be restored ("No numbers are left"). When the master is gone for good, press **Remove** on it there first. On
the master, the page of this server says that it was restored to an earlier state; press **Go on with what ... has now**
once its apps are back.

### 1e. Let it look through its storages

The archive may be older than the newest backups. So at its first start the restored Hohenheim looks through each of its
storages and adds every backup of an app, a database or a static site that it has no record of, once it was opened with a
key it holds. The attention list says so until it is done, and until then it deletes no backup and makes no new archive.
A file it cannot open is named on the page of its storage and left where it is.

The same look can be asked at any time: **Find unknown backups** on a storage in the list of storages, or the tool
`backup_target_look`.

## 2. Say that the disk is new

1. Open the server from the attention list. If nothing is listed yet, press **Start** on one app that kept data there:
   it is refused, and the server is listed.
2. On the server's page, press **This disk is new and empty** and confirm. An assistant does the same with
   `server_area_set` and `new_storage=true`. Do this for each storage area that was on the old disk.

It worked when the answer says how many apps had data on the old disk. Each of them is on the attention list now, with
the code of its newest backup.

If the place belonged to a pool of disks, make or open the pool first; until then the press is refused and says so.

## 3. Databases first

For each database on the server, open its backups and choose **Restore to a new database** on the newest one. The first
one makes a new database server of the same kind and version, and the others go on it too. The old database server and
its databases stay stopped; leave them until everything works again.

Hohenheim makes the extensions a dump needs (such as `vector`) itself before it loads it. Only who loads a dump by hand
has to (step 7).

## 4. Then the apps

For each app on the attention list:

1. Open the app, then **Backups**, and choose **Restore into a new app** on the backup it names.
2. If the app used a database, the new app waits, and its page names that database. Attach the one you restored in
   step 3.
3. Deploy the new app, look at it, then give it the address of the old one.

What is restored is what the backup's page lists under **Contents**: the program, its folders, and the folders whose
files never change, if it has any.

An app that says that no backup is known had none in any storage this Hohenheim knows. Press **Find unknown
backups** on its storage before you give it up, and read on that storage's page whether a file could not be opened.

## 5. Shared folders

A shared folder that several apps use is not part of any app's backup. An app that waits for one says "waits for a
shared folder".

1. Open the shared folder and press **Make this folder again**. It is empty and starts nothing.
2. Copy its files back from where you keep a copy of them.
3. Start the apps that use it.

## 6. When everything runs

- The attention list names none of the old apps any more once they are deleted. Delete an old app only after the new
  one was looked at; its backups stay.
- Check that each new app and database has a backup schedule and storage, and make one backup now.

## 7. One app or one database, without a Hohenheim

Needed: steps 1b and 1c, on any machine, a laptop included (then `java -jar hohenheim-server.jar` stands in the place of
`hohenheim-offline`, and the paths are your own). It needs no disk for the apps' folders: in 1b, leave out the lines from
`lsblk` to `mount`, and `--volume-root` with its folder. The old server may still run: nothing is put back, and nothing in
the storage is changed.

When the storage is at a private address (10.x, 192.168.x, a VPN), a machine without the old server's settings may not
reach it until this is said, in the folder the command runs in:

    echo '{"storage":{"allow_private_networks":true}}' > /opt/hohenheim/settings/host-network.dry

See what there is, in every storage the archive knows:

    hohenheim-offline --list-storage-backups --recovery-archive=/opt/hohenheim/tmp/recovery.zrec

Then unpack one of them, NAME being the line under it:

    hohenheim-offline --unpack-backup=NAME --recovery-archive=/opt/hohenheim/tmp/recovery.zrec --into=/opt/hohenheim/tmp/unpacked

- More than one storage? Name it with `--storage=STORAGE`.
- A sealed archive asks its passphrase, or reads it from a file with `--passphrase-file=FILE`. Never type it in the
  command itself.
- `--as-tars` leaves the folders packed, with the owners and rights of their files as they were.
- A Borg repository is listed the same way, but unpacked by Borg itself: the command writes a sheet with its commands.

An app gives `settings.json` (its settings and variables, secrets included), its program, and its folders. A database gives
its dump. **A PostgreSQL dump loads only where its extensions are there already**, and only the administrator of that
server may make them: a dump of a database with `vector` otherwise stops at `type "public.vector" does not exist`. The
command prints each line to type for the kind of database it is; for PostgreSQL, as the user `postgres`:

    createdb NAME
    psql -d NAME -c 'CREATE EXTENSION IF NOT EXISTS vector'
    psql -v ON_ERROR_STOP=1 -d NAME -f THE-DUMP

The server must be of the dump's version or newer, and must have that extension (the image `pgvector/pgvector` has it).
For an app that signs in as a user of its own, make that role first and give it the database (`createuser NAME`,
`createdb -O NAME NAME`), and load the third line as that role.

What was unpacked is readable: delete it when you are done.
