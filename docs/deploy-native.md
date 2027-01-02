# Native single-host deployment (the shape that ships)

Hohenheim's primary deployment shape is running ON the host it manages: one
machine, Incus over the local unix socket, Docker over the local socket,
nftables written locally through the privileged helper's `nft-apply` verb. The
remote (ssh/https) lane is a
DIFFERENT deployment shape and is documented by the live tests
(`LiveIncusHost`, `LiveRemoteHost`).

THE INSTALLER IS THE PROCEDURE. `tools/install-host.sh` performs every step of
a fresh Debian install; the manual spellings below survive only where the
script has no equivalent (a non-Debian host, registrar glue, the provider's
firewall panel). Anything the script does and this document also describes by
hand is a bug in one of the two -- fix the script.

## Artifact

The distribution is the fat server jar the standard build already produces:

    zenit-dev build            # in the hohenheim repo
    build/libs/hohenheim-0.1.0-SNAPSHOT-server.jar

The jar carries migrations, templates, all module CSS, the settings defaults and
the TeaVM client bundle with its source map (`public/cms.js`, `public/cms.js.map`):
one jar is the whole deployable. A server whose jar lacks them refuses to boot. A
file in `<workdir>/public/` never beats the jar's copy of the same path (the boot
log names each one it ignored); it only adds what the jar does not carry.

## The installer

    tools/install-host.sh --jar <path to hohenheim-server.jar> \
        --roles proxy,dns,firewall \
        --main-url https://panel.example.com \
        --admin-email hostmaster@example.com \
        [--with-docker] [--volume-root <dir> | --volume-root-size 8 [--volume-root <dir>]] \
        [--sftp] [--swap 2G] [--panel-port 3000] [--panel-bind 127.0.0.1] [--prefix /opt/hohenheim] \
        [--btrfs-compress zstd:1]

On a machine without a source checkout the installer comes out of the jar. A fresh Debian has no Java yet (the
installer itself installs it), so read it out of the jar as the zip it is rather than with
`java -jar <jar> --host-installer`:

    apt-get install -y unzip
    unzip -p hohenheim-server.jar hohenheim-host/install-host.sh > install-host.sh
    bash install-host.sh --jar hohenheim-server.jar --roles ... --volume-root /srv/hohenheim-volumes

The volume root, where every app folder lives, is for production a btrfs (or ZFS) filesystem on its own partition or
disk, made and mounted there BEFORE the installer runs (`mkfs.btrfs /dev/<partition>`, an fstab line,
`mount <dir>`), then passed as `--volume-root <dir>`; a `--volume-root` with no btrfs or ZFS mounted there is refused
before anything changes. `--volume-root-size <GB>` makes a btrfs loop FILE of that size on the host's own disk instead,
and says so: for trying Hohenheim out. On btrfs the installer switches the root's size accounting on (`btrfs quota
enable`), without which a size limit cannot be judged against what a folder holds; the server's page says when it is
off. `--sftp` switches SFTP for app files on in a freshly seeded `local.dry`; it is host-only power and off otherwise.

### The server's LAN on a bridge (`--lan-bridge`) and Incus's images volume (`--incus-images-volume`)

A guest "on the local network" (`network_mode` local_network) joins the Incus server's `lan_parent`. On a bridge it is
`bridged`: the guest and the server reach each other, the Proxmox `vmbr0` shape that the proxy, a VPN routing peer
and any guest-to-host traffic need. On the physical NIC it is `macvlan`, where the server cannot reach its own guests.
The running server never makes or edits a host bridge (moving its own address from afar can cut it off), so the
installer does it, on the machine, at install time:

    bash install-host.sh ... --lan-bridge enp5s0            # a bridge hhlan0 holding enp5s0
    bash install-host.sh ... --lan-bridge vmbr0=enp5s0      # a bridge name of your own

It changes Debian's ifupdown configuration only: `/etc/network/interfaces` and every file it `source`s that names the
NIC.

- Every `iface <nic>` header becomes the bridge's and keeps all its options as written (addresses, gateway, routes,
  `dns-*`; IPv4 and IPv6, static or DHCP); only the header is renamed, never a command in an `up` line. The NIC leaves
  its `auto` and `allow-hotplug` lines in every file, and the bridge is `auto`. The bridge's `pre-up` lines make it
  with iproute2 (no bridge-utils) carrying the NIC's own MAC address, so the router's ARP cache and a DHCP
  reservation keep working and a guest's port can never change the server's MAC. `--dry-run` prints the change to
  each file as a unified diff and changes nothing.
- Refused in words before anything changes: a NIC NetworkManager or systemd-networkd configures (a cloud image's
  netplan included), a NIC that is a bridge or a bridge's port already, a bridge name in use, a file naming the
  bridge while no such bridge is up (a run stopped halfway), any stanza that depends on the NIC (a VLAN, a bond, a
  mapping) or an option or command naming it (write `$IFACE` in a command instead), and `dns-*` options on a machine
  without resolvconf (they would apply nothing; install resolvconf, or remove the lines when `/etc/resolv.conf` holds
  the name servers). The resolver must answer for `--lan-bridge-dns-name` (default: the host of the first apt source)
  before anything changes.
- Each file as it was is kept in `/etc/network/hohenheim-lan-bridge/` (`_etc_network_interfaces.before`). The run
  arms `hohenheim-lan-bridge-revert.timer` (120 s) and starts `hohenheim-lan-bridge-switch.service` (at most 75 s),
  which takes the NIC down, writes the new files, brings the bridge up and CONFIRMS by itself: the bridge holds the
  NIC and every global address it held (IPv4, and IPv6 but for temporary ones), each default gateway's neighbour
  entry resolves through it (ARP, NDP; a ping only wakes that, ICMP is not needed), and the system resolver answers.
  Only then does it stop the timer, verify the timer is gone and drop the `armed` mark. The unit, not the run, does
  all this, so a dropped SSH session changes nothing about the outcome.
- Unconfirmed, the switch starts the revert at once (the timer is the fallback): it puts every file back, takes the
  bridge down and brings the NIC up again, and only then says `reverted`; otherwise `revert failed` with the reason,
  and the `armed` mark stays. The switch and the revert hold one lock and never run at once. A restart inside the
  window puts the files back at boot, before networking starts (`hohenheim-lan-bridge-revert-at-boot.service`).
  `/etc/network/hohenheim-lan-bridge/log` keeps every outcome.
- A re-run with the bridge up, holding the NIC, defined in a file and no revert armed changes nothing. A re-run that
  finds a revert armed confirms the bridge (and disarms) or ends non-zero saying the revert is pending and when.
- `incus-docker-forward.sh` (below) is installed from the jar with the bridge named in
  `/etc/default/incus-docker-forward`: with Docker's FORWARD policy DROP and br_netfilter loaded, a guest on the
  bridge and the LAN otherwise cannot reach each other.
- With `--incus-pool`, `--check-local-incus --lan-parent <bridge>` admits the bridge by Hohenheim's own rule
  (`IncusLanParent`: unmanaged, a bridge, up, so `bridged`), and the next steps' `server_set` names
  `lan_parent=<bridge>` for the Incus server row.

To undo it by hand: `ifdown <bridge>`, copy the `.before` files back, `ifup <nic>` (or `bash
/etc/network/hohenheim-lan-bridge/lan-bridge.sh revert` while a revert is armed). Name the bridge, never its port, as
the `lan_parent`: Hohenheim refuses a bridge's port, naming its bridge.

`--incus-images-volume [<pool>=]<GB>` (with `--incus-pool`; the pool defaults to the first) makes the custom volumes
`hohenheim-images` and `hohenheim-backups` on that pool, each limited to `<GB>` gigabytes, and points Incus's
`storage.images_volume` and `storage.backups_volume` at them. Without it Incus keeps every image it imports or
publishes and every backup it writes or receives (an exported guest, a guest imported from a file) under
`/var/lib/incus` on the root filesystem, where one large import fills the root disk. Where that filesystem also holds
Hohenheim's own database, an import is admitted with a warning: the file's staging writes hold back every database
write while it streams, and with them every page and assistant call; an images volume on another filesystem avoids
that. A volume setting Incus already
has is kept whatever it names (Incus moves the files when it changes); every run reads both settings back.
On a server installed without it, `server_set` does the same through the daemon's API:
`incus_images_volume=<pool>:<GB>` (and `incus_backups_volume`) makes or resizes the volume of the same name and size
rule and points Incus at it. It is refused, before any other setting of the same call is written, while the daemon
runs a task or an import, a create from an image or a backup holds the server's stores, while the backups store keeps
any backup, for a volume smaller than what the store holds plus 2 GB or larger than its pool can grow it, and while
the store's folder is left half-moved: a move into a volume too small fails half-way and leaves the store a link into
the volume with its files in `images.temp`, which root repairs by removing the link and renaming the folder back. An
empty value gives the store back to `/var/lib/incus` where it and the reserve fit, and removes the volume once it
reads empty. An import is judged against that store: twice the file (its measured peak) plus 2 GB must be free
there, 8 GB where the store's filesystem holds Hohenheim's own database, and a store on the filesystem of the
import's pool counts the file against that pool too. An export is judged the same way against the backups store.

### Names on the server's local network

Every server with a `lan_parent` has a local network (`local_networks`, code LN): the first row of its Networks card.
Its range, the server's own address on it and the default gateway are read from the server's kernel
(`/proc/net/route` and `ip -4 -o addr show`): while names are off only when its page opens on a read older than an
hour or the "Answer names here" dialog opens, so an idle network runs no command, writes nothing and logs nothing;
while names are on every minute (`keep_local_networks`), the row written only when a fact changed. A failed read or
bind is logged once when it starts failing and once when it recovers, retried with a backoff of up to an hour, and
said on the page. "Answer names here" is off on every network until an operator switches it on, and a deploy
switches nothing on; it is refused while a network of one's own is labelled `local`.
Switched on (only for the machine Hohenheim itself runs on), Hohenheim answers on the network's server address,
port `hohenheim.dns.port`, UDP and TCP, to senders inside the range alone; every other sender gets no answer at all.
It answers the sites this server's proxy serves (exact and wildcard names; regex ones are not names) with the
server's address, every app on the network as `<app>.local.<ending>` (also written into the private zone), and the
names added by hand; every other name is asked at the name servers given, in order, cached, and never a name under
the private ending or a zone transfer. A name server that is one of the server's own addresses is refused: asking
it would loop; and a question from one of the network's own name servers is never passed on, so two servers naming
each other cannot pass a name between them for ever. A name that does not exist is cached as long as its SOA allows,
at most five minutes; at most 64 forwards wait on name servers at once, a question past that answers SERVFAIL. Point the machines at it in the router's DHCP; while Hohenheim restarts no name is answered for some
seconds, so give them the router as their second name server. Until the host firewall exists the sender check is
the only gate: nftables is not changed for it.

### Supported disk layouts

In production the volume root is its own mounted btrfs (or ZFS) filesystem or subvolume; its parents (`<prefix>`,
`<prefix>/data`) then exist before the installer runs, root-owned, and the installer gives each to the service user
(itself only, said in the log) and leaves the volume root root-owned `0755`.

1. **A separate filesystem at the volume root**: a partition or disk made btrfs (or a ZFS dataset) and mounted at
   `/opt/hohenheim/data/volumes` by fstab; everything else stays on the system disk.
2. **One btrfs for the whole machine, in subvolumes**: `/` (`@`), `/var/lib/docker` (`@docker`, and
   `/var/lib/containerd` as `@containerd`), optionally `/opt/hohenheim` (`@hohenheim`), and the volume root as its own
   subvolume mounted at `/opt/hohenheim/data/volumes` (`@volumes`), each an fstab line with `subvol=`.

A snapshot of a parent subvolume does NOT contain the app folders: btrfs snapshots are not recursive, and every app
folder, folder snapshot and database folder is its own nested subvolume, so a snapshot of `@volumes` holds empty
directories where they were (R15, 2026-12-02). App data is restored through Hohenheim's own backups and folder
snapshots, never by putting a parent subvolume's snapshot back.

### Copies of an app's folders from before its releases

Before a release Hohenheim copies the app's kept folders on its server, as a way back. These settings
(`hohenheim.releases.*`, on `/admin/settings?section=releases`) keep the copies from filling a drive:

| Setting | Default | Meaning |
|---|---|---|
| `copies_days` | 7 | a copy is deleted after this many days at most |
| `copies_kept` | 5 | an app keeps at most this many; the older ones are deleted |
| `copies_room_percent` | 10 | the share of their storage area an app's older copies may hold together; 0 leaves the size out |

- **Sooner than that.** Once an app's older copies hold that share, or their area is 85% full, those go whose folders
  are all in a complete backup that began after them and was read back. The newest copy stays, and so does the copy the last
  release that served needs. Without such a backup, or while a restore of the app is recorded, nothing goes early.
- **After a folder split that was kept**, every copy that still holds the old folder goes, the newest too, once a backup
  that began after it was kept holds the new volume and the copy's other folders, and was read back.
- **Read back** means: an archive a backup target hashed again after it was written, or for Borg a full check of the
  storage (`--verify-data`, monthly) that began after the backup and found nothing wrong.
- **When.** The daily cleaning (04:40) counts and deletes; a backup that completes deletes what it then holds.
- **What they hold** is measured on btrfs alone. Copies share data, so what each holds by itself says too little: helper
  90 (`volume-copies-apart`) compares each copy with every later one. It counts bytes of files, so a compressing area
  holds less. A server with an older helper, ZFS or XFS says "at least" or "not known", and then the 85% alone decides.

A roll back starts the release before and leaves the data as it is. When the copy from before that release is gone, its
question and its answer say so and name the backup of that date.

### A folder whose files never change

For photos or uploads an app only adds to, a volume can be marked `write_once`: a backup then sends its new files alone,
and no release copy or snapshot holds it. One alert a night tells of a file that changed or went after all; the backups
before it still hold that file. What is an exception is said beside it, on the volume's form, by `volume_set`,
`template_volume_set` and `volume_split`:

| Setting | For | What a backup does |
|---|---|---|
| `left_out` | folders with nothing to keep (`tmp`) | holds the folder, nothing in it; a restore brings it back empty |
| `changing` | folders whose files do change (`derived`) | holds them as they are, tells of no difference |
| `app_deletes` | an app that never rewrites a file but deletes those it no longer needs | counts the files that are gone on its own line, alerts nobody |

Every app that keeps its uploads in Zenit's content store wants `app_deletes`: it deletes what nobody refers to any more, and
puts a packed form in the place of a file. Two things still alert there:

- **A file that changed**, which such an app never does.
- **Very many gone at once**: a quarter of the folder's files or more (ten at least), or all of them, after as many are
  taken off as came new since. So a night in which the store packs everything is quiet, as each file has one in its place;
  a lost drive, an empty mount or an app that deletes wildly is not. Files are counted, never bytes: a few large films
  gone from among thousands of small files are on the backup's line alone.

Off unless somebody says so: a volume that stands goes on alerting of every file that went.

Debian 12/13 first (Debian 13 trixie is what it is proven on); it runs as root,
takes no input (`DEBIAN_FRONTEND=noninteractive` throughout) and is
re-runnable: every step checks its own precondition, prints `skip:` when it is
already satisfied and mutates nothing. A second run on a finished host restarts
nothing. `--dry-run` prints the plan and executes nothing;
`tools/install-host.test.sh` drives that mode and asserts the plan, so a
regression is catchable without a VM.

What each step does, in order:

1. **Host preflight** -- reads `/etc/os-release`, warns on a non-Debian host,
   and decides once which packages the package steps will install. On a Debian
   release past its long-term support (older than 12; Debian 11 bullseye is
   archived, its security pool answers 404 for the packages its indexes still
   name) it REFUSES before changing anything when it would have to install a
   package, naming them; a host that already has every package runs on with a
   warning. It never repoints apt at archive.debian.org for you.
2. **Base packages** -- `curl gnupg sqlite3 unzip nftables sudo dnsutils zstd smartmontools git openssh-client
   iputils-ping openssl systemd e2fsprogs kmod pciutils acl iproute2 perl-base` plus `ca-certificates`, decided per COMMAND
   (`dig`, not the transitional `dnsutils` package name, which would reinstall on every run). An XFS `--area` without
   `xfs_quota` gets
   `xfsprogs` in the same step, and a server given `--pool-drive` or `--pool-controller` gets a disk pool's tools
   (`mdadm gdisk lvm2 btrfs-progs udev`) while one of them is missing.
   With `--lan-bridge`, the NIC's configuration then moves onto the bridge under the revert timer (see "The server's
   LAN on a bridge" above), before anything else is installed.
3. **Java 25** -- the build targets Java 25. An existing java >= 25 is used as
   is (Debian 13 ships openjdk 25, so trixie needs nothing); otherwise
   `temurin-25-jre` comes from Adoptium's apt repo (the repo's own codename when
   it publishes one, else `bookworm`).
4. **Docker CE** -- only with `--with-docker`, or implied by the
   `instances`/`databases`/`stacks` roles; Docker's own apt repo, same codename
   fallback.
5. **Service user** -- system user `hohenheim`, home `/opt/hohenheim`, nologin;
   added to `docker` when Docker is installed, and to `systemd-journal` for the
   firewall role (the SSH brute-force watcher tails sshd's journal; the unit
   also declares `SupplementaryGroups=systemd-journal` so the membership
   survives a service-user re-creation).
6. **Layout** -- the directories the install owns: the prefix `0711`, `data/ public/ logs/ tmp/` and
   `/var/log/hohenheim` `0750`, `settings/` `0700`, all the service user's. A directory found there already (a mounted
   filesystem's root, the parent of a mounted volume root) ends the same: the log says what it was and what it is
   made, and only the directory itself is re-owned. One holding files of another owner (an earlier install's data)
   is refused at the host preflight, naming each, before anything changes.
7. **Sudoers and the privileged helper** -- for the proxy/firewall roles, the
   instances role, `--volume-root-size` or the firewall role: the helper
   `/usr/local/libexec/hohenheim/hohenheim-helper` (root:root 0755) and
   `/etc/sudoers.d/hohenheim-helper`, which grants that ONE file. nft runs
   through its `nft-apply` (ruleset on stdin, confined to `inet hohenheim_*`
   tables) and `nft-list` verbs; there is no bare `nft` grant. The pre-helper `/etc/sudoers.d/hohenheim-volumes` and
   `/etc/sudoers.d/hohenheim-nft` grants are REMOVED on every run, once the
   helper is in place (deploy the jar first: a controller whose installed
   helper lacks a verb falls back to the legacy grant for that verb). Every
   grant is validated with `visudo -cf` in a dot-named temp
   file (sudo ignores it) and only renamed into place, 0440, once it parsed, so
   a bad grant can never break sudo on the host. Every other file the script
   writes is also staged beside its target and renamed in with its final mode,
   so none is ever briefly readable under root's umask.
8. **Volume root** -- with `--volume-root-size <GB>`: `btrfs-progs`, a loop file
   `<prefix>/volumes.btrfs`, `mkfs.btrfs`, an `loop,defaults,nofail` fstab entry
   and the mount at `<prefix>/data/volumes` (or `--volume-root <dir>`, which must
   equal `storage.volume_root` when that is set: the helper refuses any volume
   path outside the root it was installed with). The volume root is root-owned
   `0755`, re-asserted on every run: every directory below it is created and
   handed out by the helper, and a root the service user owned would let it swap
   an entry between the helper's check and its act.
   The loop file is read and written with direct I/O: through the page cache, that
   cache counts as the memory of the app that writes, and the kernel stops apps for
   it. The helper's `loop-direct` switches it here; the kernel forgets it at every
   unmount, so Hohenheim asks again within a minute of finding such a root cached
   (after its own start, a restart of the machine, a remount), on every server
   whose helper is 76 or newer. A server that refused is asked again after an
   hour; one whose helper gave no answer too, or at Hohenheim's next start. Nothing
   is said while it works. Where the disk refuses direct I/O, this script's closing
   words, the server's page and the attention list say so.
   A drop-in beside the unit, `hohenheim.service.d/hohenheim-volume-root.conf`
   (every deploy writes it too), starts Hohenheim after the mount of the volume
   root. It is an order (`After=`), never a requirement: with a mount that fails
   the panel still comes up. An app whose folders lie there waits until the file
   system they were made on is back; after moving the data to another disk, press
   **The data is on this disk** on the server's page (`server_area_set accept_data=true`).
   After a replaced disk or a reinstalled server, press **This disk is new and empty**
   (`new_storage=true`) and follow `recover-a-server.md`. Keep each server's recovery sheet (its page in the
   panel) outside it: it holds the address and the key of its backups.
8b. **btrfs compression** -- with `--btrfs-compress <algo[:level]>` (`zstd:1` to `zstd:15`, `lzo`, `zlib:1` to
   `zlib:9`; `zstd` and `zlib` alone are level 3; anything else is refused before anything changes): every btrfs
   filesystem holding the volume root, a btrfs `--area` or an `--incus-pool` place gets `compress=<algo[:level]>` on
   EVERY `/etc/fstab` line that mounts it (found by the filesystem's UUID), an existing `compress=`,
   `compress-force=` or bare `compress` replaced and nothing else on the line changed, then a `systemctl
   daemon-reload` and `mount -o remount,compress=...` of one of its mounts, read back from `/proc/mounts`. Every line,
   because compression is a setting of the whole filesystem: the kernel takes it from the filesystem's first mount at
   boot, so a subvolume line without it mounted first would leave the volume root uncompressed after a restart (on
   the one-btrfs layout above that includes `/`'s line). A re-run with the same value changes nothing; another value
   replaces it. Compression applies to what is written from now on: what the filesystem holds stays as written, and
   the installer never runs `btrfs filesystem defragment` (which would rewrite it, and unshare every snapshot's
   blocks). A filesystem no fstab line mounts, or a remount `/proc/mounts` does not confirm, is said and ends the run
   non-zero. A server's read shows each mounted btrfs filesystem's compression as its minute reading last saw it.
9. **Settings** -- seeds `settings/local.dry` (0600, secrets): Hohenheim's role
   and security declaration under `hohenheim`, and `network.main_url` from
   `--main-url`, the base of every link that leaves the site (mails, inbox
   links, the dyndns update URL). Every group is read from `local.dry` (or
   `ZENIT__<GROUP>__*`); a `settings/auth.dry`, `settings/comms.dry` or
   `settings/hohenheim.dry` from an older install is moved under its group
   (`auth`, `comms`, `hohenheim`) in `local.dry` on the first boot (kept as
   `<name>.bak-<timestamp>`), with `AUTH__*`, `COMMS__*` and `HOHENHEIM__*`
   refused. An
   existing file is NEVER rewritten:
   the panel's settings editor persists into these same files. That idempotence
   cuts both ways -- a host installed BEFORE a seeded default changed keeps the
   old value, and the only fix is editing its settings file by hand (which is
   what robbedoes and kuifje each needed for `bind_address`).
   `network.bind_address` is seeded `127.0.0.1`: the panel is published through
   the proxy as a site whose upstream is `127.0.0.1:3000`, so the admin listener
   never needs to answer the internet, and the proxy's own `0.0.0.0:80`/`:443`
   listener is a separate Undertow instance that loopback binding does not
   touch. `--panel-bind <addr>` is the escape hatch for the rare host that wants
   otherwise; anything but loopback prints a warning, because it puts a login
   page on a raw port.
   The control-plane database is named the framework's way on a FRESH install
   (neither settings file exists yet): zenit's `database.url =
   jdbc:sqlite:<prefix>/hohenheim.db` in `settings/local.dry`. An existing host
   is never re-pointed: its retired `hohenheim.dry` keeps the deprecated
   `database.path` (and the dropped `database.engine`) the installer used to
   seed, and the server still honours that path as the fallback when
   `database.url` is unset. Moving such a host onto `database.url` is a hand
   edit of `local.dry` naming the SAME file; the installer never writes one
   beside an existing `hohenheim.dry`, because a url silently wins over a path
   the operator may have changed.
10. **Port 53** -- with the dns role: switches systemd-resolved's stub listener
    off through a `/etc/systemd/resolved.conf.d/hohenheim.conf` drop-in and
    points `/etc/resolv.conf` at `/run/systemd/resolve/resolv.conf` (the uplink
    file, which carries the real upstream servers). `resolv.conf` is never
    deleted, and any OTHER process still holding udp/53 is reported by name
    rather than killed.
11. **Swap** -- with `--swap <size>` (e.g. `2G`) on a host that swaps nowhere
    yet: a `/swapfile`, 0600, `mkswap`/`swapon` and an fstab entry. A host that
    already has any swap active is left alone.
12. **Kernel limits** -- `fs.file-max = 200000` in `/etc/sysctl.d/99-hohenheim.conf`
    (the 2026-08-04 starfleet incident: a low `fs.file-max` killed the HTTPS
    listener and nothing retried it), plus `vm.swappiness = 10` when a swapfile
    was requested -- swap is the safety net, not a memory tier.
13. **Jar** -- installed 0644 owned by the service user, skipped when the
    sha256 already matches.
14. **systemd unit** -- `/etc/systemd/system/hohenheim.service`, the starfleet
    unit: `AmbientCapabilities=CAP_NET_BIND_SERVICE`, `NoNewPrivileges=false`,
    `LimitNOFILE=60000`, `SuccessExitStatus=143`, `KillMode=control-group`,
    `UMask=0027`, `-Djava.io.tmpdir=<prefix>/tmp`. The heap is derived from
    MemTotal: 40%, rounded down to a 64 MB step, clamped to 512..2048 MB
    (starfleet's 1971 MB gives exactly the 768 MB its runbook pins by hand).
15. **Migrations** -- `--run-migrations` as the service user, with the service
    stopped, when the database is new or the jar changed.
16. **Service** -- enable, start (or restart when the jar/unit moved), then poll
    `/api/health` for up to 120s ON THE BOUND ADDRESS (`--panel-bind`; a wildcard
    bind is probed over the matching loopback, an IPv6 literal bracketed) and
    fail loudly with the journal command. "health: OK" also needs this start's
    `Datasource:` journal line to name the control database outside a temporary
    folder (`<prefix>/hohenheim.db` on a fresh install). The controller itself
    refuses to start on a SQLite file it cannot write or one in the JVM's
    `/tmp/hsperfdata_<user>` folder, where a JVM started in a folder its user
    cannot read lands (R15: a root-owned `0711` prefix).
17. **Next steps** -- prints the admin bootstrap and the manual remainder.

What it deliberately does NOT do: create the first administrator (there is no
offline command for it -- see below), touch the registrar, open the provider's
firewall, enrol this host as a DNS peer, or rewrite a settings file an operator
has edited.

### Programs Hohenheim runs on a server

Every program Hohenheim runs by name on a machine is declared once, in
`server/host/ServerPrograms`, with the Debian package that brings it; the installer's one table of them
(`PROGRAM_PACKAGES`, `<step>:<package>:<command>`) and this table are bound to it both ways by
`ServerProgramsDriftTest`. Each server checks its own on every heartbeat (one
`command -v` loop in the same round trip as its storage read): a missing one the installer always brings is a quiet
line on its page and in its read (an assistant's `read` of its code), an attention item once something configured
there needs it ("git is not installed on Merlina: Builds from a Git repository are refused. Install it with Install
what is missing on the page of Merlina."),
and work that runs it is refused in those words before it starts. A master shows the same for the servers it
manages, from their kept records. Re-running the installer of the build installs what is missing and changes nothing
else.

**Install what is missing** (on the server's record, tool `server_programs_install`; operators only) installs the
programs that server's page lists as missing, and only those, through the privileged helper's `programs-install`
arm (helper 13): the helper is sent program names, maps each to its package through the installer's table written
into it at install, refuses any other name, and runs `apt-get install` noninteractively, one package at a time, each
bounded, one install at a time on the machine. The run says per program installed, already installed, or failed
with the package manager's last line, and asks the server's heartbeat to read it again at once. Docker and Incus
install only where their repositories are already set up (by the installer); a program that comes with its storage
(ZFS) is never installed. Hohenheim installs nothing by itself.

"Controller" programs run only on the machine Hohenheim itself runs on; "every server" ones on each server through
its own shell. Programs of Debian's required packages (`coreutils`, `util-linux`, `tar`, `grep`, `sed`, `mawk`,
`dash`, `bash`, `gzip`, `passwd`, `libc-bin`) are on every Debian install and are not checked. Programs run inside an app's container or a
guest (a database dump, a workspace's own git) are no server's programs.

| Program | Package | Installed | Runs on | What needs it |
| --- | --- | --- | --- | --- |
| `git` | `git` | base | controller | building from a Git repository |
| `ssh` | `openssh-client` | base | controller | reaching servers over SSH; SSH Git connections |
| `ssh-keygen` | `openssh-client` | base | controller | reaching servers over SSH |
| `ssh-keyscan` | `openssh-client` | base | controller | reaching servers over SSH |
| `openssl` | `openssl` | base | controller | trusting an Incus server reached over HTTPS |
| `ping` | `iputils-ping` | base | controller | checks of a machine that answers only a ping |
| `journalctl` | `systemd` | base | controller | blocking SSH brute force |
| `loginctl` | `systemd` | base | controller | who an SSH sign-in is that began before its recorder |
| `sqlite3` | `sqlite3` | base | controller | the installer and your own look at the server |
| `gpg` | `gnupg` | base | every server | the installer and your own look at the server; a server routing its local network into the VPN |
| `unzip` | `unzip` | base | controller | the installer and your own look at the server |
| `dig` | `dnsutils` | base | every server | the installer and your own look at the server; the probe of a network's way out through an app |
| `curl` | `curl` | base | every server | checking an app's published ports |
| `zstd` | `zstd` | base | every server | importing a machine backup |
| `smartctl` | `smartmontools` | base | every server | drive health |
| `nft` | `nftables` | base | every server | bans and per-app firewall rules |
| `sudo` | `sudo` | base | every server | root work through the privileged helper |
| `chattr` | `e2fsprogs` | base | every server | app folders on its storage areas |
| `lsattr` | `e2fsprogs` | base | every server | app folders on its storage areas |
| `setfacl` | `acl` | base | every server | shared folders on its storage areas |
| `ip` | `iproute2` | base | every server | a network of its own that leaves through one of its apps |
| `perl` | `perl-base` | base | every server | ending a process when the server stands still for memory |
| `systemd-detect-virt` | `systemd` | base | every server | ending a process when the server stands still for memory, which a container is left out of |
| `dockerd` | `docker-ce` | docker | every server | the Docker runtime |
| `docker` | `docker-ce-cli` | docker | every server | Docker reached over SSH; runtime images on Incus |
| `btrfs` | `btrfs-progs` | btrfs | every server | app folders on its storage areas; making and keeping a disk pool |
| `xfs_quota` | `xfsprogs` | xfs | every server | app folders on its storage areas |
| `xfs_io` | `xfsprogs` | xfs | every server | app folders on its storage areas |
| `mkfs.xfs` | `xfsprogs` | xfs | every server | a disk pool of one drive |
| `incus` | `incus` | incus | every server | runtime images on Incus |
| `zfs` | `zfsutils-linux` | with its storage | every server | app folders on its storage areas |
| `zpool` | `zfsutils-linux` | with its storage | every server | app folders on its storage areas |
| `systemctl` | `systemd` | base | every server | making and keeping a disk pool |
| `pvs` | `lvm2` | pool | every server | reading what a drive holds; making and keeping a disk pool |
| `mdadm` | `mdadm` | pool | every server | making and keeping a disk pool |
| `sgdisk` | `gdisk` | pool | every server | making and keeping a disk pool |
| `mkfs.btrfs` | `btrfs-progs` | pool | every server | making and keeping a disk pool |
| `udevadm` | `udev` | pool | every server | making and keeping a disk pool |
| `filefrag` | `e2fsprogs` | pool | every server | following a damaged block of a disk pool to its stripe |
| `efibootmgr` | `efibootmgr` | pool | every server | the boot entry of a system mirror's new half |
| `pvcreate` | `lvm2` | pool | every server | making and keeping a disk pool |
| `pvremove` | `lvm2` | pool | every server | making and keeping a disk pool |
| `vgcreate` | `lvm2` | pool | every server | making and keeping a disk pool |
| `vgextend` | `lvm2` | pool | every server | making and keeping a disk pool |
| `vgremove` | `lvm2` | pool | every server | making and keeping a disk pool |
| `vgs` | `lvm2` | pool | every server | making and keeping a disk pool |
| `lvcreate` | `lvm2` | pool | every server | making and keeping a disk pool |
| `lvextend` | `lvm2` | pool | every server | making and keeping a disk pool |
| `lvremove` | `lvm2` | pool | every server | making and keeping a disk pool |
| `lvs` | `lvm2` | pool | every server | making and keeping a disk pool |
| `pvmove` | `lvm2` | pool | every server | making and keeping a disk pool |
| `vgreduce` | `lvm2` | pool | every server | making and keeping a disk pool |
| `lvreduce` | `lvm2` | pool | every server | making and keeping a disk pool |
| `swtpm` | `swtpm` | incus | every server | a virtual machine's TPM |
| `systemd-run` | `systemd` | base | every server | a restart of the server |
| `modprobe` | `kmod` | base | every server | a card given whole, left alone by the server |
| `update-initramfs` | `initramfs-tools` | incus | every server | a card given whole, left alone by the server |
| `lsinitramfs` | `initramfs-tools-core` | incus | every server | a card given whole, left alone by the server |
| `update-grub` | `grub2-common` | incus | every server | the kernel setting that keeps a card apart |
| `lspci` | `pciutils` | base | every server | the names of its cards, on a server without Incus |
| `setfacl` | `acl` | base | every server | a shared folder's group and default ACL |
| `getfacl` | `acl` | base | every server | a shared folder's default ACLs, read by its Repair access |
| `ip` | `iproute2` | base | every server | the route table of a network's way out through one of its apps |
| `cage` | `cage` | screen | every server | its own screen showing a page or nothing |
| `firefox-esr` | `firefox-esr` | screen | every server | its own screen showing a page or nothing |
| `chvt` | `kbd` | screen | every server | its own screen showing a page or nothing |
| `wlr-randr` | `wlr-randr` | screen | every server | its own screen showing a page or nothing |
| `netbird` | `netbird` | vpn | every server | a server routing its local network into the VPN |
| `mount.nfs` | `nfs-common` | remote | every server | a shared folder on another machine |
| `mount.cifs` | `cifs-utils` | remote | every server | a shared folder on another machine |
| `kinit` | `krb5-user` | remote | every server | a shared folder on another machine over NFS with Kerberos |
| `klist` | `krb5-user` | remote | every server | a shared folder on another machine over NFS with Kerberos |
| `nfsidmap` | `nfs-common` | remote | every server | a shared folder on another machine over NFS with Kerberos |
| `rpc.gssd` | `nfs-common` | remote | every server | a shared folder on another machine over NFS with Kerberos |
| `rpcinfo` | `rpcbind` | remote | every server | a shared folder on another machine over NFS with Kerberos |
| `qemu-img` | `qemu-utils` | incus | every server | judging what an imported virtual machine disk unpacks to |
| `mergerfs` | `mergerfs` | join | every server | joining the drives of a pool of drives as they are |
| `rsync` | `rsync` | join | every server | copying a drive's files onto the others of a pool of drives as they are |
| `setfattr` | `attr` | join | every server | joining a drive to a mounted pool of drives as they are |
| `getfattr` | `attr` | join | every server | reading the drives and passthrough of a mounted pool of drives as they are |
| `fusermount3` | `fuse3` | join | every server | the FUSE mounts of a pool of drives as they are |
| `smbd` | `samba` | serve | every server | serving its shared folders to computers |
| `smbcontrol` | `samba-common-bin` | serve | every server | serving its shared folders to computers |
| `pdbedit` | `samba` | serve | every server | serving its shared folders to computers |
| `testparm` | `samba-common-bin` | serve | every server | serving its shared folders to computers |
| `exportfs` | `nfs-kernel-server` | serve | every server | opening a shared folder by NFS |
| `auditd` | `auditd` | record | every server | recording what is started after an SSH sign-in |
| `auditctl` | `auditd` | record | every server | recording what is started after an SSH sign-in |
| `sshd` | `openssh-server` | with its access | every server | keeping the addresses Hohenheim never bans out of sshd's penalties, on a server reached over SSH |

"Installed" names the installer step: base on every run; docker with the instances, databases or stacks role;
btrfs with a btrfs volume root, loop file or Incus pool; xfs with an XFS `--area`; incus with `--incus-pool`; pool
with `--pool-drive` or `--pool-controller`, while one of the pool's tools is missing; screen never by the installer's
run, only by Install what is missing once a server's own screen was chosen to show a page or nothing; vpn never by
the installer's run, only by the helper once a server was chosen to route its local network into the VPN (NetBird's
own repository, its key trusted by fingerprint, the client at the version the helper pins); remote never by the
installer's run, only by Install what is missing once a shared folder on another machine was made on the server, or
by the helper before `server_kerberos_set` and a folder's mount on another machine run them (Debian's `nfs-common`
brings `rpcbind`, which listens on port 111: keep it behind the firewall); join never by the installer's run, only by
Install what is missing once a pool of drives as they are is asked for (mergerfs from its own release, the one file
the helper pins by version and SHA-256, never Debian's older package); serve never by the installer's run, only by
Install what is missing once a server is switched to serve its shared folders to computers (`server_set`
`serves_folders`; its helper writes `/etc/samba/hohenheim.conf` and the one `include` line of `smb.conf` that reads
it, and nothing else of Samba's settings), and for `exportfs` once a shared folder is opened by NFS; with its storage
never, as it comes with the ZFS pool made before the installer runs (a ZFS place without its tools is refused); with
its access never, as the SSH server a server is reached through is there before Hohenheim manages it (the controller's
own machine may have none, and nothing asks it there).

### The operating system's own updates

Hohenheim reads each server's updates once a day and installs its security updates every night at 06:00 (office clock), on by default for
every server whose helper is version 78 or newer (`server/host/system/SystemUpdates`). Each server's switch and hour are
`server_updates_set action=nightly`.

- A night waits while a backup, a dump or a deploy works, or while the server does not answer, for three hours at most; then it is
  written down as skipped, with why. A backup a killed Hohenheim left at "uploading" holds up nothing, and a server that hangs
  holds up no other server's night. The first install waits for the first such hour at least twelve hours
  after the server's first reading, so somebody can see beforehand what waits.
- What waits for a backup sees those of its own Hohenheim: two Hohenheims that send to one storage at the same hour share its
  pace unseen, so give their schedules different hours.
- Docker, containerd, runc, Podman, Incus, LXC and NetBird are never updated at night, no package is ever removed, a configuration file
  changed by hand is kept, and the server is never restarted.
- An update is a security update when any version newer than the installed one stands in a security archive.
- The install runs in a unit of the server's own systemd (`hohenheim-updates-<number>.service`), so a restart of Hohenheim does not end
  it. Its story and log stay in `/var/lib/hohenheim-updates/<number>` for a month.
- A reading is of one start of the server (its kernel's boot id). After a restart by any hand it is read again within a minute, and
  until then nothing says that a restart is needed.
- Once a server was read with the switch on, its own `unattended-upgrades` is switched off by one file of the helper's,
  `/etc/apt/apt.conf.d/zz-hohenheim-updates`; the switch turned off takes that file away and the server does what it did before.
- **Taking Hohenheim off a server for good**: run `sudo /usr/local/libexec/hohenheim/hohenheim-helper updates-own off` before the
  helper is removed (or delete that one file). Otherwise nobody installs that server's security updates any more. The installer has no
  uninstall that could do it.

### A shared folder opened by NFS

For a machine that cannot open a network folder with a name and a password. Off everywhere until somebody opens a folder:
"Open it by NFS" on the folder's page, or `nfs_opening_make`; closed there, or with `delete` and its code (NF1).

- **Nobody signs in.** An opening names addresses: every computer on the server's local network, one address, or a range. Whoever
  works at one of them can do with every file what the opening says, read or read and write. Only addresses of local networks are
  taken, never the internet, and the firewall's door drops everybody else on port 2049. Where two openings of a folder hold one
  computer, the narrower one counts.
- **Who owns what it makes.** Every computer writes as `hohenheim-files` in the folder's own group, whoever it says it is, so an app
  that writes the folder can change its files and it can change the app's. A program that gives its own file a mode (`cp -p`,
  `rsync -a`, `mktemp` and then `mv`) keeps that mode until the folder's keeping puts it right, within the hour, as it does for an app. The
  first opening that may write has the whole folder walked once, a minute later: what was in it before gets the folder's access, and
  every folder in it passes that on to what is made there.
- **NFS 4.2 alone.** Older versions leave the access of a new file to the computer's own umask, so they get no answer. A media player
  whose NFS is version 3 or 4.0 (Kodi's built-in one) cannot open a folder this way; mount it in its operating system, or use SMB.
- **What the helper writes**: `/etc/nfs.conf.d/hohenheim-nfsd.conf`, `/etc/exports.d/hohenheim.exports` and
  `/etc/systemd/system/nfs-server.service.d/order-with-mounts.conf`. An NFS server the machine already runs for somebody else (a line in
  `/etc/exports`, another file in `/etc/exports.d`) is left as it is, and the opening says so. Port 111 (rpcbind) stays closed.
- **A pool of drives**: closing it takes its folders away first, and a computer hears that its folder is away instead of waiting; once
  it is open again the computer's mount works as it stands. A pool joined by an older helper keeps what computers hold only from the
  next time it is opened (or the server restarts); the folder's page says so until then.
- Unmount a folder on the computer before its opening is closed: afterwards it gets no answer any more, so whatever it does there
  waits, unmounting it too.
- A computer that is switched off while it holds a file can keep the first program that writes that file waiting once, 90 seconds at
  most: the kernel gives it that long to come back.

### A shared folder on another machine over NFS with Kerberos

`server_kerberos_set` gives a server its NFS Kerberos (realm, KDCs, the domain owners are named in, its host
keytab). Hohenheim never takes over what it did not write: when the server already runs `rpc.gssd` on settings of its
own, holds NFS mounts with Kerberos that Hohenheim did not make, or names another `Domain` in `/etc/idmapd.conf`, the
call is refused naming what it found, unless it says `take_over: true`; that choice is recorded on the server (and in
`/etc/hohenheim/kerberos/state`). Taking the settings away again (a blank realm) puts back what was changed:
`idmapd.conf` as it was, Hohenheim's own `rpc.gssd` drop-ins gone, and `rpc.gssd` stopped only when Hohenheim started
it, started again on the server's own settings when it ran before.

The programs it runs (`kinit`, `klist`, `rpc.gssd`, `nfsidmap`, `mount.nfs`) are installed through the server's helper
first where it lacks them, which the answer says; when one cannot be installed the call is refused in the install's
words and nothing else is done. A folder's mount after its save installs the programs its kind runs the same way, an
install refused being its mount's refusal. The host keytab may be named where Hohenheim's KDC app keeps it instead of
given as text: `keytab_from: <app code>:<secret>` (`remote_keytab_from` for a folder), the secret an
`app_kerberos act=keytab` kept, refused unless you may manage that app; the keytab never appears in an answer.

A folder's ticket is kept in the server's `/tmp/krb5cc_<number>` of the folder's `remote_uid`, the number its apps
write as (a privileged container's own numbers). When the server's passwd gives that number to a user who logs in
there (a shell other than `nologin` or `false`), the folder is refused unless it says `host_user_tickets: true`: that
user's own ticket cache then belongs to Hohenheim, which replaces the ticket there with the folder's principal. For
archdev on the new Kumulus (its `/mnt/alia` as uid 1000), whether uid 1000 is a login user on the host and whether
Hohenheim may own its tickets is the infrastructure session's decision: with no such user, nothing is needed; with
one, either give the folder another number or make it with `host_user_tickets: true`.

While the other machine (or its KDC, once the ticket really ended) is away, a running app's reads and writes on the
folder are held by the hard mount until it is back, and no app that uses it is started; an app refused meanwhile is
started again once two looks of the minute's watch in a row found the folder back.

A NAS that the server must reach by a name DNS does not give (Kumulus: `paljas.kumulus.11ways.be`, which public DNS
answers with the office's outside address) is made with its name as `remote_address` and the address it is reached at
as `remote_ip`. The mount and its Kerberos keep the name (the NAS's principal is `nfs/<name>`), and while the folder is
mounted the server's helper names it at that address in a block of its own at the end of `/etc/hosts`, between two
`# hohenheim:` lines, one line per folder, taken away with the folder's unmount; a line of the server's own giving
that name another address is refused in words. That line is needed: `mount.nfs` looks the name up and replaces any
`addr=` with what it found, and `rpc.gssd`'s machine credential, which a `krb5*` mount's own lookups as root need,
calls `getaddrinfo` on the NAS's name whatever `avoid-dns` says (measured on Debian 13, nfs-utils 2.8.3). The
server's KDCs may be given as addresses; Hohenheim's `krb5.conf` looks nothing up in DNS (`dns_lookup_kdc`,
`dns_lookup_realm`, `rdns` and `dns_canonicalize_hostname` all false) and `rpc.gssd` runs with `avoid-dns=1`. The
server's own host name does not matter: `rpc.gssd` takes any `nfs/` entry of the keytab when none names it.
Kumulus's fstab options can be pasted as they are: `vers=4.1` becomes the folder's version, `hard` (every mount is)
is left out.

### The first administrator

Through the product, once: `http://127.0.0.1:<panel port>/` redirects to
`/setup` while no user exists, and that page creates the superuser. Tunnel it
if the box is headless (`ssh -L 3000:127.0.0.1:3000 root@host`) rather than
exposing 3000. `--set-password --email <address>` is a RESET for an existing
user (it revokes every session and forces a rotation at next login), not a way
to create the first one; hand-writing `auth_users` is never the answer.

## New server checklist

kuifje and every server after it follow this list:

1. Buy the machine; pick Debian 13 (or 12) as the image.
2. Set the reverse DNS (PTR) for its IPv4 and IPv6 at the provider.
3. Put your ssh key on it and disable password login.
4. Copy the jar over (`scp build/libs/hohenheim-*-server.jar root@host:/root/`).
5. Run `tools/install-host.sh` with the roles this machine has:
   `proxy,dns,firewall` for a public front node, plus `instances,databases`
   and `--volume-root-size` for a compute node. A machine that runs Incus
   guests adds `--incus-pool <place>` (once per pool; the first is the default
   profile's root): an existing ZFS pool or dataset, an absent or empty
   directory on btrfs (a subvolume is made) or a plain directory, judged on
   the path it resolves to. The script installs Incus from the Zabbly stable
   repo (refused on a Debian release Zabbly does not publish, and on a key
   whose fingerprint is not Zabbly's), starts an installed daemon that does
   not answer, makes the pools, the managed bridge `incusbr0` and the default
   profile's NIC and root disk where they are missing, keeps a pool that
   exists on the asked place and refuses one of that name elsewhere, and puts
   the service user in `incus-admin`. Every run then checks with the incus
   client that the daemon answers, each pool lies on its place, the default
   profile names a pool and a network Incus holds and the service user is in
   the group, and ends non-zero when one is not so. A run that changed Incus
   or the jar also runs `--check-local-incus` as the service user (its kernel
   checks run at admission); its last lines say the Incus server row that is
   left to add (step 3 of the first-run ceremony). `--lan-bridge <nic>` puts
   the LAN on a bridge for guests on the local network, and
   `--incus-images-volume <GB>` keeps Incus's imports off the root disk (see
   "The server's LAN on a bridge" above).
6. Complete `/setup` over an ssh tunnel and create the administrator.
7. Open the provider's firewall: 53 udp+tcp, 80, 443. Keep the panel port
   closed to the internet and reach it through the proxy on a real hostname.
8. Add the machine as a DNS peer on the existing primary (and, for a public
   zone, delegate it at the registrar with matching glue) -- see
   `docs/authoritative-dns.md` for the two-nameserver threshold.
9. Record the deploy target in `~/.config/zenit-dev/config.json` so
   `zenit-dev deployed <name>` can read its build stamp.

The first host installed this way is kuifje, the DNS primary.

## Deploying a new jar: `tools/deploy-host.sh <target> <jar>`

Every later jar swap is one invocation of `tools/deploy-host.sh` (its `--help`
lists the steps and gates; `tools/deploy-host.test.sh` is its regression net).
Two of its steps are sized from the host itself:

- Step 5 rehearses the migrations against a byte copy with the JVM options the
  service unit declares: `JAVA_TOOL_OPTIONS` is read from
  `systemctl show <service> -p Environment`, the way the java path is read from
  `ExecStart`, and printed. Without it the rehearsal ran on the JVM default heap
  (a quarter of RAM) and could pass on a heap the migrating boot never gets; a
  unit that declares none is warned about.
- Step 7's health budget: the service migrates at BOOT, so unless
  `--health-timeout` names one, the budget is `2 x <rehearsal seconds> + 120`
  from the rehearsal's measured wall time (600 s when the host reported none),
  printed with that reasoning. Measured: kuifje ~170 s rehearsal + 18 s boot,
  robbedoes ~186 s + 47 s, both past the old fixed 120 s. `--rollback` keeps
  120 s: the older jar migrates nothing.

### Naming

Servers are named after Franco-Belgian comic heroes, in Dutch: `kuifje` (the
DNS primary) and `robbedoes` (the sites host). `starfleet` predates the convention and keeps its
name. RESERVED, do not reuse for anything else: `bobbie` for the next DNS
secondary and `kwabbernoot` for the second sites host. The name a box announces
to the DNS federation (`dns.federation_name`) is the same name, and so is its
`zenit-dev deployed <name>` target.

### Proven on a disposable VM (2026-08-29)

Debian 13 (trixie) VM on nightstrom, 2 GB: fresh install with
`--roles proxy,dns,firewall --volume-root-size 2` came up healthy (43
migrations applied, `roles_captured [dns, firewall, proxy]`, listeners on
53 udp+tcp, 80 and 3000, `/` 302 to `/setup`, an out-of-zone SOA cleanly
REFUSED over UDP and TCP, `--build-info` printing all 13 module stamps), and an
immediate second run skipped all 28 steps and did not restart the service.
HTTPS/443 does not listen until a certificate exists -- the journal says
`Proxy HTTPS not started: no certificates available`, which is correct on a
box with no sites yet.

## Host prerequisites by hand (Arch spelling; only for a host the installer does not cover)

    pacman -S --needed jre-openjdk-headless        # Java >= 25 (26 works)
    # docker + incus daemons installed and running; nftables package for nft.
    # Arch's nftables.service stays DISABLED on purpose: its shipped ruleset
    # drops forward traffic and would break both daemons' bridges. Hohenheim
    # writes its own tables through nft directly; no ruleset service needed.

    useradd --system --create-home --home-dir /opt/hohenheim \
        --shell /usr/bin/nologin hohenheim
    usermod -aG docker,incus-admin hohenheim       # both daemon sockets

Do NOT grant `nft` itself: as root, `nft -f <file>` reads any file and loads
any ruleset. A host with nftables enforcement (the proxy or firewall role), or one
that places WORKSPACES or APPLICATIONS (a btrfs volume root), needs the
privileged helper, because that work is root by nature -- nft rulesets, chown to the workspace's foreign
uid, qgroup limits, subvolume snapshot and delete all refuse to an ordinary
user. Do NOT hand-write it: take the helper
out of `tools/install-host.sh` (run the installer, or copy the `HELPER_BODY`
heredoc with its `@VOLUME_ROOT@` root filled in) to
`/usr/local/libexec/hohenheim/hohenheim-helper`, root:root 0755, and grant that
one file:

    printf 'hohenheim ALL=(root) NOPASSWD: /usr/local/libexec/hohenheim/hohenheim-helper\n' \
        > /etc/sudoers.d/.hohenheim-helper.new
    chmod 440 /etc/sudoers.d/.hohenheim-helper.new
    visudo -cf /etc/sudoers.d/.hohenheim-helper.new \
        && mv /etc/sudoers.d/.hohenheim-helper.new /etc/sudoers.d/hohenheim-helper

`NftRunner.Sudo` (each nft call mapped onto the `nft-apply` or `nft-list` verb)
and `BtrfsVolumeOperations` call it through
`PrivilegedHelper` whenever the shell is not root (`HostShell.elevated`). The
helper confines every path to the volume root, refuses symlinks, `..`, a leading dash and a volume owner below uid
100000, and acts from a working directory it entered physically. NEVER grant
`/usr/bin/chown`, `chmod`, `rm`, `mkdir` or `btrfs` bare: with no argument
restriction any of them is root for whoever runs as the service user (the old
`hohenheim-volumes` line was exactly that; the installer deletes it). A host whose
helper is not installed yet keeps working through that old grant until the
installer is re-run, because every call site falls back to the legacy command
when the helper file is absent.

These lines are the entire root surface the controller needs; a missing
grant surfaces as `volume_own_failed` (or a sibling) carrying sudo's own
"a password is required" text, never as a silent success. The Incus admin group is
`incus-admin` (full API); the restricted `incus` group is NOT enough for the
instance tier.

## Layout (what the installer creates)

    /opt/hohenheim/
      hohenheim-server.jar     carries settings/default.dry (the shipped defaults, read first)
      public/                  optional: serves files the jar does not carry; the jar's own win
      settings/local.dry       every setting; the role + security declaration under
                               hohenheim, see below (GITIGNORED in the repo -- it is
                               per-deployment; start from settings/local.dry.example)
      data/                    storage.data_path (created empty)
      hohenheim.db             created by the first boot (104+ migrations)
      settings/field-encryption.keys   auto-generated 0600 on first boot

The `hohenheim` block of `settings/local.dry` for an instances-only compute node
(shown without that wrapper):

    {
        "roles": {
            "proxy": false, "dns": false, "firewall": false,
            "stacks": false, "processes": false, "databases": false,
            "instances": true
        },
        "security": { "nftables_enabled": true },
        "ssl": { "letsencrypt_enabled": false }
    }

`security.nftables_enabled` is what turns per-workload kernel enforcement on;
without it the Docker isolation sweep reports every workload unverifiable by
design. The admin listener defaults to `127.0.0.1:3000` (`network.port` and
`network.bind_address` in `settings/local.dry` to change either).

### What an Incus guest may reach of its own server

A guest on a bridge Hohenheim manages (the default profile's network, `incusbr0`, and the controller's own extra
bridge `hhx-<token>`) reaches of its server only what Incus's own bridge chain admits (DNS, DHCP, DHCPv6, ICMP errors,
router and neighbour discovery, MLD reports), a ping of its public addresses, and the proxy's public ports on a public
address: on the proxy's own server its web and stream ports, on a remote server the web ports, which that server's own
install serves. On a server two controllers share, each writes its own chain and the strictest wins, which is why both
admit the same web ports. A bridge made by hand, or another profile's, gets no chain.

The rule is the bridge's input chain (`inp_incus_<bridge>` in `hohenheim_net_<token>`), so while any Hohenheim guest
sits on a managed bridge it binds every guest on that bridge, one made by hand with `incus launch` included, until the
last Hohenheim guest leaves it and the chain goes. Such a guest can still reach of its server its names (DNS) and
addresses (DHCP, DHCPv6, router discovery), a ping of any of its addresses, and the proxy's web ports on a public
address; it loses ssh, the panel, SFTP, the Incus API, NTP, mDNS and every other port of the server, as Hohenheim's
own guests do, whose isolation ACL also refuses them a ping of the server's private addresses (the bridge's included).

A chain that cannot be read, written or verified never stops a guest and never refuses a start: the isolation sweep
says it among its errors once, wherever it was first met (a sweep, a guest's start, a release), and again only when
another step fails (its words alone changing are no news); it carries it in its reports while it stands (no second
alert), the log says it once per change, and it is tried again from the next sweep on. A release removes a bridge's
chain, reads the daemon again and writes the chain back when a guest sits on the bridge by then; a chain it could
not write back is said and written by the next sweep. After a
reboot the chain is gone until a sweep writes it back: the local controller's sweep runs at its own start (it is a
boot-and-cron task), so a local guest has its server's ports from the daemon's autostart until the controller is up;
a remote server's guests have them for up to five minutes after that server came back.

### SSH brute-force bans (the fail2ban replacement)

**Passwords over SSH are asked for and all refused.** Every server's own sshd goes on offering a
password and refuses each one, right or wrong and equally slowly, so whoever tries is seen by the
watcher below. The helper's `ssh-passwords` arm writes two files of its own and edits none:
`/etc/pam.d/hohenheim-sshd` (a refusal in the auth stack, then sshd's own service) and
`/etc/ssh/sshd_config.d/05-hohenheim-passwords.conf`, which names it. Keys never pass that stack; the arm
signs in with a throwaway key over a new connection before and after, and puts back what stood when any
step fails. It starts by itself only where nobody could still sign in with a password; otherwise the
server needs attention and names them. `server_set ssh_passwords=off`, or the menu of the server's page,
stops it. It needs OpenSSH 9.8 (`PAMServiceName`), and leaves a server that is a container itself alone.
While it is on, one password tried closes SSH to its address for an hour and the second within seven days is
the full ban; an address one of your people signed in from is spared.
By hand, from a console: remove the drop-in, `systemctl reload ssh`, then remove the PAM file.

`security.ssh_watch_enabled` (firewall role only) makes the controller follow
`journalctl -f -n 0 -o cat -t sshd -t sshd-session -t sshd-auth` and feed every
recognised authentication failure -- invalid users, refused passwords and keys,
preauth aborts and resets, exhausted attempt counters, malformed banners -- into
the SAME threat scorer that bans hostname scanners. Crossing
`security.domain_miss_ban_threshold` therefore creates an ordinary ban row, with
`never_ban`, the own-address guard and the auto-ban budget all applying, and no
fail2ban jail anywhere.

A stricter rule of its own counts the logins that failed (README, "Failed logins over SSH and
SFTP"): two user names nobody has, two passwords where none is accepted, or three tries, within seven days over all servers ban an
address from everything for 30 days. For it the watcher reads the last 30 days of the same
journal once at each start: who signed in, whom the rule spares, and what failed in the last
seven. On Merlina (360,000 sshd lines in 30 days) that took 2.4 seconds. Where it cannot, that
rule bans nobody, the dashboard says so, and it is tried again. Keep at least 30 days of journal
(`journalctl --disk-usage`, `SystemMaxUse=`): an address is known from its last sign-in that was
seen, by this program or in the journal.

All three identifiers matter: OpenSSH 9.8 moved per-connection logging (and with
it every authentication failure) from `sshd` to `sshd-session`, and 10.0 added
`sshd-auth`. The first deployment tailed `-t sshd` alone and, on Debian 13, saw
12 listener lines a day while 24,598 failures went past -- started, healthy on
the dashboard, banning nobody. `journalctl -u ssh -o json | grep -o
'"SYSLOG_IDENTIFIER":"[^"]*"' | sort | uniq -c` is the check when an sshd
upgrade lands.

Two prerequisites, both handled by the installer:

- The service user must be in the `systemd-journal` group. Without it the
  watcher reports itself unavailable on the dashboard's attention list and in
  the log, and bans nobody -- it never fails silently, but it also never works.
  By hand: `usermod -aG systemd-journal hohenheim && systemctl restart hohenheim`.
- A ban over what only a program does drops every packet of the address, on every
  port and to every app and guest behind the server; no port setting narrows it.
  A ban over what a person may have done (a forgotten password) lands in a set of
  its own: one from SSH closes `security.nftables_ssh_ports` (default `22`), one
  from the sites `security.nftables_ports`, and neither closes the other. Which
  set a ban is in is the `scope` column on the ban row, a column and a filter
  ("Refuses") on the Bans list.

The setting is `restartRequired`: the watcher starts at boot, behind the
firewall role.

### The SSH trap (a decoy for blocked addresses)

Settings, Blocking, "SSH trap on this server" (`hohenheim.ssh_trap.enabled`, off by default; a person's choice, no
assistant's tool switches it). On, Hohenheim makes a small virtual machine on this server's own Incus, seals it on a
bridge of its own, and leads port 22 of the blocked IPv4 addresses there instead of dropping it. Off takes the machine,
its network, its firewall chains and the copy of what it wrote away; what was seen stays listed for 30 days.

- It needs `/dev/kvm`, an Incus that answers, `net.ipv4.ip_forward=1`, nftables and bans on, beside Docker the
  forwarding exception `install-host.sh --incus-pool` installs, and 1.5 GB of free memory to begin (the machine has
  768 MB, one processor and a disk of at most 4 GB). Where one is missing the page of the trap and the dashboard say
  which, and blocked addresses are dropped as ever.
- Measured on a test server: 660 to 770 MB of the server's memory, 1.6 GB of its disk, beside the 350 MB of Debian's
  image that Incus keeps a while, and two to five minutes to make.
- Making it takes some minutes: it fetches Debian 13 and its Java on the ordinary bridge, and only then is moved to its
  own (`incusbr<token>`: no address translation, DHCP or name server) and given the trap. It is made anew with every
  new Hohenheim and after 30 days; meanwhile the way there is closed. One that is restarted gets four minutes to come up.
- Who is led there: an address in the kernel's sets of blocked ones, its port 22 alone; everything else of it stays
  dropped. Where SSH is open to some countries only, a blocked address from elsewhere is led there too and one nobody
  blocked is dropped by the list. A country refused whole, a listed network and a blocked IPv6 address stay dropped whole.
- The firewall lets the machine answer and nothing else: it begins no connection, to elsewhere or to this server.
  `nft list table inet hohenheim_<token>` shows it in the `trap_*` chains.
- It lets a guesser in at a password between the 2nd and 5th try of its address, answers a made-up shell from memory and
  writes down what it does, which Hohenheim fetches every minute. What it wrote, the passwords tried included, lies in
  the machine and in Hohenheim's `data/ssh-trap` for up to two hours after it was read, also while no password is kept.

In the machine, and by hand on a server that is nothing but a trap, `tools/install-host.sh --ssh-trap on` installs
`hohenheim-trap`, which runs as a user of its own. By hand it starts only where that setting is on (asked again before
every start with `--ssh-trap-door`), and refuses while something else listens on its port (`hohenheim.ssh_trap.port`,
22): move this server's own SSH first. `--ssh-trap off` stops it; its spool stays.

What keeps it in, each on its own:

- The code starts no program and opens no connection (`SshTrapJourneyTest` reads every class of it).
- The unit's root holds the JVM, the jar and the trap's two folders, no other program, and every path but the JVM's own
  is mounted noexec; the system call that connects is forbidden.
- The firewall table `inet sshtrap` drops whatever its user begins, on loopback too; it can only answer.
- Port, agent, screen and tunnel forwarding are refused and noted.

`SshTrapSealLiveTest` installs it in a container with a real systemd and tries all of it from inside the unit.
What is left: the JVM's own binary may be run again, under the same seal.

`/var/lib/hohenheim-trap/spool` holds one JSON object a line (`"v":1`), at most 1 GiB and 30 days, printable ASCII
whatever was typed. The passwords tried are in it as typed. Only the trap writes there; the service user reads it.

## systemd unit (written by the installer; this is the by-hand equivalent)

    [Unit]
    Description=Hohenheim controller (native, manages this host's Docker and Incus)
    After=network-online.target docker.service incus.service
    Wants=docker.service incus.service

    [Service]
    User=hohenheim
    Group=hohenheim
    WorkingDirectory=/opt/hohenheim
    Environment="JAVA_TOOL_OPTIONS=-Xms128m -Xmx768m -XX:MaxMetaspaceSize=256m -XX:+UseSerialGC"
    ExecStart=/usr/bin/java -jar /opt/hohenheim/hohenheim-server.jar
    SuccessExitStatus=143
    Restart=on-failure
    RestartSec=5

    [Install]
    WantedBy=multi-user.target

The JVM options live in `JAVA_TOOL_OPTIONS`, not on the `ExecStart` line:
`deploy-host.sh` reads them from there to give its migration rehearsal the same
heap. Sizing: on a 3.9 GB host the JVM peaked at ~820 MB with three workloads (two
containers + one 512 MB VM); -Xmx768m is a comfortable ceiling. The first boot
runs every migration and prints `roles_captured` naming the enabled roles --
verify that line before anything else.

## First-run ceremony (all through the product)

1. `http://host:3000/` -> `/setup` creates the superuser.
2. Servers page: the implicit `local` Docker host row already exists.
   Preflight it (probe container + real nft add/list/delete through the privileged helper),
   Admit it, and set its posture (`shared_container` for hostile containers).
   The local row's identity (name/target/mode/runtime) is immutable; posture
   and public addresses are the operator-editable columns.
3. Enroll the local Incus daemon as a SECOND host row: runtime `incus`,
   `incus_url` = `unix://` (blank also means the default socket), posture
   `vm_isolated` (tool: `server_set name=<n> runtime=incus incus_url=unix://`).
   `install-host.sh --incus-pool` prepares the daemon for it. No trust ceremony applies -- a unix socket has no wire
   identity to pin, and kernel truth is read through the local sudo runner with
   NO ssh lane. That lane is a placement REQUIREMENT for any
   posture other than `trusted_only`, and the preflight check
   `kernel_isolation_lane` PROVES it by running a real nft
   add/list/delete on this machine -- so the sudoers line above is what makes
   `kernel_isolation_lane: pass`, and without it the Incus row cannot be
   admitted at all.
4. Preflight + Admit the Incus row, then create instances against either host.

### Preflight probe images (hosts without registry access)

The Docker preflight's probe container runs exactly
`alpine:3.24.1@sha256:28bd5fe8b56d1bd048e5babf5b10710ebe0bae67db86916198a6eec434943f8b`
(`server/docker/PinnedImages.ALPINE`). It is pulled BY DIGEST and recognized only by
that digest (a `RepoDigests` entry `alpine@sha256:28bd5fe8...`); the tag is
informational, and any other alpine on the host (`alpine:latest` included, even the
same build under another name) does not count. On a host that cannot reach Docker
Hub the probe then fails `container_kernel` with a detail naming this reference.
Preload it:

    # on a machine with registry access
    docker pull alpine@sha256:28bd5fe8b56d1bd048e5babf5b10710ebe0bae67db86916198a6eec434943f8b
    docker tag alpine@sha256:28bd5fe8b56d1bd048e5babf5b10710ebe0bae67db86916198a6eec434943f8b alpine:3.24.1
    docker save -o hohenheim-probe-alpine.tar alpine:3.24.1

    # on the host
    sudo docker load -i hohenheim-probe-alpine.tar
    sudo docker image inspect --format '{{json .RepoDigests}}' alpine:3.24.1

The last command must print a list containing
`alpine@sha256:28bd5fe8b56d1bd048e5babf5b10710ebe0bae67db86916198a6eec434943f8b`,
because that entry is the whole presence check. If it prints `[]`, the daemon did not
keep the registry digest across save/load (Docker's classic, non-containerd image
store does not); the loaded copy will not satisfy the preflight, and the host needs a
registry mirror it can reach that serves this digest (`registry-mirrors` in
`/etc/docker/daemon.json`) or the containerd image store. When `PinnedImages.ALPINE`
is bumped, preload the new reference before the next Preflight.

The Incus preflight's probe instance is created from `alpine/3.22/default` on
`https://images.linuxcontainers.org` (`IncusPreflight.PROBE_IMAGE`; its note says why
that is an alias and not a fingerprint), and the stored report records the fingerprint
the daemon actually ran as the fact `probe_image_fingerprint`. When the image cannot be
obtained, every kernel check fails as UNKNOWN with a detail naming that image and server.

## Verified on daystrom (2026-08-06)

Fresh DB boot with 104 migrations; both preflights green over the local
sockets; container + VM deploys; `VerifyIncusIsolation` and
`VerifyDockerIsolation` (now `VerifyWorkloadIsolation`) both VERIFIABLE (no ssh lane anywhere) and both
observed repairing a deliberately broken kernel (chains deleted while
workloads ran) within one 5-minute sweep; tenant-range egress blocked and
`http://1.1.1.1/` reachable from both tiers; product destroy paths left the
daemons empty.

## Two controllers on one daemon: NAMESPACED

A hohenheim ON this host and a workstation suite driving the same daemons
remotely may run CONCURRENTLY.

Every name hohenheim writes onto a shared resource pool carries
this controller's identity token, minted once into its own control-plane
database (`controller_identity`, M077) -- the same database that allocates the
record ids. Handles are `hohenheim-<token>-instance-<id>`; the Docker/Incus
networks, volumes and image tags derive from those handles; the Incus isolation
ACL is `hohenheim-<token>-isolation`, the extra bridge `hhx-<token>`, and the
nftables tables `hohenheim_<token>` / `hohenheim_net_<token>`. Docker resources
additionally carry a third owner label, `be.elevenways.hohenheim.owner.controller`,
so ownership is decided by (controller, model, id) and never by (model, id)
alone. Two controllers therefore mint DIFFERENT names for their respective
record #1, each one's sweeps see only its own workloads, and each one's
ownership guard REFUSES the other's by name and by label. Proven live on one
real daemon by `TwoControllerCollisionLiveTest`, counterfactual included.

There is deliberately NO default identity: a controller that cannot read or
mint its row refuses to name anything rather than falling back to a shared
value. That fallback is exactly how this hazard existed.

What is still shared, by design, and what it means:

- The HOST PORTS a workload publishes. Two controllers cannot arbitrate a port
  between them (neither ledger can see the other's), so the second bind simply
  fails. Loud, at the daemon, not a silent overwrite.
- The app network address range (`hohenheim.networks.address_range`, a /27 per
  network) is shared by both controllers: each skips the blocks the other's
  networks hold, and two creates racing for one block end with Docker refusing
  the second, which takes the next block.
- A pre-namespace resource (a bare `hohenheim-instance-N` from before
  controller namespacing) is attributable to NO controller. It is never adopted and never
  removed automatically: the reconciler reports it as FOREIGN_COLLIDING with a
  "pre-namespace" detail, and clearing it is an explicit operator removal.
  Both daystrom and nightstrom were verified to hold zero such resources when
  the namespace landed.

## Reclaiming per-controller leftovers on a shared daemon

Every controller that ever touched a shared Incus daemon leaves at most three
shared objects there: `hohenheim-<token>-isolation`, `hhx-<token>` and
`hohenheim-<token>-presence`. With ephemeral controllers (every live test fork
mints a fresh identity) these accumulate; measured on daystrom 2026-08-10
before the presence-on-deploy fix: 93 ACLs across 80 distinct tokens, only 13
of them stamped.

How they are reclaimed, in order of preference:

1. AUTOMATICALLY. The `ReapIncusControllers` sweep (every 15 minutes on any
   controller with the INSTANCES role and the host enrolled) removes a foreign
   controller's shared objects only when three facts agree: the object carries
   another controller's token, its `used_by` is empty on a re-read at delete
   time, and its controller's presence stamp expired past
   `hohenheim.incus.controller_presence_grace_hours` (default 168h). Since the
   presence-on-deploy fix, every deploy stamps the presence marker, so ANY
   controller that ever deployed becomes reapable this way after the grace.
   The live test lane additionally runs this sweep at every host enrollment
   and hands its own shared objects back at teardown, so a cleanly finished
   test fork leaves nothing and a killed one is reaped after the grace.

2. BY OPERATOR ACTION, for objects with NO presence stamp (controllers older
   than the presence mechanism, or forks killed before their first deploy).
   The admin panel's server row action "Reap controller objects" runs
   `ReapIncusControllers.reapIncludingUnstamped` on ONE named host: same
   classification, but unstamped objects go too, still re-verifying `used_by`
   per object at the daemon. NEVER run it while live test suites are running
   against that daemon -- a concurrent fork's freshly minted, not-yet-stamped
   ACL is indistinguishable from legacy garbage in that window.

3. NEVER by hand-deleting at the daemon while any hohenheim controller might
   be mid-deploy against it.

Docker daemons have no cross-controller presence mechanism (a known gap:
labels are immutable, so a heartbeat needs its own design). A dead ephemeral
controller's record-scoped Docker leftovers (`hohenheim-<token>-...` networks,
volumes, containers) are reported by the reconciler as foreign and must be
reclaimed manually, e.g. after confirming no live fork owns the token:

    docker network ls --format '{{.Name}}' | grep '^hohenheim-<token>-' | xargs -r docker network rm
    docker volume ls -q | grep '^hohenheim-<token>-' | xargs -r docker volume rm

## Host script: incus-docker-forward.sh

Every host with Incus guests beside Docker runs `/usr/local/sbin/incus-docker-forward.sh` from a oneshot
systemd unit (`incus-docker-forward.service`) because Docker sets the IPv4
FORWARD policy to DROP, which silently blackholes forwarded IPv4 for Incus
bridges while IPv6 keeps working -- the classic half-masked failure. The
canonical script lives in this repo at `docs/host-scripts/incus-docker-forward.sh`
and rides the jar as `hohenheim-host/incus-docker-forward.sh`, from where
`install-host.sh` installs it with its unit for `--incus-pool` and for `--lan-bridge`, which also names the LAN
bridge in `/etc/default/incus-docker-forward` (`LAN_BRIDGES="hhlan0"`).
It matches bridges by iptables interface WILDCARD (`incusbr+`, `hhx-+`,
`hohenheim-extra`), never by a hand list: `hhx-<token>` bridges are created and
deleted at runtime, so any boot-time enumeration goes stale the moment a new
controller deploys an extra NIC. The LAN bridges are the one named list: one per
host, made at install time.
