#!/usr/bin/env bash
#
# install-host.sh -- turn a fresh Debian host into a Hohenheim node, idempotently.
#
# Every step checks its own precondition and skips when it is already satisfied,
# so re-running the script on a live host is a no-op that prints what it found.
# Nothing here prompts: apt runs with DEBIAN_FRONTEND=noninteractive.
#
# The procedure it automates is the one docs/deploy-native.md describes;
# this script IS that procedure now.

set -euo pipefail

# --- defaults ---------------------------------------------------------------

PREFIX="/opt/hohenheim"
SERVICE_USER="hohenheim"
SERVICE_NAME="hohenheim"
PANEL_PORT="3000"
# The panel is published through the proxy as a site whose upstream is
# 127.0.0.1:3000, so the admin listener has no reason to answer the internet;
# the proxy's own 0.0.0.0:80/:443 listener is a separate Undertow instance.
PANEL_BIND="127.0.0.1"
JAVA_MAJOR="25"

JAR_PATH=""
ROLES_RAW=""
MAIN_URL=""
ADMIN_EMAIL=""
VOLUME_ROOT_GB=""
VOLUME_ROOT_DIR=""
VOLUME_ROOT_GIVEN="no"
AREA_DIRS=()
POOL_DRIVE_SERIALS=()
POOL_CONTROLLER_ADDRS=()
POOL_FAST_VG=""
SFTP_ON="no"
SFTP_SEEDED="no"
SWAP_SIZE=""
WITH_DOCKER="no"
DRY_RUN="no"
HELPER_ONLY="no"
OFFLINE_ONLY="no"
MOUNT_WAIT_ONLY="no"
SSH_TRAP=""
SSH_TRAP_MACHINE=""
INCUS_POOLS=()
LAN_BRIDGE_RAW=""
LAN_BRIDGE_DNS_NAME=""
INCUS_IMAGES_RAW=""
BTRFS_COMPRESS=""
# How long a new LAN bridge may go unconfirmed before the timer puts the old network configuration back, and the switch
# unit's own limit, well below it: the switch (with its confirmation) has always ended before the revert can start.
LAN_BRIDGE_REVERT_SECONDS="120"
LAN_BRIDGE_SWITCH_SECONDS="75"

ROLE_NAMES="proxy dns firewall stacks databases instances"
role_proxy="false"; role_dns="false"; role_firewall="false"
role_stacks="false"; role_databases="false"; role_instances="false"

CHANGED_UNIT="no"
CHANGED_JAR="no"

# --- output helpers ---------------------------------------------------------

step() { printf '\n== %s\n' "$*"; }
info() { printf '   %s\n' "$*"; }
skip() { printf '   skip: %s\n' "$*"; }
fail() { printf 'ERROR: %s\n' "$*" >&2; exit 1; }

# Runs a mutating command, or prints it when --dry-run is in effect.
run() {
    if [ "$DRY_RUN" = "yes" ]; then
        printf '   PLAN: %s\n' "$*"
        return 0
    fi
    "$@"
}

# Writes a file with the given mode/owner, or prints the plan; never clobbers silently.
# The content lands in a dot-named temp file beside the target, created 0600 by mktemp,
# and only a finished file with its final mode and owner is renamed into place: the file
# is never readable under root's umask and never half-written (a reader sees old or new).
write_file() {
    local path="$1" mode="$2" owner="$3" content="$4" tmp
    if [ "$DRY_RUN" = "yes" ]; then
        printf '   PLAN: write %s (mode %s, owner %s, %s bytes)\n' \
            "$path" "$mode" "$owner" "${#content}"
        return 0
    fi
    tmp="$(mktemp "$(dirname "$path")/.$(basename "$path").XXXXXX")"
    if ! { printf '%s' "$content" > "$tmp" && chmod "$mode" "$tmp" && chown "$owner" "$tmp" \
            && mv -f "$tmp" "$path"; }; then
        rm -f "$tmp"
        fail "could not write $path"
    fi
}

# --- the programs this installer installs -----------------------------------

# THE table of every program this installer installs, as <step>:<package>:<command>: the base step on every run (a
# package while one of its commands is missing), each other step with what asks for it (Docker, a btrfs place, an XFS
# area, an Incus pool, a disk pool's drives); the screen step never on a run of its own, only through the helper. The
# package steps below read it, and so does the privileged helper's programs-install arm, which gets it written in at
# install (@PROGRAM_PACKAGES@): Hohenheim installs a program a server lacks by this same table (a server's own screen
# chosen to show a page or nothing asks for the screen step's, a shared folder on another machine the remote step's).
# ServerProgramsDriftTest binds it to
# be.elevenways.hohenheim.server.host.ServerPrograms both ways; a program that comes with Debian or with its storage
# (ZFS) is never in it. Debian is the one distribution this installer supports, so a package is a Debian package.
PROGRAM_PACKAGES="
base:curl:curl base:gnupg:gpg base:sqlite3:sqlite3 base:unzip:unzip base:nftables:nft base:sudo:sudo
base:dnsutils:dig base:zstd:zstd base:smartmontools:smartctl base:git:git base:openssh-client:ssh
base:openssh-client:ssh-keygen base:openssh-client:ssh-keyscan base:iputils-ping:ping base:openssl:openssl
base:systemd:journalctl base:systemd:loginctl base:systemd:systemctl base:e2fsprogs:chattr base:e2fsprogs:lsattr base:systemd:systemd-run
base:kmod:modprobe base:pciutils:lspci base:acl:setfacl base:acl:getfacl base:iproute2:ip base:perl-base:perl
base:systemd:systemd-detect-virt
docker:docker-ce:dockerd docker:docker-ce-cli:docker
btrfs:btrfs-progs:btrfs
xfs:xfsprogs:xfs_quota xfs:xfsprogs:xfs_io xfs:xfsprogs:mkfs.xfs
incus:incus:incus incus:swtpm:swtpm incus:initramfs-tools:update-initramfs incus:initramfs-tools-core:lsinitramfs
incus:grub2-common:update-grub incus:qemu-utils:qemu-img
pool:mdadm:mdadm pool:gdisk:sgdisk pool:lvm2:pvs pool:lvm2:pvcreate pool:lvm2:pvremove pool:lvm2:vgcreate
pool:lvm2:vgextend pool:lvm2:vgremove pool:lvm2:vgs pool:lvm2:lvcreate pool:lvm2:lvextend pool:lvm2:lvremove
pool:lvm2:lvs pool:lvm2:pvmove pool:lvm2:vgreduce pool:lvm2:lvreduce pool:btrfs-progs:mkfs.btrfs pool:udev:udevadm
pool:e2fsprogs:filefrag pool:efibootmgr:efibootmgr
screen:cage:cage screen:firefox-esr:firefox-esr screen:kbd:chvt screen:wlr-randr:wlr-randr
vpn:netbird:netbird
remote:nfs-common:mount.nfs remote:cifs-utils:mount.cifs remote:krb5-user:kinit remote:krb5-user:klist
remote:nfs-common:nfsidmap remote:nfs-common:rpc.gssd remote:rpcbind:rpcinfo
join:mergerfs:mergerfs join:rsync:rsync join:attr:setfattr join:attr:getfattr join:fuse3:fusermount3
serve:samba:smbd serve:samba-common-bin:smbcontrol serve:samba:pdbedit serve:samba-common-bin:testparm
serve:nfs-kernel-server:exportfs
record:auditd:auditd record:auditd:auditctl
"

# The packages of step $1 of PROGRAM_PACKAGES, each once, in the table's order, separated by spaces.
step_packages() {
    local entry package found=""
    for entry in $PROGRAM_PACKAGES; do
        [ "${entry%%:*}" = "$1" ] || continue
        package="${entry#*:}"
        package="${package%:*}"
        case " $found " in
            *" $package "*) ;;
            *) found="${found:+$found }$package" ;;
        esac
    done
    printf '%s' "$found"
}

# The commands of step $1 of PROGRAM_PACKAGES, in the table's order, separated by spaces.
step_commands() {
    local entry found=""
    for entry in $PROGRAM_PACKAGES; do
        [ "${entry%%:*}" = "$1" ] || continue
        found="${found:+$found }${entry##*:}"
    done
    printf '%s' "$found"
}

# The package of PROGRAM_PACKAGES that brings command $1.
package_of() {
    local entry package
    for entry in $PROGRAM_PACKAGES; do
        [ "${entry##*:}" = "$1" ] || continue
        package="${entry#*:}"
        printf '%s' "${package%:*}"
        return 0
    done
    return 1
}

usage() {
    cat <<'USAGE'
Usage: install-host.sh --jar <path> --roles <list> [options]

Required:
  --jar <path>              the built hohenheim-server.jar to install
  --roles <a,b,c>           any of: proxy,dns,firewall,stacks,databases,instances

Options:
  --main-url <url>          public URL of this panel (network.main_url)
  --admin-email <address>   Let's Encrypt registration address
  --with-docker             install Docker CE from Docker's apt repo (implied by
                            the instances/databases/stacks roles)
  --volume-root <dir>       where app folders live: for production a btrfs (or ZFS)
                            filesystem on its own partition or disk, MOUNTED there
                            before this script runs (mkfs.btrfs /dev/<partition>, an
                            fstab line, mount <dir>); refused when nothing of the kind is
                            mounted there. The privileged helper confines volume work to it
                            (default <prefix>/data/volumes; must equal storage.volume_root
                            when that setting is set)
  --area <dir>              a further storage area for app folders, repeatable: an XFS filesystem
                            mounted with prjquota (fast synchronous writes, where database servers
                            go), or a btrfs or ZFS one, MOUNTED there before this script runs. The
                            helper confines volume work to the volume root and these; register
                            each in Hohenheim afterwards (tool server_area_set)
  --pool-drive <serial>     a whole disk a disk pool may erase, by its serial, repeatable: the helper's
                            pool arms refuse every other disk and any disk the kernel holds open
  --pool-controller <pci>   every disk behind this disk controller (a PCI address, 0000:01:00.0) may be
                            erased by a disk pool, repeatable
  --pool-fast <group>       the LVM volume group on the fast mirrored drives a disk pool keeps its write
                            journals on (made beforehand, never erased here)
  --volume-root-size <GB>   instead make the volume root a btrfs LOOP FILE of this size
                            on this host's own disk (at --volume-root): for trying
                            Hohenheim out, not for production
  --incus-pool [<name>=]<place>
                            run Incus guests here (system containers, VMs, workspaces): installs
                            Incus from the Zabbly stable repo, makes this storage pool, a managed
                            bridge (incusbr0) and gives the service user its unix socket. Implies
                            the instances role. Repeatable; the first may leave its name out (it is
                            then "default") and becomes the default profile's root pool. <place> is
                            an existing ZFS pool or dataset (tank, tank/incus), a directory on a
                            btrfs filesystem (a subvolume is made there) or a plain directory; it
                            must be empty. A pool that exists already is never changed or re-made,
                            so a re-run touches no pool that holds guests
  --lan-bridge [<bridge>=]<nic>
                            put this server's LAN on a Linux bridge (named hhlan0 unless named here) that
                            holds <nic>: the NIC's addresses, routes, IPv6 and DNS settings move onto the
                            bridge in Debian's own network configuration (/etc/network/interfaces), applied
                            with a revert timer: unless the bridge holds the NIC's addresses, each gateway
                            resolves through it and the resolver answers within 75 s, the configuration
                            from before is put back (at 120 s, or at boot after a restart in between).
                            Guests "on the local network" then join the bridge (bridged: they and this
                            server reach each other); the next steps name it as the Incus server's
                            lan_parent. Only ifupdown is changed: a NIC NetworkManager or systemd-networkd
                            manages is refused in words, and so is any stanza depending on the NIC (VLAN,
                            bond). A re-run with the bridge there changes nothing; a re-run while a revert
                            is armed confirms it or says it is pending; --dry-run prints the change
  --btrfs-compress <algo[:level]>
                            compress what is written from now on to every btrfs filesystem this run makes
                            or is given for Hohenheim (the volume root, a btrfs --area, the filesystem an
                            --incus-pool lies on): zstd:<1-15>, lzo or zlib:<1-9> (zstd and zlib alone are
                            level 3). Each fstab line mounting such a filesystem gets compress=<algo[:level]>
                            (an existing compress= or compress-force= replaced, nothing else changed) and it
                            is remounted with it now. What is written already stays as written: nothing is
                            rewritten (no btrfs filesystem defragment)
  --incus-images-volume [<pool>=]<GB>
                            keep Incus's images and backups on custom volumes of this pool (default: the
                            first --incus-pool), each limited to <GB> gigabytes, instead of the root
                            filesystem (storage.images_volume, storage.backups_volume): an imported guest
                            or image is copied there. A volume setting Incus already has is kept
  --lan-bridge-dns-name <name>
                            the name the system resolver must answer for before a new --lan-bridge
                            counts as working (default: the host of this machine's first apt source)
  --sftp                    start with SFTP on (hohenheim.sftp.enabled in a freshly seeded local.dry);
                            otherwise it is off. An administrator switches it on this server's page afterwards
  --swap <size>             create a swapfile of this size (e.g. 2G) with vm.swappiness=10
  --panel-port <port>       admin listener port (default 3000)
  --panel-bind <addr>       admin listener address (default 127.0.0.1; the panel
                            is reached through the proxy, so binding it publicly
                            puts a login page on a raw port)
  --prefix <dir>            install root (default /opt/hohenheim)
  --dry-run                 print the plan, execute nothing
  --helper-only             install or update only the privileged helper and its sudoers grant
                            (what a server's page asks after an upgrade); needs no --jar or --roles
  --offline-command-only    write only /usr/local/sbin/hohenheim-offline, which runs the jar's offline
                            commands as the service would (what a deploy asks); needs no --jar or --roles
  --mount-wait-only <unit>  write only the drop-in that starts that service after the mount of its volume root
                            (what a deploy asks); needs --volume-root, no --jar or --roles
  --ssh-trap <on|off>       install only the SSH trap of a server that runs Hohenheim: a pretend SSH server
                            that lets guessers in, runs nothing and writes down what they do, as a user of
                            its own in a sealed unit (hohenheim-trap). on also starts it, now and at every
                            boot, and only where Hohenheim says this server is a trap
                            (hohenheim.ssh_trap.enabled); off stops it. Needs no --jar or --roles
  --ssh-trap-machine <dir>  with --ssh-trap on, inside the sealed machine Hohenheim makes for the trap: the
                            program and what it is told stand in <dir> (trap.jar, door)
  --help                    this text

Root surface: the service user gets NO unrestricted root binary. Every nftables
(proxy and firewall roles) and volume operation goes through
/usr/local/libexec/hohenheim/hohenheim-helper, which confines nft to rulesets on
stdin inside Hohenheim's own inet and bridge hohenheim_* tables and its other verbs' arguments
to the volume root, and is the only file the hohenheim-helper sudoers line names.
A re-run replaces the pre-helper hohenheim-volumes and hohenheim-nft grants.
Every sudoers file is validated with visudo -cf BEFORE it is installed.

The first administrator is created through the panel's /setup page after the
service is up; this script prints that step and never writes to the database.
USAGE
}

# The service starts after the mount of its volume root, whichever folder above it is the mount point: a drop-in beside
# the unit, so a unit changed by hand on a server that exists stays as it is.
# AIDEV-NOTE: After alone, never RequiresMountsFor (or Requires): a mount that fails would then keep the panel from
# starting, which has to come up to say what is wrong (seen on hht2 2026-12-29). After waits for the mount's
# job while it runs, a slow or missing disk included, and starts the service whether that ended well or not; a unit
# that does not exist is waited for by nobody. WantsMountsFor says this too, but Debian 12's systemd (252) lacks it.
# What keeps an app from starting without its data is Hohenheim itself (AreaData), not this.
MOUNT_WAIT_NAME="hohenheim-volume-root.conf"
write_mount_wait() {
    local folder units="" unit file dir body before="" after
    folder="$(realpath -ms -- "$VOLUME_ROOT_DIR")"
    while [ "$folder" != "/" ]; do
        unit="$(systemd-escape -p --suffix=mount -- "$folder")" || fail "systemd names no mount unit for $folder"
        units="$unit${units:+ $units}"
        folder="$(dirname -- "$folder")"
    done
    [ -n "$units" ] || return 0
    dir="/etc/systemd/system/$SERVICE_NAME.service.d"
    file="$dir/$MOUNT_WAIT_NAME"
    # systemd-escape's \x2d for a dash stands as it is: a dependency line keeps its backslashes.
    body="# Written by tools/install-host.sh: start after the volume root is mounted, or its mount failed.
[Unit]
After=$units
"
    if [ -f "$file" ] && [ "$(cat "$file" 2>/dev/null)" = "$(printf '%s' "$body")" ]; then
        skip "$file up to date"
        return 0
    fi
    [ -f "$file" ] && before="$(cat "$file")"
    run mkdir -p "$dir"
    write_file "$file" 0644 root:root "$body"
    run systemctl daemon-reload
    [ "$DRY_RUN" = "no" ] || return 0
    # The unit must still be read whole, with the wait in it; else what was there comes back.
    # systemctl quotes a name that has a backslash, and doubles it.
    after="$(systemctl show "$SERVICE_NAME" -p After --value 2>/dev/null)"
    after="${after//\"/}"
    after="${after//\\\\/\\}"
    if [ "$(systemctl show "$SERVICE_NAME" -p LoadState --value 2>/dev/null)" = "loaded" ] \
            && [[ " $after " == *" ${units##* } "* ]]; then
        return 0
    fi
    if [ -n "$before" ]; then printf '%s\n' "$before" > "$file"; else rm -f -- "$file"; fi
    systemctl daemon-reload
    fail "systemd did not take $file; it was put back as it was"
}

# THE way a person runs one of the jar's offline commands on this host (a restore of the recovery archive, which the
# Borg storage's sheet spells as `hohenheim-offline --restore-control-plane <file>`): as the service's user, in its
# directory, with its java, its jar and its JVM options, all read from the unit when it runs, so it never goes stale.
# AIDEV-NOTE: a bare `java -jar` takes the JVM's default heap, a quarter of RAM, which on a 1 GB host ran out of memory
# in the boot scan (2026-12-07); so a command typed by hand goes through this. A deploy writes it too (deploy-host.sh
# step 9, --offline-command-only): until 2026-12-17 only an install did, so no server that was deployed to had it.
OFFLINE_COMMAND="/usr/local/sbin/hohenheim-offline"
write_offline_command() {
    local body
    body="$(cat <<'OFFLINE'
#!/bin/sh
# Runs one of Hohenheim's offline commands as the service's user, with the java, jar and JVM options of its unit
# (tools/install-host.sh writes this file).
unit() { systemctl show '@SERVICE@' -p "$1" --value 2>/dev/null; }
START="$(unit ExecStart)"
JAVA="$(printf '%s\n' "$START" | sed -n 's/.*path=\([^ ;]*\).*/\1/p' | head -n 1)"
JAR="$(printf '%s\n' "$START" | sed -n 's/.* -jar \([^ ;]*\).*/\1/p' | head -n 1)"
OPTIONS="$(unit Environment | xargs -n1 printf '%s\n' | sed -n 's/^JAVA_TOOL_OPTIONS=//p' | tail -n 1)"
RUNS_AS="$(unit User)"
PLACE="$(unit WorkingDirectory)"
if [ -z "$JAVA" ] || [ -z "$JAR" ] || [ -z "$PLACE" ]; then
    echo "hohenheim-offline: the unit @SERVICE@ does not say which java, jar and directory it runs with" >&2
    exit 1
fi
cd "$PLACE" || exit 1
if [ "$(id -u)" = 0 ]; then
    exec runuser -u "${RUNS_AS:-root}" -- env JAVA_TOOL_OPTIONS="$OPTIONS" "$JAVA" -jar "$JAR" "$@"
fi
exec sudo -u "${RUNS_AS:-root}" env JAVA_TOOL_OPTIONS="$OPTIONS" "$JAVA" -jar "$JAR" "$@"
OFFLINE
)"
    body="${body//@SERVICE@/$SERVICE_NAME}"
    if [ -f "$OFFLINE_COMMAND" ] && [ "$(cat "$OFFLINE_COMMAND" 2>/dev/null)" = "$body" ]; then
        skip "$OFFLINE_COMMAND up to date"
    else
        write_file "$OFFLINE_COMMAND" 0755 root:root "$body
"
    fi
}

# --- the SSH trap -----------------------------------------------------------

# The trap (be.elevenways.hohenheim.server.trap.TrapMain) talks to people who guess passwords, so it runs sealed: its
# own user, in a root that holds the JVM, the jar and its own two folders and no program but the JVM's own, forbidden
# by the kernel to start another or to connect, and the firewall drops whatever that user begins.
# AIDEV-NOTE: three files make it, each for one job. The door program (root) asks Hohenheim before EVERY start whether
# this server is a trap, keeps the answer where the trap reads it and loads the firewall rule; when it fails the trap
# does not start. The rule's table is named outside Hohenheim's hohenheim_* tables on purpose: the privileged helper
# can change those for the service user, never this one. SshTrapSealLiveTest runs these files in a real systemd and
# tries, from inside the unit, everything they forbid.
TRAP_NAME="hohenheim-trap"
TRAP_HOME="/var/lib/hohenheim-trap"
TRAP_LIBEXEC="/usr/local/libexec/hohenheim"
TRAP_MAIN="be.elevenways.hohenheim.server.trap.TrapMain"

trap_door_program() {
    cat <<'DOOR'
#!/bin/sh
# Asks Hohenheim whether this server is an SSH trap, and prepares the start of hohenheim-trap
# (tools/install-host.sh writes this file).
set -eu
umask 027
refuse() { echo "hohenheim-trap: $*; the trap does not start" >&2; exit 1; }
SAID="$(/usr/local/sbin/hohenheim-offline --ssh-trap-door)" || refuse "Hohenheim does not say this server is a trap"
DOOR="$(printf '%s\n' "$SAID" | sed -n '/^trap-door 1$/,/^end$/p')"
[ "$(printf '%s\n' "$DOOR" | head -n 1)" = "trap-door 1" ] && [ "$(printf '%s\n' "$DOOR" | tail -n 1)" = "end" ] \
    || refuse "Hohenheim's answer is not whole"
STAGED="$(mktemp '@HOME@/.door.XXXXXX')"
printf '%s\n' "$DOOR" > "$STAGED"
chown 'root:@NAME@' "$STAGED"
chmod 0640 "$STAGED"
mv -f "$STAGED" '@HOME@/door'
nft -f '@LIBEXEC@/hohenheim-trap.nft' || refuse "the firewall rule could not be loaded"
nft list chain inet sshtrap begun | grep -q drop || refuse "the firewall rule is not there"
DOOR
}

# What the trap's user may send: answers to who connected to it. Anything it begins, on loopback too, is dropped.
trap_firewall() {
    cat <<'NFT'
table inet sshtrap
delete table inet sshtrap
table inet sshtrap {
    chain begun {
        type filter hook output priority 0; policy accept;
        meta skuid != "@NAME@" accept
        ct direction reply ct state established accept
        counter drop
    }
}
NFT
}

# The unit, for the JVM $1 (its home $2) and the jar $3; $4 is what the JVM needs of this system, one file a line.
# AIDEV-NOTE: systemd itself starts the JVM after the call filter is set, so execve cannot be on that filter; what
# forbids a program is that every path but the JVM's own is mounted noexec, and that none is there to begin with.
trap_unit() {
    local java="$1" home="$2" jar="$3" needs="$4" file binds="" runs=""
    while IFS= read -r file; do
        [ -n "$file" ] || continue
        binds+="BindReadOnlyPaths=$file
"
        runs+=" +$file"
    done <<< "$needs"
    cat <<UNIT
[Unit]
Description=SSH trap: a pretend server that runs nothing
Requires=$TRAP_NAME-door.service
After=$TRAP_NAME-door.service network-online.target
Wants=network-online.target
StartLimitIntervalSec=1h
StartLimitBurst=5

[Service]
Type=exec
User=$TRAP_NAME
Group=$TRAP_NAME
ExecStart=$java -Xms32m -Xmx384m -XX:MaxMetaspaceSize=96m -XX:+ExitOnOutOfMemoryError -XX:+UseSerialGC -XX:-UsePerfData -Djava.io.tmpdir=/state -cp /trap.jar $TRAP_MAIN /door /state /spool
Restart=on-failure
RestartSec=30
SuccessExitStatus=143
RootDirectory=$TRAP_HOME/root
MountAPIVFS=yes
WorkingDirectory=/
BindReadOnlyPaths=$home
BindReadOnlyPaths=-/etc/java-25-openjdk
${binds}BindReadOnlyPaths=$jar:/trap.jar
BindReadOnlyPaths=$TRAP_HOME/door:/door
BindPaths=$TRAP_HOME/state:/state
BindPaths=$TRAP_HOME/spool:/spool
ProtectSystem=strict
ReadWritePaths=+/state +/spool
NoExecPaths=+/
ExecPaths=+$home$runs
NoExecPaths=-+$home/lib/jspawnhelper
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
AmbientCapabilities=CAP_NET_BIND_SERVICE
NoNewPrivileges=yes
RestrictAddressFamilies=AF_INET AF_INET6
SystemCallArchitectures=native
SystemCallFilter=@system-service
SystemCallFilter=~connect @privileged @resources @keyring ptrace process_vm_readv process_vm_writev mknod mknodat
SystemCallErrorNumber=EPERM
PrivateDevices=yes
PrivateTmp=yes
PrivateIPC=yes
ProtectHome=yes
ProtectProc=invisible
ProtectClock=yes
ProtectControlGroups=yes
ProtectHostname=yes
ProtectKernelLogs=yes
ProtectKernelModules=yes
ProtectKernelTunables=yes
RestrictNamespaces=yes
RestrictRealtime=yes
RestrictSUIDSGID=yes
LockPersonality=yes
RemoveIPC=yes
KeyringMode=private
UMask=0027
LimitNOFILE=1024
LimitCORE=0
TasksMax=256
MemoryMax=768M
CPUQuota=50%
StandardInput=null
StandardOutput=journal
StandardError=journal
SyslogIdentifier=$TRAP_NAME

[Install]
WantedBy=multi-user.target
UNIT
}

trap_door_unit() {
    cat <<UNIT
[Unit]
Description=Asks Hohenheim whether this server is an SSH trap
After=$SERVICE_NAME.service nftables.service

[Service]
Type=oneshot
ExecStart=$TRAP_LIBEXEC/hohenheim-trap-door
TimeoutStartSec=180
SyslogIdentifier=$TRAP_NAME
UNIT
}

# Writes $4 to $1 (mode $2, owner $3) unless it is there already.
trap_file() {
    if [ -f "$1" ] && [ "$(cat "$1" 2>/dev/null)" = "$4" ]; then
        skip "$1 up to date"
    else
        write_file "$1" "$2" "$3" "$4
"
        TRAP_CHANGED="yes"
    fi
}

ssh_trap() {
    local start java home jar needs body file port spool_group="$SERVICE_USER"
    case "$SSH_TRAP" in
        on|off) ;;
        *) fail "--ssh-trap takes on or off, got '$SSH_TRAP'" ;;
    esac
    [ "$DRY_RUN" = "yes" ] || [ "$(id -u)" = "0" ] || fail "--ssh-trap must run as root (or use --dry-run)"
    step "SSH trap"
    if [ "$SSH_TRAP" = "off" ] && [ ! -f "/etc/systemd/system/$TRAP_NAME.service" ]; then
        skip "no SSH trap is installed here"
        return 0
    fi
    if [ "$SSH_TRAP" = "off" ]; then
        run systemctl disable --now "$TRAP_NAME.service"
        info "the SSH trap is off; what it wrote stays in $TRAP_HOME/spool"
        return 0
    fi

    if [ -n "$SSH_TRAP_MACHINE" ]; then
        # A machine that holds nothing but the trap: Hohenheim made it and wrote the trap's program and door there.
        java="$(command -v java || true)"
        jar="$SSH_TRAP_MACHINE/trap.jar"
        [ -n "$java" ] && [ -f "$jar" ] && [ -f "$SSH_TRAP_MACHINE/door" ] \
            || fail "this machine holds no java, or $SSH_TRAP_MACHINE no trap.jar and door"
        spool_group="root"
    else
        start="$(systemctl show "$SERVICE_NAME" -p ExecStart --value 2>/dev/null || true)"
        java="$(printf '%s\n' "$start" | sed -n 's/.*path=\([^ ;]*\).*/\1/p' | head -n 1)"
        jar="$(printf '%s\n' "$start" | sed -n 's/.* -jar \([^ ;]*\).*/\1/p' | head -n 1)"
        [ -n "$java" ] && [ -n "$jar" ] \
            || fail "the unit $SERVICE_NAME does not say which java and jar it runs; install Hohenheim here first"
    fi
    java="$(readlink -f "$java")"
    home="$(dirname "$(dirname "$java")")"
    [ -f "$home/lib/server/libjvm.so" ] || fail "$java is not a JVM this installer knows ($home/lib/server/libjvm.so)"
    # The libraries the JVM loads, as the loader names them, and the loader itself.
    needs="$(for file in "$java" "$home/lib/server/libjvm.so" "$home"/lib/*.so; do ldd "$file" 2>/dev/null || true; done \
        | sed -n -e 's/.*=> \(\/[^ ]*\) .*/\1/p' -e 's/^[[:space:]]*\(\/[^ ]*\) (0x.*/\1/p' \
        | grep -v -F "$home/" | grep -v -E '/lib(X|x|asound|freetype|fontconfig|png|expat|brotli|bz2|md|bsd)' | sort -u)"
    [ -n "$needs" ] || fail "the libraries $java needs could not be read"

    if [ -n "$SSH_TRAP_MACHINE" ]; then
        write_file /usr/local/sbin/hohenheim-offline 0755 root:root "#!/bin/sh
# No Hohenheim runs in this machine: the door is what the one outside wrote.
[ \"\$*\" = --ssh-trap-door ] && exec cat '$SSH_TRAP_MACHINE/door'
exit 2
"
    else
        write_offline_command
    fi
    if id "$TRAP_NAME" >/dev/null 2>&1; then
        skip "user $TRAP_NAME exists"
    else
        run useradd --system --user-group --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin "$TRAP_NAME"
    fi
    run install -d -o root -g root -m 0755 "$TRAP_HOME" "$TRAP_HOME/root" "$TRAP_LIBEXEC"
    run install -d -o "$TRAP_NAME" -g "$TRAP_NAME" -m 0700 "$TRAP_HOME/state"
    # The trap writes the spool, Hohenheim's user reads it: the folder hands its group to each file.
    run install -d -o "$TRAP_NAME" -g "$spool_group" -m 2750 "$TRAP_HOME/spool"

    TRAP_CHANGED="no"
    body="$(trap_door_program)"
    body="${body//@HOME@/$TRAP_HOME}"; body="${body//@NAME@/$TRAP_NAME}"; body="${body//@LIBEXEC@/$TRAP_LIBEXEC}"
    trap_file "$TRAP_LIBEXEC/hohenheim-trap-door" 0755 root:root "$body"
    body="$(trap_firewall)"
    trap_file "$TRAP_LIBEXEC/hohenheim-trap.nft" 0644 root:root "${body//@NAME@/$TRAP_NAME}"
    trap_file "/etc/systemd/system/$TRAP_NAME-door.service" 0644 root:root "$(trap_door_unit)"
    trap_file "/etc/systemd/system/$TRAP_NAME.service" 0644 root:root "$(trap_unit "$java" "$home" "$jar" "$needs")"
    run systemctl daemon-reload

    # Asked here too, so a server that is no trap says so now and not in a journal.
    if [ "$DRY_RUN" = "yes" ]; then
        run "$TRAP_LIBEXEC/hohenheim-trap-door"
    else
        "$TRAP_LIBEXEC/hohenheim-trap-door" || fail "the SSH trap is installed and stays off: Hohenheim did not open it"
        port="$(sed -n 's/^port //p' "$TRAP_HOME/door")"
        if ! systemctl is-active --quiet "$TRAP_NAME.service" && [ -n "$(ss -Hltn "sport = :$port")" ]; then
            fail "the SSH trap is installed and stays off: something listens on port $port already. Move this server's own SSH to another port first, and sign in through that one before you close the old"
        fi
    fi
    run systemctl enable "$TRAP_NAME.service"
    run systemctl restart "$TRAP_NAME.service"
    [ "$DRY_RUN" = "no" ] || return 0
    for _ in $(seq 1 20); do
        if [ -n "$(ss -Hltn "sport = :$port")" ]; then
            info "the SSH trap listens on port $port; it writes to $TRAP_HOME/spool"
            return 0
        fi
        systemctl is-active --quiet "$TRAP_NAME.service" || break
        sleep 1
    done
    run systemctl disable --now "$TRAP_NAME.service"
    fail "the SSH trap did not start and is off again; see: journalctl -u $TRAP_NAME -n 40"
}

# --- argument parsing -------------------------------------------------------

while [ $# -gt 0 ]; do
    case "$1" in
        --jar) JAR_PATH="${2:-}"; shift 2 ;;
        --roles) ROLES_RAW="${2:-}"; shift 2 ;;
        --main-url) MAIN_URL="${2:-}"; shift 2 ;;
        --admin-email) ADMIN_EMAIL="${2:-}"; shift 2 ;;
        --volume-root-size) VOLUME_ROOT_GB="${2:-}"; shift 2 ;;
        --volume-root) VOLUME_ROOT_DIR="${2:-}"; VOLUME_ROOT_GIVEN="yes"; shift 2 ;;
        --area) AREA_DIRS+=("${2:-}"); shift 2 ;;
        --pool-drive) POOL_DRIVE_SERIALS+=("${2:-}"); shift 2 ;;
        --pool-controller) POOL_CONTROLLER_ADDRS+=("${2:-}"); shift 2 ;;
        --pool-fast) POOL_FAST_VG="${2:-}"; shift 2 ;;
        --incus-pool) INCUS_POOLS+=("${2:-}"); shift 2 ;;
        --lan-bridge) LAN_BRIDGE_RAW="${2:-}"; shift 2 ;;
        --lan-bridge-dns-name) LAN_BRIDGE_DNS_NAME="${2:-}"; shift 2 ;;
        --incus-images-volume) INCUS_IMAGES_RAW="${2:-}"; shift 2 ;;
        --sftp) SFTP_ON="yes"; shift ;;
        --btrfs-compress) BTRFS_COMPRESS="${2:-}"; shift 2 ;;
        --swap) SWAP_SIZE="${2:-}"; shift 2 ;;
        --panel-port) PANEL_PORT="${2:-}"; shift 2 ;;
        --panel-bind) PANEL_BIND="${2:-}"; shift 2 ;;
        --prefix) PREFIX="${2:-}"; shift 2 ;;
        --with-docker) WITH_DOCKER="yes"; shift ;;
        --dry-run) DRY_RUN="yes"; shift ;;
        --helper-only) HELPER_ONLY="yes"; shift ;;
        --offline-command-only) OFFLINE_ONLY="yes"; shift ;;
        --mount-wait-only) MOUNT_WAIT_ONLY="yes"; MOUNT_WAIT_SERVICE="${2:-}"; shift 2 ;;
        --ssh-trap-machine) SSH_TRAP_MACHINE="${2:-}"; [ -d "$SSH_TRAP_MACHINE" ] || fail "--ssh-trap-machine takes the folder that holds trap.jar and door"; shift 2 ;;
        --ssh-trap) SSH_TRAP="${2:-}"; [ -n "$SSH_TRAP" ] || fail "--ssh-trap takes on or off"; shift 2 ;;
        --help|-h) usage; exit 0 ;;
        *) fail "Unknown option: $1 (--help for usage)" ;;
    esac
done

if [ "$OFFLINE_ONLY" = "yes" ]; then
    write_offline_command
    exit 0
fi

if [ -n "$SSH_TRAP" ]; then
    ssh_trap
    exit 0
fi

if [ "$MOUNT_WAIT_ONLY" = "yes" ]; then
    [[ "$MOUNT_WAIT_SERVICE" =~ ^[A-Za-z0-9_@-][A-Za-z0-9_@.-]*$ ]] || fail "--mount-wait-only needs the service's name"
    SERVICE_NAME="${MOUNT_WAIT_SERVICE%.service}"
    [[ "$VOLUME_ROOT_DIR" = /?* ]] || fail "--mount-wait-only needs --volume-root, an absolute path"
    write_mount_wait
    exit 0
fi

if [ "$HELPER_ONLY" = "no" ]; then
    [ -n "$JAR_PATH" ] || fail "--jar is required"
    [ -f "$JAR_PATH" ] || fail "No such jar: $JAR_PATH"
    [ -n "$ROLES_RAW" ] || fail "--roles is required (e.g. --roles proxy,dns,firewall)"
fi

# An unknown role name is refused rather than ignored: a silently dropped role
# is an install that looks complete and runs half the product.
IFS=',' read -r -a requested_roles <<< "$ROLES_RAW"
for role in "${requested_roles[@]}"; do
    role="$(printf '%s' "$role" | tr -d '[:space:]')"
    [ -n "$role" ] || continue
    case " $ROLE_NAMES " in
        *" $role "*) ;;
        *) fail "Unknown role '$role'; known roles: $ROLE_NAMES" ;;
    esac
    eval "role_${role}=true"
done

if [ "$role_instances" = "true" ] || [ "$role_databases" = "true" ] || [ "$role_stacks" = "true" ]; then
    WITH_DOCKER="yes"
fi

# Each --incus-pool entry, split into its name and its place once: every later step reads these arrays. A pool
# name is one Incus object name; a place is a plain absolute path or a ZFS pool/dataset name, never quoted into
# a command line as anything else.
INCUS_POOL_NAMES=()
INCUS_POOL_PLACES=()
INCUS_POOL_DRIVERS=()
INCUS_POOL_ASKED=()
for entry in "${INCUS_POOLS[@]}"; do
    case "$entry" in
        *=*) pool_name="${entry%%=*}"; pool_place="${entry#*=}" ;;
        *) pool_name=""; pool_place="$entry" ;;
    esac
    if [ -z "$pool_name" ]; then
        [ "${#INCUS_POOL_NAMES[@]}" -eq 0 ] || fail "--incus-pool $entry names no pool; only the first --incus-pool may leave its name out (it is then \"default\"). Write <name>=<place>."
        pool_name="default"
    fi
    case "$pool_name" in
        [a-z]*) ;;
        *) fail "--incus-pool $entry: a pool name starts with a lowercase letter, got '$pool_name'" ;;
    esac
    case "$pool_name" in
        *[!a-z0-9-]*) fail "--incus-pool $entry: a pool name holds only a-z, 0-9 and -, got '$pool_name'" ;;
    esac
    for known in "${INCUS_POOL_NAMES[@]}"; do
        [ "$known" != "$pool_name" ] || fail "--incus-pool names pool '$pool_name' twice"
    done
    case "$pool_place" in
        '') fail "--incus-pool $entry names no place: an existing ZFS pool or dataset, or a directory" ;;
        /*)
            case "$pool_place" in
                *[!A-Za-z0-9._/-]*|*//*|*/|*/./*|*/../*) fail "--incus-pool $entry: '$pool_place' must be a plain absolute path ([A-Za-z0-9._/-])" ;;
            esac
            ;;
        *)
            case "$pool_place" in
                [A-Za-z0-9]*) ;;
                *) fail "--incus-pool $entry: '$pool_place' is neither an absolute path nor a ZFS pool or dataset name" ;;
            esac
            case "$pool_place" in
                *[!A-Za-z0-9._/:-]*|*//*|*/) fail "--incus-pool $entry: '$pool_place' is no ZFS pool or dataset name ([A-Za-z0-9._/:-])" ;;
            esac
            ;;
    esac
    INCUS_POOL_NAMES+=("$pool_name")
    INCUS_POOL_ASKED+=("$pool_place")
    # A path is judged and used as what it resolves to: find does not follow a symlinked start, so a link to a
    # populated tree would read as empty, and Incus would make the pool where the link points.
    case "$pool_place" in
        /*) INCUS_POOL_PLACES+=("$(realpath -m -- "$pool_place")") ;;
        *) INCUS_POOL_PLACES+=("$pool_place") ;;
    esac
done
# Incus guests are instances to Hohenheim, and their kernel isolation lane is the privileged helper the
# instances role installs: asking for a pool asks for the role.
if [ "${#INCUS_POOL_NAMES[@]}" -gt 0 ] && [ "$role_instances" != "true" ]; then
    role_instances="true"
    WITH_DOCKER="yes"
fi

# --incus-images-volume [<pool>=]<GB>, split once: the pool is one this run makes or keeps, so it is judged with them.
INCUS_IMAGES_POOL=""
INCUS_IMAGES_GB=""
if [ -n "$INCUS_IMAGES_RAW" ]; then
    [ "${#INCUS_POOL_NAMES[@]}" -gt 0 ] \
        || fail "--incus-images-volume needs an --incus-pool: its volumes are made on a pool this run makes or keeps"
    case "$INCUS_IMAGES_RAW" in
        *=*) INCUS_IMAGES_POOL="${INCUS_IMAGES_RAW%%=*}"; INCUS_IMAGES_GB="${INCUS_IMAGES_RAW#*=}" ;;
        *) INCUS_IMAGES_POOL="${INCUS_POOL_NAMES[0]}"; INCUS_IMAGES_GB="$INCUS_IMAGES_RAW" ;;
    esac
    case "$INCUS_IMAGES_GB" in
        ''|0*|*[!0-9]*) fail "--incus-images-volume takes whole gigabytes, got '$INCUS_IMAGES_GB'" ;;
    esac
    images_pool_known="no"
    for known in "${INCUS_POOL_NAMES[@]}"; do
        [ "$known" != "$INCUS_IMAGES_POOL" ] || images_pool_known="yes"
    done
    [ "$images_pool_known" = "yes" ] \
        || fail "--incus-images-volume $INCUS_IMAGES_RAW: '$INCUS_IMAGES_POOL' is no --incus-pool of this run (${INCUS_POOL_NAMES[*]})"
fi

# --lan-bridge [<bridge>=]<nic>, split once. Both names are written into the network configuration and into root's
# revert script, so only a plain interface name passes: Hohenheim's lan_parent rule without the colon, which ifupdown
# reads as an alias.
LAN_BRIDGE_NIC=""
LAN_BRIDGE_NAME=""
if [ -n "$LAN_BRIDGE_RAW" ]; then
    case "$LAN_BRIDGE_RAW" in
        *=*) LAN_BRIDGE_NAME="${LAN_BRIDGE_RAW%%=*}"; LAN_BRIDGE_NIC="${LAN_BRIDGE_RAW#*=}" ;;
        *) LAN_BRIDGE_NAME="hhlan0"; LAN_BRIDGE_NIC="$LAN_BRIDGE_RAW" ;;
    esac
    for if_name in "$LAN_BRIDGE_NAME" "$LAN_BRIDGE_NIC"; do
        [[ "$if_name" =~ ^[A-Za-z0-9][A-Za-z0-9_.-]{0,14}$ ]] \
            || fail "--lan-bridge $LAN_BRIDGE_RAW: '$if_name' is not a network interface name (at most 15 of A-Z a-z 0-9 _ . -, the first a letter or digit)"
    done
    [ "$LAN_BRIDGE_NAME" != "$LAN_BRIDGE_NIC" ] \
        || fail "--lan-bridge $LAN_BRIDGE_RAW: the bridge needs a name of its own, not its NIC's"
fi
if [ -n "$LAN_BRIDGE_DNS_NAME" ]; then
    [ -n "$LAN_BRIDGE_RAW" ] || fail "--lan-bridge-dns-name is used only with --lan-bridge"
    [[ "$LAN_BRIDGE_DNS_NAME" =~ ^[A-Za-z0-9]([A-Za-z0-9.-]{0,252})$ ]] \
        || fail "--lan-bridge-dns-name '$LAN_BRIDGE_DNS_NAME' is not a host name (A-Z a-z 0-9 . -)"
fi

# --btrfs-compress <algo[:level]>, judged once and kept as the kernel writes it in /proc/mounts: zstd and zlib without
# a level are its level 3, so a re-run compares like with like.
if [ -n "$BTRFS_COMPRESS" ]; then
    [ "$HELPER_ONLY" = "no" ] || fail "--btrfs-compress is not used with --helper-only: a run that installs the host sets it"
    case "$BTRFS_COMPRESS" in
        zstd|zlib) BTRFS_COMPRESS="$BTRFS_COMPRESS:3" ;;
    esac
    case "$BTRFS_COMPRESS" in
        zstd:[1-9]|zstd:1[0-5]|zlib:[1-9]|lzo) ;;
        *) fail "--btrfs-compress takes zstd:<1-15>, lzo or zlib:<1-9>, got '$BTRFS_COMPRESS'; nothing was changed" ;;
    esac
fi

if [ "$VOLUME_ROOT_GB" != "" ]; then
    case "$VOLUME_ROOT_GB" in
        ''|*[!0-9]*) fail "--volume-root-size takes whole gigabytes, got '$VOLUME_ROOT_GB'" ;;
    esac
fi

if [ -n "$SWAP_SIZE" ]; then
    case "$SWAP_SIZE" in
        [1-9]*[MG]) ;;
        *) fail "--swap takes a size like 2G or 512M, got '$SWAP_SIZE'" ;;
    esac
fi

if [ "$DRY_RUN" = "no" ] && [ "$(id -u)" != "0" ]; then
    fail "This installer must run as root (or use --dry-run)"
fi

export DEBIAN_FRONTEND=noninteractive

# Trailing slashes are dropped once, so every path built from the prefix compares equal to what find and stat print.
PREFIX="${PREFIX%"${PREFIX##*[!/]}"}"
SETTINGS_DIR="$PREFIX/settings"
VOLUME_ROOT_DIR="${VOLUME_ROOT_DIR:-$PREFIX/data/volumes}"
HELPER_DIR="/usr/local/libexec/hohenheim"
HELPER_PATH="$HELPER_DIR/hohenheim-helper"
# --helper-only naming no pool word keeps the ones the installed helper carries: which whole disks a pool may erase is
# root's decision at install, and the server's records do not hold it whole (serial or controller, the fast group), so
# the level command a server's page prints and the deploy runs (deploy-host.sh step 9) never name them. Without this
# every such run wrote a helper whose pools could touch no disk. Naming any pool word replaces all three, as before.
if [ "$HELPER_ONLY" = "yes" ] && [ "${#POOL_DRIVE_SERIALS[@]}" -eq 0 ] && [ "${#POOL_CONTROLLER_ADDRS[@]}" -eq 0 ] \
    && [ -z "$POOL_FAST_VG" ] && [ -f "$HELPER_PATH" ]; then
    # The helper holds them as single-quoted plain words (checked below again, as if given): the quotes go, the words
    # split on blanks.
    read -r -a POOL_DRIVE_SERIALS <<< "$(sed -n "s/^POOL_DRIVES=(\(.*\))\$/\1/p" "$HELPER_PATH" | head -n 1 | tr -d "'")"
    read -r -a POOL_CONTROLLER_ADDRS <<< "$(sed -n "s/^POOL_CONTROLLERS=(\(.*\))\$/\1/p" "$HELPER_PATH" | head -n 1 | tr -d "'")"
    POOL_FAST_VG="$(sed -n "s/^POOL_FAST='\(.*\)'\$/\1/p" "$HELPER_PATH" | head -n 1)"
    if [ "${#POOL_DRIVE_SERIALS[@]}" -gt 0 ] || [ "${#POOL_CONTROLLER_ADDRS[@]}" -gt 0 ] || [ -n "$POOL_FAST_VG" ]; then
        info "the installed helper's pool drives (${POOL_DRIVE_SERIALS[*]-}), controllers (${POOL_CONTROLLER_ADDRS[*]-}) and fast group ($POOL_FAST_VG) are kept"
    fi
fi

# The helper bakes these roots in between single quotes; anything but a plain absolute
# path is refused rather than quoted, because the helper is root code.
for root_dir in "$VOLUME_ROOT_DIR" ${AREA_DIRS[@]+"${AREA_DIRS[@]}"}; do
    case "$root_dir" in
        /*) ;;
        *) fail "'$root_dir' is not an absolute path" ;;
    esac
    case "$root_dir" in
        *[!A-Za-z0-9._/-]*|*//*|*/|*/./*|*/../*) fail "'$root_dir' must be a plain absolute path ([A-Za-z0-9._/-])" ;;
    esac
done
# The pool facts are baked into the helper between single quotes too: plain words only, refused otherwise.
for pool_serial in ${POOL_DRIVE_SERIALS[@]+"${POOL_DRIVE_SERIALS[@]}"}; do
    case "$pool_serial" in
        ''|*[!A-Za-z0-9._-]*) fail "--pool-drive '$pool_serial' is not a plain serial ([A-Za-z0-9._-])" ;;
    esac
done
for pool_controller in ${POOL_CONTROLLER_ADDRS[@]+"${POOL_CONTROLLER_ADDRS[@]}"}; do
    [[ "$pool_controller" =~ ^[0-9a-f]{4}:[0-9a-f]{2}:[0-9a-f]{2}\.[0-7]$ ]] \
        || fail "--pool-controller '$pool_controller' is not a PCI address like 0000:01:00.0"
done
case "$POOL_FAST_VG" in
    *[!A-Za-z0-9_.-]*|-*) fail "--pool-fast '$POOL_FAST_VG' is not a plain volume group name" ;;
esac
# A server whose drives a disk pool may use gets the pool's tools: the base packages step installs them while one of
# them is missing (ServerPrograms' POOL step).
POOL_MISSING="no"
if [ "${#POOL_DRIVE_SERIALS[@]}" -gt 0 ] || [ "${#POOL_CONTROLLER_ADDRS[@]}" -gt 0 ]; then
    for pool_command in $(step_commands pool); do
        command -v "$pool_command" >/dev/null 2>&1 || POOL_MISSING="yes"
    done
fi

# The filesystem a path lies on, as the mount table names it (ext4, btrfs, zfs): stat -f names a filesystem by its
# magic number, which ext2, ext3 and ext4 share, so it said "ext2/ext3" of an ext4 root (R13 N1).
fs_type() {
    findmnt -n -o FSTYPE --target "$1" 2>/dev/null || stat -f -c %T "$1" 2>/dev/null || true
}

# A volume root given without a loop file to make there must be a real btrfs or ZFS filesystem mounted at it
# BEFORE anything changes: a plain folder there gives every app folder no size limit and no snapshot.
if [ "$HELPER_ONLY" = "no" ] && [ "$VOLUME_ROOT_GIVEN" = "yes" ] && [ -z "$VOLUME_ROOT_GB" ]; then
    root_type="$(fs_type "$VOLUME_ROOT_DIR")"
    if ! mountpoint -q "$VOLUME_ROOT_DIR" 2>/dev/null || { [ "$root_type" != btrfs ] && [ "$root_type" != zfs ]; }; then
        fail "--volume-root $VOLUME_ROOT_DIR is not a mounted btrfs or ZFS filesystem (found: ${root_type:-nothing there}$(mountpoint -q "$VOLUME_ROOT_DIR" 2>/dev/null || [ -z "$root_type" ] || printf ', the filesystem of a folder that is no mount point')). Nothing was changed. Make a btrfs filesystem on a spare partition or disk and mount it there first (mkfs.btrfs /dev/<partition>, an fstab line, mount $VOLUME_ROOT_DIR), then run this again; or add --volume-root-size <GB> to make a loop file there instead, for trying Hohenheim out."
    fi
fi
# A further storage area must be a filesystem mounted at it whose kind Hohenheim drives, and lie neither in nor over
# the volume root or another area: the helper decides a path's root by where it lies.
# Set when an XFS area's xfs_quota is missing: the base packages step installs xfsprogs.
XFS_MISSING="no"
for area_dir in ${AREA_DIRS[@]+"${AREA_DIRS[@]}"}; do
    for other in "$VOLUME_ROOT_DIR" ${AREA_DIRS[@]+"${AREA_DIRS[@]}"}; do
        [ "$other" != "$area_dir" ] || [ "$other" = "$VOLUME_ROOT_DIR" ] || continue
        case "$area_dir/" in
            "$other"/*) fail "--area $area_dir lies in or at $other; nothing was changed. Name the mount point of a filesystem of its own." ;;
        esac
        case "$other/" in
            "$area_dir"/*) fail "--area $area_dir lies over $other; nothing was changed. Name the mount point of a filesystem of its own." ;;
        esac
    done
    area_type="$(fs_type "$area_dir")"
    area_options="$(findmnt -n -o OPTIONS --target "$area_dir" 2>/dev/null || true)"
    if ! mountpoint -q "$area_dir" 2>/dev/null; then
        fail "--area $area_dir is no mount point (found: ${area_type:-nothing there}); nothing was changed. Mount an XFS filesystem with prjquota there first (mkfs.xfs /dev/<partition>, an fstab line with prjquota, mount $area_dir), then run this again."
    fi
    case "$area_type" in
        btrfs|zfs) ;;
        xfs)
            case ",$area_options," in
                *,prjquota,*|*,pquota,*) ;;
                *) fail "--area $area_dir is XFS mounted without prjquota (options: $area_options); nothing was changed. Add prjquota to its fstab line and mount it again, then run this again." ;;
            esac
            command -v xfs_quota >/dev/null 2>&1 || XFS_MISSING="yes"
            ;;
        *) fail "--area $area_dir is a $area_type filesystem, which keeps no folder with a size limit; nothing was changed. Mount XFS with prjquota, btrfs or ZFS there." ;;
    esac
done

JAR_TARGET="$PREFIX/hohenheim-server.jar"
CDS_ARCHIVE="$PREFIX/hohenheim-server.jsa"
UNIT_PATH="/etc/systemd/system/${SERVICE_NAME}.service"

printf 'Hohenheim host installer%s\n' "$([ "$DRY_RUN" = yes ] && printf ' (dry run)' || true)"
info "prefix=$PREFIX user=$SERVICE_USER panel port=$PANEL_PORT"
info "roles: proxy=$role_proxy dns=$role_dns firewall=$role_firewall stacks=$role_stacks databases=$role_databases instances=$role_instances"

# --helper-only skips straight to the helper of section 7: the host is installed already, and its jar was
# upgraded past the helper it has.
if [ "$HELPER_ONLY" = "no" ]; then

# --- 1. host preflight ------------------------------------------------------

# Prints the first java binary whose feature version is at least JAVA_MAJOR.
find_java() {
    local candidate version
    for candidate in "$(command -v java || true)" \
        /opt/java/current/bin/java \
        /usr/lib/jvm/temurin-"$JAVA_MAJOR"-jre-*/bin/java \
        /usr/lib/jvm/temurin-"$JAVA_MAJOR"-jdk-*/bin/java \
        /usr/lib/jvm/java-"$JAVA_MAJOR"-openjdk-*/bin/java; do
        [ -x "$candidate" ] || continue
        version="$("$candidate" -version 2>&1 | head -1 | sed -n 's/.*version "\([0-9]*\).*/\1/p')"
        [ -n "$version" ] || continue
        [ "$version" -ge "$JAVA_MAJOR" ] 2>/dev/null || continue
        printf '%s' "$candidate"
        return 0
    done
    return 1
}

step "Host preflight"
OS_ID="unknown"
OS_MAJOR=""
if [ -r /etc/os-release ]; then
    . /etc/os-release
    info "os: ${PRETTY_NAME:-unknown}"
    CODENAME="${VERSION_CODENAME:-bookworm}"
    OS_ID="${ID:-unknown}"
    OS_MAJOR="${VERSION_ID:-}"; OS_MAJOR="${OS_MAJOR%%.*}"
    if [ "$OS_ID" != "debian" ]; then
        info "WARNING: this installer targets Debian; '$OS_ID' is untested"
    fi
else
    CODENAME="bookworm"
    info "WARNING: no /etc/os-release; assuming Debian $CODENAME"
fi
command -v systemctl >/dev/null 2>&1 || info "WARNING: no systemctl found; the unit will not start"

# Every package the package steps below install, decided ONCE here: the archived-release
# refusal reads the same answers the steps act on.
# A base package is missing while one of its commands is -- the COMMAND decides, because a
# package name can be transitional (dnsutils became bind9-dnsutils) and would reinstall on
# every run. Every package of PROGRAM_PACKAGES is a program Hohenheim declares in
# be.elevenways.hohenheim.server.host.ServerPrograms; ServerProgramsDriftTest binds the two both ways.
BASE_MISSING=""
for entry in $PROGRAM_PACKAGES; do
    [ "${entry%%:*}" = base ] || continue
    pkg="${entry#*:}"
    pkg="${pkg%:*}"
    cmd="${entry##*:}"
    command -v "$cmd" >/dev/null 2>&1 && continue
    case " $BASE_MISSING " in
        *" $pkg "*) ;;
        *) BASE_MISSING="$BASE_MISSING $pkg" ;;
    esac
done
dpkg -s ca-certificates >/dev/null 2>&1 || BASE_MISSING="$BASE_MISSING ca-certificates"
JAVA_BIN="$(find_java || true)"
DOCKER_MISSING="no"
if [ "$WITH_DOCKER" = "yes" ] && ! command -v docker >/dev/null 2>&1; then
    DOCKER_MISSING="yes"
fi
BTRFS_MISSING="no"
if { [ -n "$VOLUME_ROOT_GB" ] || [ "$(fs_type "$VOLUME_ROOT_DIR")" = btrfs ]; } \
        && ! dpkg -s "$(step_packages btrfs)" >/dev/null 2>&1; then
    BTRFS_MISSING="yes"
fi

# Whether this machine's Incus already holds pool $1; false while Incus is not installed.
incus_pool_exists() {
    command -v incus >/dev/null 2>&1 && incus storage show "$1" >/dev/null 2>&1
}
# Whether this machine's Incus daemon answers an authenticated read within 30 s.
incus_answers() {
    timeout 30 incus query /1.0 >/dev/null 2>&1
}
# The nearest existing directory at or above $1, whose filesystem a place not made yet will be on.
existing_ancestor() {
    local at="$1"
    while [ ! -e "$at" ] && [ "$at" != "/" ]; do
        at="$(dirname "$at")"
    done
    printf '%s' "$at"
}
INCUS_MISSING="no"
if [ "${#INCUS_POOL_NAMES[@]}" -gt 0 ] && ! command -v incus >/dev/null 2>&1; then
    INCUS_MISSING="yes"
fi
# AIDEV-NOTE: an installed Incus whose daemon does not answer is started BEFORE anything is judged: every judgement
# below asks the daemon, and a silent one would read as "no pool yet" and plan a pool over one that exists. A service
# that runs and still does not answer is refused, as is a daemon that does not answer once started. A dry run cannot
# start it, so it says the pools are judged once a real run has started it.
INCUS_UNJUDGED="no"
if [ "${#INCUS_POOL_NAMES[@]}" -gt 0 ] && [ "$INCUS_MISSING" = "no" ] && ! incus_answers; then
    if systemctl is-active --quiet incus.service 2>/dev/null; then
        fail "Incus is installed and incus.service runs, but its daemon does not answer (incus query /1.0); nothing was changed. See: journalctl -u incus -n 80"
    elif [ "$DRY_RUN" = "yes" ]; then
        run systemctl start incus.socket incus.service
        info "Incus is installed but its daemon does not answer: a real run starts it here and judges its pools once it answers"
        INCUS_UNJUDGED="yes"
    else
        info "Incus is installed but its daemon does not answer: starting it before anything is judged"
        systemctl start incus.socket incus.service \
            || fail "Incus is installed but its daemon does not answer, and systemctl could not start it; nothing else was changed. See: journalctl -u incus -n 80"
        # Only the answer below is the verdict: waitready's own failure is said there, in words.
        incus admin waitready --timeout=60 >/dev/null 2>&1 || true
        incus_answers \
            || fail "Incus is installed but its daemon still does not answer after it was started (incus query /1.0); nothing else was changed. See: journalctl -u incus -n 80"
    fi
fi
# AIDEV-NOTE: each pool is judged here, before anything changes, on its RESOLVED place: its driver follows from that
# place. A pool Incus holds already is kept only when it lies on that place with that driver (section 5b never
# touches it, which is what makes a re-run safe for a pool with guests); one elsewhere, or one whose source Incus does
# not say, is refused, never warned about. A place for a pool to make that holds anything is refused, because Incus
# makes the pool over it.
for i in "${!INCUS_POOL_NAMES[@]}"; do
    pool_name="${INCUS_POOL_NAMES[$i]}"
    pool_place="${INCUS_POOL_PLACES[$i]}"
    pool_asked="${INCUS_POOL_ASKED[$i]}"
    pool_said="$pool_place"
    [ "$pool_asked" = "$pool_place" ] || pool_said="$pool_place (resolved from $pool_asked)"
    if [ "$INCUS_UNJUDGED" = "yes" ]; then
        INCUS_POOL_DRIVERS+=("unjudged")
        continue
    fi
    case "$pool_place" in
        /*) [ "$(fs_type "$(existing_ancestor "$pool_place")")" = btrfs ] && pool_driver="btrfs" || pool_driver="dir" ;;
        *) pool_driver="zfs" ;;
    esac
    if incus_pool_exists "$pool_name"; then
        found_source="$(incus storage get "$pool_name" source 2>/dev/null)" || found_source=""
        found_driver="$(incus storage list --format csv --columns nD 2>/dev/null \
            | awk -F, -v n="$pool_name" '$1 == n {print $2}')" || found_driver=""
        [ -n "$found_source" ] && [ -n "$found_driver" ] \
            || fail "--incus-pool $pool_name=$pool_asked: this Incus has pool $pool_name but did not say its source and driver; nothing was changed. See: incus storage show $pool_name"
        [ "$found_source" = "$pool_place" ] \
            || fail "--incus-pool $pool_name=$pool_asked: this Incus already has pool $pool_name on $found_source ($found_driver), not on $pool_said; nothing was changed. An existing pool is never moved or made again: name the place it lies on, or another pool name."
        [ "$found_driver" = "$pool_driver" ] \
            || fail "--incus-pool $pool_name=$pool_asked: this Incus already has pool $pool_name on $found_source as a $found_driver pool, and that place makes a $pool_driver pool; nothing was changed. An existing pool is never made again: name another pool name, or remove the pool first."
        INCUS_POOL_DRIVERS+=("kept")
        continue
    fi
    case "$pool_place" in
        /*)
            if [ "$pool_driver" = btrfs ]; then
                # A subvolume's root is inode 256 on btrfs; a plain directory there would give the pool no
                # snapshot of its own, so it is refused rather than used.
                if [ -e "$pool_place" ] && [ "$(stat -c %i "$pool_place" 2>/dev/null)" != 256 ]; then
                    fail "--incus-pool $pool_name=$pool_said is a directory on btrfs but no subvolume; nothing was changed. Remove it (rmdir $pool_place) so this script makes a subvolume there, or name another place."
                fi
                [ -e "$pool_place" ] || dpkg -s "$(step_packages btrfs)" >/dev/null 2>&1 || BTRFS_MISSING="yes"
            fi
            if [ -e "$pool_place" ]; then
                [ -d "$pool_place" ] || fail "--incus-pool $pool_name=$pool_said is not a directory; nothing was changed."
                [ -z "$(find "$pool_place" -mindepth 1 -maxdepth 1 -print -quit 2>/dev/null)" ] \
                    || fail "--incus-pool $pool_name=$pool_said is not empty; nothing was changed. Incus makes a pool only on an empty place: name an empty or absent directory."
            fi
            ;;
        *)
            command -v zpool >/dev/null 2>&1 \
                || fail "--incus-pool $pool_name=$pool_place names a ZFS pool or dataset, but this machine has no ZFS tools; nothing was changed. Install zfsutils-linux and import the pool, or name a directory."
            zpool list -H -o name "${pool_place%%/*}" >/dev/null 2>&1 \
                || fail "--incus-pool $pool_name=$pool_place: ZFS pool ${pool_place%%/*} is not imported on this machine; nothing was changed. Import it (zpool import ${pool_place%%/*}) and run this again."
            if zfs list -H -o name "$pool_place" >/dev/null 2>&1 \
                    && [ "$(zfs list -H -o name -r -d 1 "$pool_place" | wc -l)" -gt 1 ]; then
                fail "--incus-pool $pool_name=$pool_place holds datasets already; nothing was changed. Incus makes a pool only on an empty dataset: name a new one (such as $pool_place/incus), which Incus creates."
            fi
            ;;
    esac
    INCUS_POOL_DRIVERS+=("$pool_driver")
done
TO_INSTALL="$BASE_MISSING"
[ -n "$JAVA_BIN" ] || TO_INSTALL="$TO_INSTALL temurin-$JAVA_MAJOR-jre"
[ "$DOCKER_MISSING" = "no" ] || TO_INSTALL="$TO_INSTALL $(step_packages docker)"
[ "$BTRFS_MISSING" = "no" ] || TO_INSTALL="$TO_INSTALL $(step_packages btrfs)"
[ "$INCUS_MISSING" = "no" ] || TO_INSTALL="$TO_INSTALL $(step_packages incus)"
[ "$XFS_MISSING" = "no" ] || TO_INSTALL="$TO_INSTALL $(step_packages xfs)"
[ "$POOL_MISSING" = "no" ] || TO_INSTALL="$TO_INSTALL $(step_packages pool)"

# AIDEV-NOTE: a Debian release past its long-term support is ARCHIVED: its indexes still
# load, but the security pool no longer serves the packages they name, so an apt-get
# install fails halfway through a run (seen on starfleet, Debian 11, 2026-10-14: gnupg
# 404). The installer never rewrites the host's apt sources to archive.debian.org: that
# silently puts a host on a release without security updates. It refuses, before any
# change, when it would have to install something; a host whose packages are all
# present runs on with a warning. Raise DEBIAN_OLDEST_SUPPORTED when Debian 12's LTS
# ends (2028-06-30).
DEBIAN_OLDEST_SUPPORTED="12"
if [ "$OS_ID" = "debian" ] && [ -n "$OS_MAJOR" ] && [ "$OS_MAJOR" -lt "$DEBIAN_OLDEST_SUPPORTED" ] 2>/dev/null; then
    if [ -n "$TO_INSTALL" ]; then
        fail "Debian $OS_MAJOR ($CODENAME) is past its long-term support and archived: its security pool no longer serves the packages apt would fetch, so installing$TO_INSTALL would fail halfway. Nothing was changed. Upgrade the host to Debian $DEBIAN_OLDEST_SUPPORTED or later and re-run, or install$TO_INSTALL yourself and re-run."
    fi
    info "WARNING: Debian $OS_MAJOR ($CODENAME) is past its long-term support and gets no security updates; every package this installer needs is present, so it installs none. Upgrade the host to Debian $DEBIAN_OLDEST_SUPPORTED or later."
fi

# THE directories this install owns, each as <mode>:<path>; whether a run makes one or finds one (a mount's root
# among them), it ends as the service user's with that mode. The volume root is not one: it stays root's (section 8).
OWNED_DIRS=("0711:$PREFIX" "0750:$PREFIX/data" "0750:$PREFIX/public" "0750:$PREFIX/logs" "0750:$PREFIX/tmp"
    "0700:$SETTINGS_DIR" "0750:/var/log/hohenheim")
VOLUME_IMAGE="$PREFIX/volumes.btrfs"
FOUND_DIRS=()
# The service user's ids as this run compares owners with; empty before the user exists. A dry run as another user
# cannot see a service user's files, so INSTALL_HOST_DRY_RUN_SERVICE_UID stands in for its uid there, only there.
service_ids() {
    SERVICE_UID="$(id -u "$SERVICE_USER" 2>/dev/null || true)"
    SERVICE_GID="$(id -g "$SERVICE_USER" 2>/dev/null || true)"
    if [ "$DRY_RUN" = "yes" ] && [ -n "${INSTALL_HOST_DRY_RUN_SERVICE_UID:-}" ]; then
        SERVICE_UID="$INSTALL_HOST_DRY_RUN_SERVICE_UID"
        SERVICE_GID="$(id -g "$SERVICE_UID" 2>/dev/null || true)"
    fi
}
service_ids
# Whether $1 is one of OWNED_DIRS.
owned_dir() {
    local entry
    for entry in "${OWNED_DIRS[@]}"; do
        [ "${entry#*:}" != "$1" ] || return 0
    done
    return 1
}
# A found directory is re-owned itself, never what it holds: one holding anything of another owner (an earlier
# install's data) is refused here, before anything changes. Its own owned directories, the volume root, the loop
# image and a mount's lost+found are the install's or the filesystem's, never foreign.
for entry in "${OWNED_DIRS[@]}"; do
    dir="${entry#*:}"
    [ "$dir" != "$VOLUME_ROOT_DIR" ] || fail "--volume-root $VOLUME_ROOT_DIR is a directory this installer gives to $SERVICE_USER; the volume root stays root's. Nothing was changed. Name a directory of its own, such as $PREFIX/data/volumes."
    [ ! -d "$dir" ] || FOUND_DIRS+=("$dir")
    [ -d "$dir" ] && [ "$(stat -L -c %u "$dir")" != "$SERVICE_UID" ] || continue
    foreign=""
    while IFS= read -r found; do
        path="${found#* }"
        if [ "${found%% *}" = "$SERVICE_UID" ] || owned_dir "$path" || [ "$path" = "$VOLUME_ROOT_DIR" ] \
                || [ "$path" = "$VOLUME_IMAGE" ] || [ "${path##*/}" = "lost+found" ]; then
            continue
        fi
        foreign="$foreign
     $path (owner $(stat -c %U "$path"))"
    done < <(find -H "$dir" -mindepth 1 -maxdepth 1 -printf '%U %p\n')
    [ -z "$foreign" ] || fail "$dir exists, is not $SERVICE_USER's ($(stat -L -c '%U:%G %a' "$dir")) and holds what another owner left:$foreign
   This installer would re-own $dir itself only, never what is in it. Nothing was changed. If it is this host's own earlier install, you may give all of it over yourself (chown -R $SERVICE_USER:$SERVICE_USER $dir, which re-owns everything in it); otherwise move it aside. Then run this again."
done

# Reports the codename an apt repository actually publishes, falling back to
# bookworm when a fresh Debian release has no suite there yet.
repo_codename() {
    local base="$1" want="$2"
    if curl -fsI "$base/dists/$want/Release" >/dev/null 2>&1; then
        printf '%s' "$want"
    else
        printf 'bookworm'
    fi
}

# The primary key fingerprint of the OpenPGP key file $1, empty when gpg cannot read it.
key_fingerprint() {
    gpg --batch --show-keys --with-colons "$1" 2>/dev/null | awk -F: '$1 == "fpr" {print $10; exit}'
}

# AIDEV-NOTE: the LAN bridge is judged here, before anything changes, and made in section 2b ON THIS MACHINE at install
# time: the running server never makes or edits a host bridge (IncusLanParent), because moving a server's own address
# from afar can cut it off. Only Debian's ifupdown configuration is rewritten, every file ifupdown reads that names the
# NIC (its iface stanzas, its auto and allow- lines), and only the stanza headers are renamed: a stanza depending on
# the NIC (VLAN, bond, a mapping) or an option or command naming it is refused in words, since moving it would change
# what it does and leaving it would point it at a bridge port. A NIC another network manager configures is refused in
# words. INSTALL_HOST_DRY_RUN_NETWORK_DIR and INSTALL_HOST_DRY_RUN_SYS_NET stand in for /etc/network and
# /sys/class/net in a dry run only, for install-host.test.sh.
NETWORK_DIR="/etc/network"
SYS_NET="/sys/class/net"
if [ "$DRY_RUN" = "yes" ]; then
    NETWORK_DIR="${INSTALL_HOST_DRY_RUN_NETWORK_DIR:-$NETWORK_DIR}"
    SYS_NET="${INSTALL_HOST_DRY_RUN_SYS_NET:-$SYS_NET}"
fi
LAN_BRIDGE_DIR="$NETWORK_DIR/hohenheim-lan-bridge"
LAN_BRIDGE_STATE="none"
LAN_BRIDGE_FILE=""
LAN_BRIDGE_FILES=()
LAN_BRIDGE_ADDRESSES=()
LAN_BRIDGE_GATEWAYS=()

# A path an ifupdown file names, in this run's network folder: relative ones are read from /etc/network.
ifupdown_path() {
    case "$1" in
        /etc/network/*) printf '%s' "$NETWORK_DIR/${1#/etc/network/}" ;;
        /*) printf '%s' "$1" ;;
        *) printf '%s' "$NETWORK_DIR/$1" ;;
    esac
}

# Every file ifupdown reads from $1 on, following source and source-directory, each once, one per line; call it in a
# subshell with IFUPDOWN_SEEN=" ".
ifupdown_walk() {
    local file="$1" kind pattern path
    [ -f "$file" ] || return 0
    case "$IFUPDOWN_SEEN" in *" $file "*) return 0 ;; esac
    IFUPDOWN_SEEN="$IFUPDOWN_SEEN$file "
    printf '%s\n' "$file"
    while read -r kind pattern _; do
        case "$kind" in
            source)
                for path in $(ifupdown_path "$pattern"); do
                    ifupdown_walk "$path"
                done ;;
            source-directory)
                for path in "$(ifupdown_path "$pattern")"/*; do
                    # run-parts names only: what ifupdown itself reads from a source-directory.
                    case "${path##*/}" in *[!A-Za-z0-9_-]*) continue ;; esac
                    ifupdown_walk "$path"
                done ;;
        esac
    done < "$file"
}

# Of the files named after $1, those with a line whose first word matches the awk pattern $2 and whose second word (an
# iface) or any later word (auto, allow-) is the interface $1; one per line.
ifupdown_files_naming() {
    local name="$1" pattern="$2" file
    shift 2
    for file in "$@"; do
        if awk -v name="$name" -v pattern="$pattern" '
                $1 ~ pattern && $1 == "iface" && $2 == name {found = 1}
                $1 ~ pattern && $1 != "iface" {for (i = 2; i <= NF; i++) if ($i == name) found = 1}
                END {exit !found}' "$file"; then
            printf '%s\n' "$file"
        fi
    done
}

# The first line of the files named after $1 that depends on NIC $1 beyond its own iface headers and its auto and
# allow- lines (a VLAN, bond or bridge stanza, a mapping, or an option or command naming it), as file:line: text.
lan_bridge_dependent() {
    local nic="$1"
    shift
    awk -v nic="$nic" '
        function opens(word) {
            return word == "iface" || word == "auto" || word ~ /^allow-/ || word == "mapping" || word == "source" \
                || word == "source-directory" || word == "rename"
        }
        function names(line,    words, count, i) {
            count = split(line, words, /[^A-Za-z0-9_.:@-]+/)
            for (i = 1; i <= count; i++) {
                if (words[i] == nic || index(words[i], nic ".") == 1 || index(words[i], nic ":") == 1 \
                        || index(words[i], nic "@") == 1) return 1
            }
            return 0
        }
        $1 ~ /^#/ || NF == 0 { next }
        $1 == "iface" && $2 == nic { next }
        $1 == "auto" || $1 ~ /^allow-/ {
            rest = ""
            for (i = 2; i <= NF; i++) if ($i != nic) rest = rest " " $i
            if (names(rest)) { print FILENAME ":" FNR ": " $0; exit }
            next
        }
        names($0) { print FILENAME ":" FNR ": " $0; exit }
    ' "$@"
}

# The ifupdown file on stdin with NIC $1's stanzas moved onto bridge $2 that holds it and keeps MAC $3: each iface
# header of the NIC becomes the bridge's and keeps every option as written (addresses, gateway, routes, dns-*); the NIC
# leaves its auto and allow- lines, and the bridge is auto. Everything else stays as it was written.
lan_bridge_config() {
    awk -v nic="$1" -v br="$2" -v mac="$3" '
        $1 == "auto" || $1 ~ /^allow-/ {
            dropped = 0
            kept = $1
            for (i = 2; i <= NF; i++) {
                if ($i == nic) dropped = 1; else kept = kept " " $i
            }
            if (!dropped) print; else if (kept != $1) print kept
            next
        }
        $1 == "iface" && $2 == nic {
            if (!made) print "auto " br
            match($0, /^[ \t]*/)
            line = substr($0, 1, RLENGTH) "iface " br
            for (i = 3; i <= NF; i++) line = line " " $i
            print line
            if (!made) {
                print "    # install-host.sh --lan-bridge: this bridge holds " nic " and keeps its MAC address"
                print "    pre-up ip link show dev " br " >/dev/null 2>&1 || ip link add name " br " address " mac " type bridge"
                print "    pre-up ip link set dev " nic " master " br " up"
                print "    post-down ip link del dev " br " 2>/dev/null || true"
                made = 1
            }
            next
        }
        { print }
    '
}

# The host of this machine's first apt source (deb.debian.org when none is found): the name the resolver must answer for.
apt_source_host() {
    local host
    host="$(cat /etc/apt/sources.list.d/*.sources 2>/dev/null \
        | awk 'tolower($1) == "uris:" {for (i = 2; i <= NF; i++) if ($i ~ /^https?:\/\//) {print $i; exit}}')"
    [ -n "$host" ] || host="$(awk '$1 == "deb" {for (i = 2; i <= NF; i++) if ($i ~ /^https?:\/\//) {print $i; exit}}' \
        /etc/apt/sources.list 2>/dev/null)"
    host="${host#*://}"
    host="${host%%/*}"
    host="${host%%:*}"
    [[ "$host" =~ ^[A-Za-z0-9][A-Za-z0-9.-]*$ ]] || host="deb.debian.org"
    printf '%s' "$host"
}

if [ -n "$LAN_BRIDGE_NIC" ]; then
    lan_nic="$LAN_BRIDGE_NIC"
    lan_br="$LAN_BRIDGE_NAME"
    mapfile -t lan_files < <(IFUPDOWN_SEEN=" "; ifupdown_walk "$NETWORK_DIR/interfaces")
    bridge_files="$(ifupdown_files_naming "$lan_br" '^iface$' ${lan_files[@]+"${lan_files[@]}"})"
    if [ -e "$LAN_BRIDGE_DIR/armed" ]; then
        # An earlier run armed a revert that is neither confirmed nor put back: 2b confirms it or says it is pending.
        LAN_BRIDGE_STATE="pending"
    elif [ -d "$SYS_NET/$lan_br/bridge" ] && [ -e "$SYS_NET/$lan_br/brif/$lan_nic" ] && [ -n "$bridge_files" ]; then
        LAN_BRIDGE_STATE="there"
        LAN_BRIDGE_FILE="${bridge_files%%$'\n'*}"
    else
        if [ -e "$SYS_NET/$lan_br" ]; then
            if [ ! -d "$SYS_NET/$lan_br/bridge" ]; then
                fail "--lan-bridge: this machine has an interface named $lan_br already, which is no bridge; nothing was changed. Name another bridge: --lan-bridge <bridge>=$lan_nic"
            elif [ -e "$SYS_NET/$lan_br/brif/$lan_nic" ]; then
                fail "--lan-bridge: bridge $lan_br holds $lan_nic already, but no ifupdown file defines $lan_br (it was made by hand or by another tool, and does not come back after a restart); nothing was changed. Take it down (ip link del dev $lan_br) and run this again, or name another bridge: --lan-bridge <bridge>=$lan_nic"
            else
                fail "--lan-bridge: this machine has a bridge named $lan_br already, which does not hold $lan_nic; nothing was changed. Name another bridge: --lan-bridge <bridge>=$lan_nic"
            fi
        fi
        [ -z "$bridge_files" ] \
            || fail "--lan-bridge: ${bridge_files//$'\n'/ } defines $lan_br, but no bridge $lan_br holding $lan_nic is up; nothing was changed. A run stopped halfway keeps each file it changed, as it was, in $LAN_BRIDGE_DIR: put them back (or bring the bridge up: ifup $lan_br), then run this again."
        [ -e "$SYS_NET/$lan_nic" ] \
            || fail "--lan-bridge: this machine has no network interface $lan_nic; nothing was changed. ip -br link lists the ones it has."
        [ ! -d "$SYS_NET/$lan_nic/bridge" ] \
            || fail "--lan-bridge: $lan_nic is a bridge itself; nothing was changed. Guests join it as it is: name $lan_nic as the Incus server's lan_parent."
        if [ -e "$SYS_NET/$lan_nic/master" ]; then
            fail "--lan-bridge: $lan_nic is a port of $(basename "$(readlink -f "$SYS_NET/$lan_nic/master")") already; nothing was changed. Name that bridge as the Incus server's lan_parent instead."
        fi
        if systemctl is-active --quiet NetworkManager 2>/dev/null; then
            nm_state="$(nmcli -t -f DEVICE,STATE device status 2>/dev/null | awk -F: -v n="$lan_nic" '$1 == n {print $2}')"
            if [ -n "$nm_state" ] && [ "$nm_state" != "unmanaged" ]; then
                fail "--lan-bridge: NetworkManager configures $lan_nic (state $nm_state), and this installer changes only Debian's ifupdown configuration; nothing was changed. Make the bridge in NetworkManager (nmcli connection add type bridge ifname $lan_br, then $lan_nic as its port) and name it as the Incus server's lan_parent, or hand $lan_nic to ifupdown and run this again."
            fi
        fi
        if systemctl is-active --quiet systemd-networkd 2>/dev/null; then
            networkd_setup="$(networkctl list --no-legend --no-pager "$lan_nic" 2>/dev/null | awk '{print $5; exit}')"
            if [ -n "$networkd_setup" ] && [ "$networkd_setup" != "unmanaged" ]; then
                fail "--lan-bridge: systemd-networkd configures $lan_nic (setup $networkd_setup; networkctl status $lan_nic), and this installer changes only Debian's ifupdown configuration; nothing was changed. Make the bridge with systemd-networkd (a .netdev of Kind=bridge, $lan_nic's .network naming Bridge=$lan_br, its addresses in the bridge's .network) and name it as the Incus server's lan_parent, or hand $lan_nic to ifupdown and run this again."
            fi
        fi
        command -v ifup >/dev/null 2>&1 && command -v ifdown >/dev/null 2>&1 \
            || fail "--lan-bridge: this machine has no ifupdown (ifup, ifdown), the network configuration this installer changes; nothing was changed."
        nic_files="$(ifupdown_files_naming "$lan_nic" '^iface$' ${lan_files[@]+"${lan_files[@]}"})"
        [ -n "$nic_files" ] \
            || fail "--lan-bridge: no ifupdown stanza configures $lan_nic (iface $lan_nic ... in $NETWORK_DIR/interfaces or a file it sources); nothing was changed. This installer moves a NIC's configuration as ifupdown holds it."
        [ "$(printf '%s\n' "$nic_files" | wc -l)" -eq 1 ] \
            || fail "--lan-bridge: more than one file configures $lan_nic (${nic_files//$'\n'/ }); nothing was changed. Keep its stanzas in one file and run this again."
        LAN_BRIDGE_FILE="$nic_files"
        dependent="$(lan_bridge_dependent "$lan_nic" "${lan_files[@]}")"
        [ -z "$dependent" ] \
            || fail "--lan-bridge: $dependent depends on $lan_nic itself; nothing was changed. A VLAN, bond or other stanza on $lan_nic, or an option or command naming it, would be left on a port of the bridge: move it onto the bridge by hand (or name \$IFACE in a command), then run this again."
        # dns-* options take effect only through resolvconf: without it the bridge would carry settings nothing applies.
        if awk -v nic="$lan_nic" '$1 == "iface" {inside = ($2 == nic)} inside && $1 ~ /^dns-/ {found = 1} END {exit !found}' \
                "$LAN_BRIDGE_FILE" && ! command -v resolvconf >/dev/null 2>&1; then
            fail "--lan-bridge: $LAN_BRIDGE_FILE gives $lan_nic dns-* options, which take effect only through resolvconf, and this machine has no resolvconf; nothing was changed. Install resolvconf (apt-get install resolvconf), or remove the dns-* lines when /etc/resolv.conf holds the name servers, then run this again."
        fi
        mapfile -t LAN_BRIDGE_FILES < <({ printf '%s\n' "$LAN_BRIDGE_FILE"
            ifupdown_files_naming "$lan_nic" '^(auto|allow-)' "${lan_files[@]}"; } | awk '!seen[$0]++')
        for lan_file in "${LAN_BRIDGE_FILES[@]}"; do
            case "$lan_file" in
                *[!A-Za-z0-9._/-]*) fail "--lan-bridge: $lan_file is no plain file name ([A-Za-z0-9._/-]); nothing was changed." ;;
            esac
        done
        # What confirms the bridge: every global address the NIC holds now (IPv4, and IPv6 but for temporary ones), each
        # of its default gateways resolving through it, and the resolver answering.
        read -r -a LAN_BRIDGE_ADDRESSES <<< "$(ip -o addr show dev "$lan_nic" scope global 2>/dev/null \
            | awk '$0 !~ / temporary/ {printf "%s ", $4}')"
        for family in -4 -6; do
            gateway="$(ip "$family" route show default dev "$lan_nic" 2>/dev/null \
                | awk '{for (i = 1; i < NF; i++) if ($i == "via") {print $(i + 1); exit}}')"
            [ -z "$gateway" ] || LAN_BRIDGE_GATEWAYS+=("$gateway")
        done
        [ "${#LAN_BRIDGE_ADDRESSES[@]}" -gt 0 ] || [ "${#LAN_BRIDGE_GATEWAYS[@]}" -gt 0 ] \
            || fail "--lan-bridge: $lan_nic holds no global address and has no default route, so nothing could confirm the bridge works; nothing was changed. Bring $lan_nic up with its address first."
        for lan_value in ${LAN_BRIDGE_ADDRESSES[@]+"${LAN_BRIDGE_ADDRESSES[@]}"} \
                ${LAN_BRIDGE_GATEWAYS[@]+"${LAN_BRIDGE_GATEWAYS[@]}"}; do
            [[ "$lan_value" =~ ^[0-9A-Fa-f.:/%a-z]+$ ]] \
                || fail "--lan-bridge: $lan_nic's address or gateway '$lan_value' is not one this installer reads; nothing was changed."
        done
        [ -n "$LAN_BRIDGE_DNS_NAME" ] || LAN_BRIDGE_DNS_NAME="$(apt_source_host)"
        if [ "$DRY_RUN" != "yes" ] && ! getent ahosts "$LAN_BRIDGE_DNS_NAME" >/dev/null 2>&1; then
            fail "--lan-bridge: the system resolver does not answer for $LAN_BRIDGE_DNS_NAME now, so it could not confirm the bridge either; nothing was changed. Name a host it answers for: --lan-bridge-dns-name <name>."
        fi
        LAN_BRIDGE_STATE="make"
    fi
fi

# --- 2. base packages -------------------------------------------------------

step "Base packages"
if [ -n "$BASE_MISSING" ]; then
    info "installing:$BASE_MISSING"
    run apt-get update -qq
    run apt-get install -y -qq $BASE_MISSING
else
    skip "all base packages present"
fi
if [ "$XFS_MISSING" = "yes" ]; then
    info "installing $(step_packages xfs): an XFS storage area needs xfs_quota"
    [ -n "$BASE_MISSING" ] || run apt-get update -qq
    run apt-get install -y -qq $(step_packages xfs)
fi
if [ "$POOL_MISSING" = "yes" ]; then
    info "installing a disk pool's tools: $(step_packages pool)"
    [ -n "$BASE_MISSING" ] || [ "$XFS_MISSING" = "yes" ] || run apt-get update -qq
    run apt-get install -y -qq $(step_packages pool)
fi

# --- 2b. LAN bridge ---------------------------------------------------------

# AIDEV-NOTE: the switch, its confirmation and the disarm run in hohenheim-lan-bridge-switch.service, never in this
# run, so an SSH session that drops while the address moves changes nothing about the outcome: this run only arms the
# revert, starts the switch and reads what it came to. The switch unit's limit (75 s) ends well before the revert timer
# (120 s), and the switch and the revert both hold /run/hohenheim-lan-bridge.lock, so they never run at once. The armed
# mark in /etc/network/hohenheim-lan-bridge is the one truth: the revert does nothing without it, the confirmation
# drops it only after the timer is verifiably stopped, and a restart inside the window finds it and puts the files back
# before networking starts (hohenheim-lan-bridge-revert-at-boot.service: wanted by multi-user.target and ordered before
# network-pre.target, which networking.service and ifup@.service start after; network-pre.target is passive, so a unit
# only WantedBy it never runs, seen on Debian 13). The units are real files, so a re-run after a
# revert starts them again. A confirmation needs no ICMP: each gateway counts once its neighbour entry resolves through
# the bridge (ARP, NDP); the ping beside it only wakes that resolution. The bridge takes the NIC's MAC address: a
# Linux bridge otherwise takes the lowest MAC of its ports, and a guest's port with a lower one would change the
# server's own MAC under the router's ARP cache and its DHCP reservation.
step "LAN bridge"
LAN_BRIDGE_CHANGED="no"
LAN_BRIDGE_SCRIPT="$(cat <<'LANBRIDGE'
#!/bin/bash
# Written by install-host.sh --lan-bridge: moves this machine's LAN onto bridge $BRIDGE and confirms it, or puts the
# network configuration from before back. Its settings are beside it; the hohenheim-lan-bridge-* units run it.
#   switch          take the NIC down, write the bridged files, bring the bridge up, confirm, disarm the revert
#   confirm         confirm a switch whose revert is still armed, and disarm it (exit 2: not confirmed, 3: busy)
#   revert          put the files from before back and bring the NIC up again (the revert timer's service)
#   revert-at-boot  put the files from before back before networking starts (a restart inside the window)
set -u
DIR="$(cd "$(dirname "$0")" && pwd)"
. "$DIR/settings"
LOCK="/run/hohenheim-lan-bridge.lock"
TIMER="hohenheim-lan-bridge-revert.timer"

# Records what the switch, a confirmation or a revert came to, durably, as the outcome and a line of the log.
outcome() {
    printf '%s\n' "$*" > "$DIR/outcome.next" && mv -f "$DIR/outcome.next" "$DIR/outcome"
    printf '%s\n' "$*" >> "$DIR/log"
    sync
    printf '%s\n' "$*"
}

# Where the copy of kind $2 (before, bridged) of the changed file $1 is kept.
kept() {
    printf '%s/%s.%s' "$DIR" "$(printf '%s' "$1" | tr / _)" "$2"
}

# Puts every changed file from its copy of kind $1, each by a rename; FAILED says which could not be.
put_files() {
    local file
    for file in $FILES; do
        if ! { cp -p "$(kept "$file" "$1")" "$DIR/writing" && mv -f "$DIR/writing" "$file"; }; then
            FAILED="$file could not be written"
            return 1
        fi
    done
    sync
}

# Whether the bridge works; MISSING says what is not so when it does not.
confirmed() {
    local address gateway state
    if [ ! -e "/sys/class/net/$BRIDGE/brif/$NIC" ]; then
        MISSING="$NIC is no port of a bridge $BRIDGE"
        return 1
    fi
    for address in $ADDRESSES; do
        if ! ip -o addr show dev "$BRIDGE" scope global | awk -v a="$address" '$4 == a {f = 1} END {exit !f}'; then
            MISSING="$BRIDGE does not hold $address"
            return 1
        fi
    done
    for gateway in $GATEWAYS; do
        # The ping makes the kernel resolve the neighbour; its answer is not needed (a gateway may drop ICMP).
        ping -n -q -c 1 -W 1 -I "$BRIDGE" "$gateway" >/dev/null 2>&1
        state="$(ip neigh show to "$gateway" dev "$BRIDGE" 2>/dev/null | awk 'NF {print $NF; exit}')"
        case "$state" in
            REACHABLE|STALE|DELAY|PROBE|PERMANENT) ;;
            *)
                MISSING="the gateway $gateway does not resolve through $BRIDGE (neighbour entry: ${state:-none})"
                return 1 ;;
        esac
    done
    if ! getent ahosts "$DNS_NAME" >/dev/null 2>&1; then
        MISSING="the system resolver does not answer for $DNS_NAME"
        return 1
    fi
}

# Stops the revert timer and drops the armed mark; FAILED says why when either cannot be done or verified.
disarm() {
    if ! systemctl stop "$TIMER"; then
        FAILED="systemctl stop $TIMER failed; the timer stays armed and puts the configuration from before back"
        return 1
    fi
    local state
    state="$(systemctl show -p ActiveState --value "$TIMER")"
    if [ "$state" != "inactive" ]; then
        FAILED="$TIMER is still $state after it was stopped; it puts the configuration from before back"
        return 1
    fi
    if ! { rm -f "$DIR/armed" && sync && [ ! -e "$DIR/armed" ]; }; then
        # The mark is the truth the revert reads: with it kept, the timer is armed again rather than left half-disarmed.
        systemctl start "$TIMER"
        FAILED="$DIR/armed could not be removed, so $TIMER is armed again and puts the configuration from before back"
        return 1
    fi
}

# Confirms within $1 seconds and disarms: 0 confirmed, 1 confirmed but not disarmed, 2 not confirmed (MISSING says why).
confirm_within() {
    local deadline=$((SECONDS + $1))
    MISSING="it was not checked"
    while :; do
        if confirmed; then
            if disarm; then
                outcome "confirmed $(date -Is): $BRIDGE holds $NIC${ADDRESSES:+ and $ADDRESSES}${GATEWAYS:+, gateway $GATEWAYS resolves through it}, the resolver answers for $DNS_NAME; the revert timer is disarmed"
                return 0
            fi
            outcome "disarm failed $(date -Is): $FAILED"
            return 1
        fi
        [ "$SECONDS" -lt "$deadline" ] || return 2
        sleep 2
    done
}

switch() {
    exec 9>"$LOCK"
    if ! flock -n 9; then
        outcome "unconfirmed $(date -Is): $LOCK is held by another switch or revert, so nothing was switched"
        return 1
    fi
    if [ ! -e "$DIR/armed" ]; then
        outcome "unconfirmed $(date -Is): no revert is armed, so nothing was switched"
        return 1
    fi
    local said="" status
    ifdown --force "$NIC" >/dev/null 2>&1 || said="ifdown $NIC failed; "
    ip addr flush dev "$NIC" scope global
    FAILED=""
    if put_files bridged; then
        timeout "$((SWITCH_SECONDS - 20))" ifup "$BRIDGE" \
            || said="${said}ifup $BRIDGE failed or took over $((SWITCH_SECONDS - 20)) s; "
        confirm_within "$((SWITCH_SECONDS - 5 - SECONDS))"
        status=$?
        [ "$status" -ne 0 ] || return 0
        [ "$status" -ne 1 ] || return 1
        outcome "unconfirmed $(date -Is): $said$MISSING; the configuration from before is put back now"
    else
        outcome "unconfirmed $(date -Is): $FAILED; the configuration from before is put back now"
    fi
    # The revert unit is ordered after this one and takes the lock this run lets go of here.
    flock -u 9
    exec 9>&-
    systemctl start --no-block hohenheim-lan-bridge-revert.service
    return 1
}

revert() {
    local boot="$1"
    exec 9>"$LOCK"
    if ! flock -w 300 9; then
        outcome "revert failed $(date -Is): $LOCK stayed held for 300 s"
        return 1
    fi
    if [ ! -e "$DIR/armed" ]; then
        printf 'nothing is armed: the bridge was confirmed, or the configuration from before is back already\n'
        return 0
    fi
    FAILED=""
    if [ "$boot" = "no" ]; then
        systemctl stop "$TIMER" >/dev/null 2>&1
        ifdown --force "$BRIDGE" >/dev/null 2>&1
        ip link del dev "$BRIDGE" >/dev/null 2>&1
    fi
    if ! put_files before; then
        outcome "revert failed $(date -Is): $FAILED; $DIR/armed stays, so the next start tries again"
        return 1
    fi
    if [ "$boot" = "no" ] && ! timeout 60 ifup "$NIC"; then
        outcome "revert failed $(date -Is): $FILES are back as they were, but ifup $NIC failed (journalctl -u hohenheim-lan-bridge-revert); $DIR/armed stays"
        return 1
    fi
    if [ "$boot" = "yes" ]; then
        # udev may have judged the NIC under the bridged files already (no allow-hotplug line for it there), and
        # networking.service raises only auto interfaces: a fresh add event lets ifupdown's hotplug rule see it again,
        # and its ifup@ unit runs after network-pre.target, so after this one.
        udevadm trigger --action=add --subsystem-match=net --sysname-match="$NIC" \
            || { outcome "revert failed $(date -Is) at boot: $FILES are back as they were, but udevadm could not raise $NIC again; $DIR/armed stays"; return 1; }
    fi
    rm -f "$DIR/armed"
    sync
    if [ "$boot" = "yes" ]; then
        outcome "reverted $(date -Is) at boot: the configuration from before the bridge is back in $FILES before networking started, and ifupdown raises $NIC from it"
    else
        outcome "reverted $(date -Is): the configuration from before the bridge is back in $FILES, and $NIC is up again"
    fi
}

case "${1:-}" in
    switch) switch ;;
    confirm)
        exec 9>"$LOCK"
        flock -n 9 || { printf 'the switch or the revert is running now\n'; exit 3; }
        [ -e "$DIR/armed" ] || { printf 'nothing is armed\n'; exit 0; }
        confirm_within 20
        status=$?
        [ "$status" -ne 2 ] || printf 'not confirmed: %s\n' "$MISSING"
        exit "$status" ;;
    revert) revert no ;;
    revert-at-boot) revert yes ;;
    *) printf 'usage: %s switch|confirm|revert|revert-at-boot\n' "$0" >&2; exit 64 ;;
esac
LANBRIDGE
)
"
LAN_BRIDGE_UNIT_DIR="/etc/systemd/system"
LAN_BRIDGE_TIMER="hohenheim-lan-bridge-revert.timer"

# The revert timer's state in words, for a run that finds a revert armed.
lan_bridge_timer_words() {
    if systemctl is-active --quiet "$LAN_BRIDGE_TIMER"; then
        printf '%s puts the configuration from before back at %s' "$LAN_BRIDGE_TIMER" \
            "$(systemctl show -p NextElapseUSecRealtime --value "$LAN_BRIDGE_TIMER" 2>/dev/null)"
    else
        printf 'no revert timer runs (the last outcome: %s); put it back with bash %s/lan-bridge.sh revert' \
            "$(cat "$LAN_BRIDGE_DIR/outcome" 2>/dev/null || printf 'none')" "$LAN_BRIDGE_DIR"
    fi
}

case "$LAN_BRIDGE_STATE" in
    none) skip "no --lan-bridge given: guests on the local network can join only a bridge made by hand, or the NIC itself (macvlan, where they and this server cannot reach each other)" ;;
    there) skip "bridge $LAN_BRIDGE_NAME holds $LAN_BRIDGE_NIC and $LAN_BRIDGE_FILE defines it, and no revert is armed: kept as it is" ;;
    pending)
        if [ "$DRY_RUN" = "yes" ]; then
            printf '   PLAN: confirm the switch an earlier run armed a revert for (bash %s/lan-bridge.sh confirm), or say it is pending\n' "$LAN_BRIDGE_DIR"
        else
            info "an earlier run armed a revert for bridge $LAN_BRIDGE_NAME that is neither confirmed nor put back: confirming it now"
            lan_status=0
            lan_said="$(bash "$LAN_BRIDGE_DIR/lan-bridge.sh" confirm 2>&1)" || lan_status=$?
            case "$lan_status" in
                0)
                    info "$lan_said"
                    LAN_BRIDGE_STATE="there"
                    LAN_BRIDGE_CHANGED="yes" ;;
                3) fail "--lan-bridge: the switch or the revert of bridge $LAN_BRIDGE_NAME is running now; nothing was changed. Run this again once it has ended (journalctl -u hohenheim-lan-bridge-switch -u hohenheim-lan-bridge-revert)." ;;
                *) fail "--lan-bridge: a revert is armed and bridge $LAN_BRIDGE_NAME is not confirmed (${lan_said//$'\n'/; }); nothing was changed. $(lan_bridge_timer_words). Run this again after it." ;;
            esac
        fi
        ;;
    make)
        lan_confirms="${LAN_BRIDGE_ADDRESSES[*]-}${LAN_BRIDGE_ADDRESSES[*]:+ held, }gateway ${LAN_BRIDGE_GATEWAYS[*]:-none} resolving through it, the resolver answering for $LAN_BRIDGE_DNS_NAME"
        info "moving $LAN_BRIDGE_NIC's addresses, routes, IPv6 and DNS settings onto a new bridge $LAN_BRIDGE_NAME that holds it; the change to ${LAN_BRIDGE_FILES[*]}:"
        for lan_file in "${LAN_BRIDGE_FILES[@]}"; do
            diff -u --label "$lan_file" --label "$lan_file (with $LAN_BRIDGE_NAME)" "$lan_file" \
                <(lan_bridge_config "$LAN_BRIDGE_NIC" "$LAN_BRIDGE_NAME" "$(cat "$SYS_NET/$LAN_BRIDGE_NIC/address")" \
                    < "$lan_file") | sed 's/^/         /' || true
        done
        if [ "$DRY_RUN" = "yes" ]; then
            printf '   PLAN: keep each of %s as it is now in %s\n' "${LAN_BRIDGE_FILES[*]}" "$LAN_BRIDGE_DIR"
            printf '   PLAN: arm %s: in %s s it puts %s back and brings %s up again (at boot, before networking, after a restart in between), unless the switch confirms the bridge\n' \
                "$LAN_BRIDGE_TIMER" "$LAN_BRIDGE_REVERT_SECONDS" "${LAN_BRIDGE_FILES[*]}" "$LAN_BRIDGE_NIC"
            printf '   PLAN: switch in hohenheim-lan-bridge-switch.service (at most %s s): ifdown %s, write the change above, ifup %s\n' \
                "$LAN_BRIDGE_SWITCH_SECONDS" "$LAN_BRIDGE_NIC" "$LAN_BRIDGE_NAME"
            printf '   PLAN: the switch confirms (%s holds %s, %s), then disarms the timer itself\n' \
                "$LAN_BRIDGE_NAME" "$LAN_BRIDGE_NIC" "$lan_confirms"
        else
            install -d -m 0700 "$LAN_BRIDGE_DIR"
            lan_mac="$(cat "$SYS_NET/$LAN_BRIDGE_NIC/address")"
            for lan_file in "${LAN_BRIDGE_FILES[@]}"; do
                lan_kept="$LAN_BRIDGE_DIR/$(printf '%s' "$lan_file" | tr / _)"
                cp -p "$lan_file" "$lan_kept.before"
                lan_bridge_config "$LAN_BRIDGE_NIC" "$LAN_BRIDGE_NAME" "$lan_mac" < "$lan_file" > "$lan_kept.bridged"
                chmod --reference="$lan_file" "$lan_kept.bridged"
                chown --reference="$lan_file" "$lan_kept.bridged"
            done
            write_file "$LAN_BRIDGE_DIR/settings" 0600 root:root "# Written by install-host.sh --lan-bridge for lan-bridge.sh.
NIC='$LAN_BRIDGE_NIC'
BRIDGE='$LAN_BRIDGE_NAME'
FILES='${LAN_BRIDGE_FILES[*]}'
ADDRESSES='${LAN_BRIDGE_ADDRESSES[*]-}'
GATEWAYS='${LAN_BRIDGE_GATEWAYS[*]-}'
DNS_NAME='$LAN_BRIDGE_DNS_NAME'
SWITCH_SECONDS='$LAN_BRIDGE_SWITCH_SECONDS'
"
            write_file "$LAN_BRIDGE_DIR/lan-bridge.sh" 0700 root:root "$LAN_BRIDGE_SCRIPT"
            write_file "$LAN_BRIDGE_UNIT_DIR/hohenheim-lan-bridge-switch.service" 0644 root:root "[Unit]
Description=Move this machine's LAN onto bridge $LAN_BRIDGE_NAME and confirm it (install-host.sh --lan-bridge)

[Service]
Type=oneshot
TimeoutStartSec=$LAN_BRIDGE_SWITCH_SECONDS
ExecStart=/bin/bash $LAN_BRIDGE_DIR/lan-bridge.sh switch
"
            write_file "$LAN_BRIDGE_UNIT_DIR/hohenheim-lan-bridge-revert.service" 0644 root:root "[Unit]
Description=Put the network configuration from before bridge $LAN_BRIDGE_NAME back (install-host.sh --lan-bridge)
After=hohenheim-lan-bridge-switch.service
ConditionPathExists=$LAN_BRIDGE_DIR/armed

[Service]
Type=oneshot
TimeoutStartSec=420
ExecStart=/bin/bash $LAN_BRIDGE_DIR/lan-bridge.sh revert
"
            write_file "$LAN_BRIDGE_UNIT_DIR/$LAN_BRIDGE_TIMER" 0644 root:root "[Unit]
Description=Put the network configuration from before bridge $LAN_BRIDGE_NAME back unless it is confirmed

[Timer]
OnActiveSec=$LAN_BRIDGE_REVERT_SECONDS
AccuracySec=1s
RemainAfterElapse=no
Unit=hohenheim-lan-bridge-revert.service
"
            write_file "$LAN_BRIDGE_UNIT_DIR/hohenheim-lan-bridge-revert-at-boot.service" 0644 root:root "[Unit]
Description=Put the network configuration from before bridge $LAN_BRIDGE_NAME back after a restart left it unconfirmed
DefaultDependencies=no
After=local-fs.target
Before=network-pre.target networking.service
Wants=network-pre.target
ConditionPathExists=$LAN_BRIDGE_DIR/armed

[Service]
Type=oneshot
ExecStart=/bin/bash $LAN_BRIDGE_DIR/lan-bridge.sh revert-at-boot

[Install]
WantedBy=multi-user.target
"
            systemctl daemon-reload || fail "--lan-bridge: systemctl daemon-reload failed; nothing in the network configuration was changed."
            systemctl reenable --quiet hohenheim-lan-bridge-revert-at-boot.service \
                || fail "--lan-bridge: the revert at boot could not be enabled; nothing in the network configuration was changed."
            # A unit that failed or reverted in an earlier run starts afresh.
            systemctl reset-failed hohenheim-lan-bridge-switch.service hohenheim-lan-bridge-revert.service \
                "$LAN_BRIDGE_TIMER" >/dev/null 2>&1 || true
            rm -f "$LAN_BRIDGE_DIR/outcome" "$LAN_BRIDGE_DIR/log"
            # The timer is started before the mark that makes it act: a run stopped in between leaves it doing nothing.
            systemctl start "$LAN_BRIDGE_TIMER" && systemctl is-active --quiet "$LAN_BRIDGE_TIMER" \
                || fail "--lan-bridge: the revert timer could not be armed ($LAN_BRIDGE_TIMER); nothing in the network configuration was changed."
            date -Is > "$LAN_BRIDGE_DIR/armed"
            sync
            info "armed $LAN_BRIDGE_TIMER: in $LAN_BRIDGE_REVERT_SECONDS s it puts ${LAN_BRIDGE_FILES[*]} back and brings $LAN_BRIDGE_NIC up again (after a restart in between: at boot), unless the switch confirms the bridge"
            info "switching in hohenheim-lan-bridge-switch.service (at most $LAN_BRIDGE_SWITCH_SECONDS s); it confirms ($lan_confirms) and disarms the timer itself, whether this session stays or not"
            systemctl start hohenheim-lan-bridge-switch.service || true
            lan_outcome="$(cat "$LAN_BRIDGE_DIR/outcome" 2>/dev/null || printf 'none')"
            case "$lan_outcome" in
                confirmed*)
                    LAN_BRIDGE_CHANGED="yes"
                    LAN_BRIDGE_STATE="there"
                    info "$lan_outcome. The files as they were are kept in $LAN_BRIDGE_DIR" ;;
                *)
                    info "the switch ended: $lan_outcome"
                    lan_deadline=$((SECONDS + LAN_BRIDGE_REVERT_SECONDS + 60))
                    while [ "$SECONDS" -lt "$lan_deadline" ]; do
                        case "$(cat "$LAN_BRIDGE_DIR/outcome" 2>/dev/null)" in
                            reverted*|"revert failed"*) break ;;
                        esac
                        sleep 2
                    done
                    lan_reverted="$(cat "$LAN_BRIDGE_DIR/outcome" 2>/dev/null || printf 'none')"
                    case "$lan_reverted" in
                        reverted*) fail "--lan-bridge: the bridge was not confirmed ($lan_outcome); $lan_reverted. Nothing else was changed; the change it tried is kept in $LAN_BRIDGE_DIR (*.bridged)." ;;
                        "revert failed"*) fail "--lan-bridge: the bridge was not confirmed ($lan_outcome), and the revert FAILED: $lan_reverted. Put the files back by hand from $LAN_BRIDGE_DIR (*.before) or run bash $LAN_BRIDGE_DIR/lan-bridge.sh revert; journalctl -u hohenheim-lan-bridge-revert says more." ;;
                        *) fail "--lan-bridge: the bridge was not confirmed ($lan_outcome), and no revert has said it put the configuration back yet ($(lan_bridge_timer_words)); journalctl -u hohenheim-lan-bridge-switch -u hohenheim-lan-bridge-revert says more." ;;
                    esac ;;
            esac
        fi
        ;;
esac

# --- 3. Java runtime --------------------------------------------------------

step "Java $JAVA_MAJOR runtime"

if [ -n "$JAVA_BIN" ]; then
    skip "java $JAVA_MAJOR+ already present at $JAVA_BIN"
else
    ADOPTIUM_BASE="https://packages.adoptium.net/artifactory/deb"
    ADOPTIUM_SUITE="$(repo_codename "$ADOPTIUM_BASE" "$CODENAME")"
    info "installing temurin-$JAVA_MAJOR-jre from Adoptium ($ADOPTIUM_SUITE)"
    run install -m 0755 -d /etc/apt/keyrings
    run bash -c "curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public \
        | gpg --dearmor -o /etc/apt/keyrings/adoptium.gpg"
    run bash -c "printf 'deb [signed-by=/etc/apt/keyrings/adoptium.gpg] %s %s main\n' \
        '$ADOPTIUM_BASE' '$ADOPTIUM_SUITE' > /etc/apt/sources.list.d/adoptium.list"
    run apt-get update -qq
    run apt-get install -y -qq "temurin-$JAVA_MAJOR-jre"
    JAVA_BIN="$(find_java || true)"
    if [ -z "$JAVA_BIN" ]; then
        [ "$DRY_RUN" = "yes" ] || fail "temurin-$JAVA_MAJOR-jre installed but no java $JAVA_MAJOR+ found"
        JAVA_BIN="/usr/lib/jvm/temurin-$JAVA_MAJOR-jre-amd64/bin/java"
    fi
fi
info "java: $JAVA_BIN"

# --- 4. Docker --------------------------------------------------------------

step "Docker engine"
if [ "$WITH_DOCKER" != "yes" ]; then
    skip "not requested by any role"
elif [ "$DOCKER_MISSING" = "no" ]; then
    skip "docker already installed"
else
    DOCKER_BASE="https://download.docker.com/linux/debian"
    DOCKER_SUITE="$(repo_codename "$DOCKER_BASE" "$CODENAME")"
    info "installing docker-ce from Docker's repo ($DOCKER_SUITE)"
    run install -m 0755 -d /etc/apt/keyrings
    run bash -c "curl -fsSL $DOCKER_BASE/gpg -o /etc/apt/keyrings/docker.asc && chmod a+r /etc/apt/keyrings/docker.asc"
    run bash -c "printf 'deb [arch=%s signed-by=/etc/apt/keyrings/docker.asc] %s %s stable\n' \
        \"\$(dpkg --print-architecture)\" '$DOCKER_BASE' '$DOCKER_SUITE' > /etc/apt/sources.list.d/docker.list"
    run apt-get update -qq
    run apt-get install -y -qq $(step_packages docker) containerd.io docker-buildx-plugin docker-compose-plugin
    run systemctl enable --now docker
fi

# --- 4b. Docker forwarding for Incus guests ---------------------------------

# AIDEV-NOTE: Docker sets the FORWARD policy to DROP. That takes the IPv4 of every guest on an Incus bridge beside
# Docker (IPv6 goes on, so it reads as half a network), and with br_netfilter loaded (Docker loads it) also the traffic
# BETWEEN two ports of the LAN bridge, a guest's and the uplink. The exception is the existing incus-docker-forward.sh
# (docs/host-scripts, in the jar as hohenheim-host/incus-docker-forward.sh): it names the Incus bridges by wildcard, so
# it needs no bridge to exist yet, and reads the LAN bridge from /etc/default/incus-docker-forward; it is installed
# whether or not Docker is here yet, and acts when Docker starts.
step "Docker forwarding for Incus guests"
if [ "$LAN_BRIDGE_STATE" = "none" ] && [ "${#INCUS_POOL_NAMES[@]}" -eq 0 ]; then
    skip "no --incus-pool and no --lan-bridge given"
else
    FORWARD_SCRIPT="/usr/local/sbin/incus-docker-forward.sh"
    FORWARD_DEFAULTS="/etc/default/incus-docker-forward"
    FORWARD_UNIT="/etc/systemd/system/incus-docker-forward.service"
    FORWARD_CHANGED="no"
    if [ "$DRY_RUN" = "yes" ]; then
        printf '   PLAN: install %s from the jar (hohenheim-host/incus-docker-forward.sh)\n' "$FORWARD_SCRIPT"
    else
        forward_body="$(unzip -p "$JAR_PATH" hohenheim-host/incus-docker-forward.sh 2>/dev/null || true)"
        [ -n "$forward_body" ] \
            || fail "the jar carries no hohenheim-host/incus-docker-forward.sh: Docker's forwarding exception for the guests of this machine is not installed"
        if [ "$(cat "$FORWARD_SCRIPT" 2>/dev/null || true)" = "$forward_body" ]; then
            skip "$FORWARD_SCRIPT is this build's already"
        else
            write_file "$FORWARD_SCRIPT" 0755 root:root "$forward_body
"
            FORWARD_CHANGED="yes"
        fi
    fi
    # The bridges the exception must hold for: every Incus one, by the wildcard the script writes, and the LAN bridge.
    FORWARD_ACCEPTED=("incusbr+")
    if [ "$LAN_BRIDGE_STATE" != "none" ]; then
        FORWARD_ACCEPTED+=("$LAN_BRIDGE_NAME")
        forward_bridges="$([ -r "$FORWARD_DEFAULTS" ] && . "$FORWARD_DEFAULTS"; printf '%s' "${LAN_BRIDGES:-}")"
        case " $forward_bridges " in
            *" $LAN_BRIDGE_NAME "*) skip "$FORWARD_DEFAULTS names $LAN_BRIDGE_NAME already" ;;
            *)
                write_file "$FORWARD_DEFAULTS" 0644 root:root "# Written by install-host.sh --lan-bridge: the bridges incus-docker-forward.sh accepts in Docker's DOCKER-USER
# chain, in and out, besides the Incus ones: a guest on such a bridge and the LAN reach each other through it.
LAN_BRIDGES=\"${forward_bridges:+$forward_bridges }$LAN_BRIDGE_NAME\"
"
                FORWARD_CHANGED="yes" ;;
        esac
    fi
    forward_unit_body="[Unit]
Description=Accept the Incus bridges and the LAN bridges in Docker's DOCKER-USER chain
After=docker.service incus.service
PartOf=docker.service

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStart=$FORWARD_SCRIPT

[Install]
WantedBy=multi-user.target docker.service"
    if [ "$(cat "$FORWARD_UNIT" 2>/dev/null || true)" = "$forward_unit_body" ]; then
        skip "$FORWARD_UNIT is this build's already"
    else
        write_file "$FORWARD_UNIT" 0644 root:root "$forward_unit_body
"
        FORWARD_CHANGED="yes"
    fi
    if [ "$FORWARD_CHANGED" = "yes" ]; then
        run systemctl daemon-reload
    fi
    run systemctl enable --quiet incus-docker-forward.service
    if systemctl is-active --quiet docker 2>/dev/null; then
        run systemctl restart incus-docker-forward.service
        if [ "$DRY_RUN" != "yes" ]; then
            for forward_bridge in "${FORWARD_ACCEPTED[@]}"; do
                iptables -C DOCKER-USER -i "$forward_bridge" -j ACCEPT 2>/dev/null \
                    && iptables -C DOCKER-USER -o "$forward_bridge" -j ACCEPT 2>/dev/null \
                    || fail "incus-docker-forward.service ran, but Docker's DOCKER-USER chain does not accept $forward_bridge (iptables -S DOCKER-USER); Docker drops what a guest on it sends and is sent"
            done
            info "Docker's DOCKER-USER chain accepts ${FORWARD_ACCEPTED[*]} in and out"
        fi
    else
        info "Docker does not run here: incus-docker-forward.service accepts ${FORWARD_ACCEPTED[*]} when it starts"
    fi
fi

# --- 5. service user --------------------------------------------------------

step "Service user"
if id "$SERVICE_USER" >/dev/null 2>&1; then
    skip "user $SERVICE_USER exists"
else
    run useradd --system --create-home --home-dir "$PREFIX" --shell /usr/sbin/nologin "$SERVICE_USER"
fi
if [ "$WITH_DOCKER" = "yes" ] && getent group docker >/dev/null 2>&1; then
    if id -nG "$SERVICE_USER" 2>/dev/null | tr ' ' '\n' | grep -qx docker; then
        skip "$SERVICE_USER already in the docker group"
    else
        run usermod -aG docker "$SERVICE_USER"
    fi
fi
# The SSH brute-force watcher tails sshd's journal; without this group journalctl
# shows the service user nothing and security.ssh_watch_enabled bans nobody.
if [ "$role_firewall" = "true" ] && getent group systemd-journal >/dev/null 2>&1; then
    if id -nG "$SERVICE_USER" 2>/dev/null | tr ' ' '\n' | grep -qx systemd-journal; then
        skip "$SERVICE_USER already in the systemd-journal group"
    else
        run usermod -aG systemd-journal "$SERVICE_USER"
    fi
fi

# --- 5b. Incus --------------------------------------------------------------

# AIDEV-NOTE: everything here is a "make it if it is missing" step, judged by asking Incus, never by a marker file:
# an existing pool, NIC or root disk is kept exactly as it is (an operator's own `incus admin init` included), so a
# re-run changes nothing and never re-initialises Incus or touches a pool that holds guests. Incus comes from the
# Zabbly stable repo, the Incus line Hohenheim is tested against; Debian's own package lags it by major versions.
step "Incus"
INCUS_CHANGED="no"
INCUS_PROBLEMS=()
if [ "${#INCUS_POOL_NAMES[@]}" -eq 0 ]; then
    skip "no --incus-pool given: this host runs no Incus guests"
else
    if [ "$INCUS_MISSING" = "no" ]; then
        skip "incus already installed ($(incus --version 2>/dev/null || printf 'version unknown'))"
    else
        # AIDEV-NOTE: the suite is the one Zabbly publishes for THIS Debian release, never another release's: a
        # release it does not publish is refused rather than given bookworm's packages. The key is trusted only when
        # its fingerprint is Zabbly's own, published in github.com/zabbly/incus and confirmed against the key served
        # on 2026-12-04.
        INCUS_BASE="https://pkgs.zabbly.com/incus/stable"
        ZABBLY_FINGERPRINT="4EFC590696CB15B87C73A3AD82CC8797C838DCFD"
        # A dry run on a host that has no curl yet (an earlier step of this plan installs it) cannot ask: it says what
        # the real run asks instead of failing the plan it was run to show.
        if [ "$DRY_RUN" = "yes" ] && ! command -v curl >/dev/null 2>&1; then
            printf '   PLAN: ask %s/dists/%s/Release whether Zabbly publishes Incus for this Debian release; refuse when it does not\n' "$INCUS_BASE" "$CODENAME"
        else
            curl -fsI "$INCUS_BASE/dists/$CODENAME/Release" >/dev/null 2>&1 \
                || fail "Zabbly publishes no Incus for Debian '$CODENAME' (no $INCUS_BASE/dists/$CODENAME/Release, or it did not answer); nothing about Incus was changed. Run this on a Debian release Zabbly publishes, or install Incus yourself and run this again."
        fi
        INCUS_SUITE="$CODENAME"
        info "installing incus from the Zabbly stable repo ($INCUS_SUITE)"
        if [ "$DRY_RUN" = "yes" ] && [ -z "${INSTALL_HOST_DRY_RUN_ZABBLY_KEY:-}" ]; then
            printf '   PLAN: fetch https://pkgs.zabbly.com/key.asc and install it as /etc/apt/keyrings/zabbly.asc only when its fingerprint is %s\n' "$ZABBLY_FINGERPRINT"
        else
            # A dry run judges the file the test hook names instead of the download, and installs nothing.
            zabbly_key="${INSTALL_HOST_DRY_RUN_ZABBLY_KEY:-}"
            if [ "$DRY_RUN" != "yes" ]; then
                zabbly_key="$(mktemp)"
                curl -fsSL https://pkgs.zabbly.com/key.asc -o "$zabbly_key" \
                    || { rm -f "$zabbly_key"; fail "the Zabbly key could not be fetched from https://pkgs.zabbly.com/key.asc; nothing about Incus was changed."; }
            fi
            found_fingerprint="$(key_fingerprint "$zabbly_key")"
            if [ "$found_fingerprint" != "$ZABBLY_FINGERPRINT" ]; then
                [ "$DRY_RUN" = "yes" ] || rm -f "$zabbly_key"
                fail "the key served as Zabbly's has fingerprint ${found_fingerprint:-unreadable}, not Zabbly's $ZABBLY_FINGERPRINT; it is not trusted and nothing about Incus was changed."
            fi
            info "the Zabbly key's fingerprint is $ZABBLY_FINGERPRINT"
            run install -m 0755 -d /etc/apt/keyrings
            run install -m 0644 -o root -g root "$zabbly_key" /etc/apt/keyrings/zabbly.asc
            [ "$DRY_RUN" = "yes" ] || rm -f "$zabbly_key"
        fi
        write_file /etc/apt/sources.list.d/zabbly-incus-stable.sources 0644 root:root "Enabled: yes
Types: deb
URIs: $INCUS_BASE
Suites: $INCUS_SUITE
Components: main
Architectures: $(dpkg --print-architecture 2>/dev/null || printf 'amd64')
Signed-By: /etc/apt/keyrings/zabbly.asc
"
        run apt-get update -qq
        run apt-get install -y -qq "$(package_of incus)"
        INCUS_CHANGED="yes"
    fi
    # A virtual machine's TPM is emulated by swtpm, one per guest that has one, which Incus runs; Debian ships it.
    if command -v swtpm >/dev/null 2>&1; then
        skip "swtpm already installed"
    else
        run apt-get install -y -qq "$(package_of swtpm)"
    fi
    # A card given whole to a virtual machine is left alone from the machine's first moment by its initramfs, and
    # where its kernel needs it by a GRUB setting (the privileged helper's device-aside and device-start); Debian ships
    # both, so these lines only bring back what a minimal install left out.
    if command -v update-initramfs >/dev/null 2>&1; then
        skip "update-initramfs already installed"
    else
        run apt-get install -y -qq "$(package_of update-initramfs)"
    fi
    if command -v lsinitramfs >/dev/null 2>&1; then
        skip "lsinitramfs already installed"
    else
        run apt-get install -y -qq "$(package_of lsinitramfs)"
    fi
    if command -v update-grub >/dev/null 2>&1; then
        skip "update-grub already installed"
    else
        run apt-get install -y -qq "$(package_of update-grub)"
    fi
    # An imported virtual machine disk is judged by what it unpacks to before it is copied (qemu-img measure); a
    # compressed qcow2 takes more once made than its file does.
    if command -v qemu-img >/dev/null 2>&1; then
        skip "qemu-img already installed"
    else
        run apt-get install -y -qq "$(package_of qemu-img)"
    fi
    if [ "$BTRFS_MISSING" = "yes" ] && ! command -v btrfs >/dev/null 2>&1; then
        run apt-get install -y -qq $(step_packages btrfs)
    fi
    if systemctl is-enabled --quiet incus.service 2>/dev/null && [ "$INCUS_MISSING" = "no" ] && incus_answers; then
        skip "incus enabled, its daemon answering"
    else
        run systemctl enable --now incus.socket incus.service
        INCUS_CHANGED="yes"
    fi
    run incus admin waitready --timeout=60

    for i in "${!INCUS_POOL_NAMES[@]}"; do
        pool_name="${INCUS_POOL_NAMES[$i]}"
        pool_place="${INCUS_POOL_PLACES[$i]}"
        pool_driver="${INCUS_POOL_DRIVERS[$i]}"
        if [ "$pool_driver" = "unjudged" ]; then
            info "pool $pool_name on $pool_place: judged once the daemon answers (a real run starts it first)"
            continue
        fi
        if [ "$pool_driver" = "kept" ]; then
            skip "pool $pool_name exists on $pool_place, as asked: kept as it is"
            continue
        fi
        if [ "$pool_driver" = "btrfs" ] && [ ! -e "$pool_place" ]; then
            run btrfs subvolume create "$pool_place"
        elif [ "$pool_driver" = "dir" ] && [ ! -e "$pool_place" ]; then
            run install -d -m 0711 "$pool_place"
        fi
        if [ "$pool_place" = "${INCUS_POOL_ASKED[$i]}" ]; then
            info "making pool $pool_name: $pool_driver on $pool_place"
        else
            info "making pool $pool_name: $pool_driver on $pool_place (resolved from ${INCUS_POOL_ASKED[$i]})"
        fi
        run incus storage create "$pool_name" "$pool_driver" "source=$pool_place"
        INCUS_CHANGED="yes"
    done

    # AIDEV-NOTE: every profile step asks for the DEVICE first and keeps one that is there, whatever it names, so a
    # re-run completes a broken run (a pool made, the profile not) and never adds a device twice; what a kept device
    # names is judged by the checks below. Each read of the daemon that fails stops the run in its own words.
    # The default profile's NIC is what every guest inherits and what the isolation ACL rides; Hohenheim needs it on
    # a MANAGED bridge (preflight managed_network). One the operator made is kept, even one Hohenheim cannot use.
    profile_devices=""
    if [ "$INCUS_MISSING" = "no" ] && [ "$INCUS_UNJUDGED" = "no" ]; then
        incus profile device list default >/dev/null 2>&1 \
            || fail "the default profile's devices could not be read (incus profile device list default); Incus was left as it is now. Run this again once the daemon answers."
        # Asked per device: the list's own output is bare names on some Incus releases and a table on others (7.7).
        for profile_device in eth0 root; do
            if incus profile device get default "$profile_device" type >/dev/null 2>&1; then
                profile_devices="$profile_devices $profile_device"
            fi
        done
    fi
    if [ "$INCUS_UNJUDGED" = "yes" ]; then
        info "the default profile's eth0 and root disk: judged once the daemon answers (a real run starts it first)"
    elif printf '%s\n' $profile_devices | grep -qx eth0; then
        profile_network="$(incus profile device get default eth0 network 2>/dev/null || true)"
        skip "the default profile has its eth0 (network ${profile_network:-none named}): kept as it is"
    else
        if [ "$INCUS_MISSING" = "no" ] && [ "$INCUS_UNJUDGED" = "no" ] && incus network show incusbr0 >/dev/null 2>&1; then
            skip "network incusbr0 exists"
        else
            run incus network create incusbr0
        fi
        run incus profile device add default eth0 nic network=incusbr0 name=eth0
        INCUS_CHANGED="yes"
    fi
    if [ "$INCUS_UNJUDGED" = "yes" ]; then
        :
    elif printf '%s\n' $profile_devices | grep -qx root; then
        profile_pool="$(incus profile device get default root pool 2>/dev/null || true)"
        skip "the default profile has its root disk (pool ${profile_pool:-none named}): kept as it is"
    else
        run incus profile device add default root disk path=/ "pool=${INCUS_POOL_NAMES[0]}"
        INCUS_CHANGED="yes"
    fi

    # The service user reaches the daemon over its unix socket, which incus-admin may open; the unit names the
    # group too, so it survives a re-created service user.
    if id -nG "$SERVICE_USER" 2>/dev/null | tr ' ' '\n' | grep -qx incus-admin; then
        skip "$SERVICE_USER already in the incus-admin group"
    else
        run usermod -aG incus-admin "$SERVICE_USER"
        INCUS_CHANGED="yes"
    fi

    # AIDEV-NOTE: the cheap checks, with the incus client and no JVM, on EVERY run: what this step made, kept or
    # found is read back, so a re-run that changed nothing still proves the daemon answers, each asked pool lies on
    # its place, the default profile's root disk names a pool and its NIC a network this Incus holds, and the service
    # user is in the group. A failure is said and the run ends non-zero after the rest (section 16); a dry run that
    # plans Incus changes cannot read their outcome, so it says the checks follow them.
    if [ "$DRY_RUN" = "yes" ] && [ "$INCUS_CHANGED" = "yes" ]; then
        info "after these changes a real run checks with the incus client: the daemon answers, each pool lies on its place, the default profile's root disk and NIC name a pool and a network Incus holds, $SERVICE_USER is in incus-admin"
    else
        incus_answers || INCUS_PROBLEMS+=("the Incus daemon does not answer (incus query /1.0)")
        for i in "${!INCUS_POOL_NAMES[@]}"; do
            found_source="$(incus storage get "${INCUS_POOL_NAMES[$i]}" source 2>/dev/null)" || found_source=""
            [ "$found_source" = "${INCUS_POOL_PLACES[$i]}" ] \
                || INCUS_PROBLEMS+=("pool ${INCUS_POOL_NAMES[$i]} is not on ${INCUS_POOL_PLACES[$i]} (Incus says: ${found_source:-no such pool})")
        done
        checked_pool="$(incus profile device get default root pool 2>/dev/null)" || checked_pool=""
        if [ -z "$checked_pool" ]; then
            INCUS_PROBLEMS+=("the default profile's root disk names no pool")
        elif ! incus storage show "$checked_pool" >/dev/null 2>&1; then
            INCUS_PROBLEMS+=("the default profile's root disk names pool $checked_pool, which this Incus does not hold")
        fi
        checked_network="$(incus profile device get default eth0 network 2>/dev/null)" || checked_network=""
        if [ -z "$checked_network" ]; then
            INCUS_PROBLEMS+=("the default profile's eth0 names no network")
        elif ! incus network show "$checked_network" >/dev/null 2>&1; then
            INCUS_PROBLEMS+=("the default profile's eth0 names network $checked_network, which this Incus does not hold")
        fi
        id -nG "$SERVICE_USER" 2>/dev/null | tr ' ' '\n' | grep -qx incus-admin \
            || INCUS_PROBLEMS+=("$SERVICE_USER is not in the incus-admin group")
        if [ "${#INCUS_PROBLEMS[@]}" -eq 0 ]; then
            info "checked with the incus client: the daemon answers, each pool lies on its place, the default profile's root disk is on pool $checked_pool and its eth0 on network $checked_network, $SERVICE_USER is in incus-admin"
        else
            for problem in "${INCUS_PROBLEMS[@]}"; do
                printf 'ERROR: Incus: %s\n' "$problem" >&2
            done
        fi
    fi
fi

# --- 5c. Incus images and backups volumes -----------------------------------

# AIDEV-NOTE: Incus keeps the images it imports or copies and the backups it writes or receives (a guest exported, a
# guest imported from a file) under /var/lib/incus on the root filesystem unless storage.images_volume and
# storage.backups_volume name a custom volume; one 74 GB import would fill a server's root disk that way. Each kind gets
# a volume of its own, made only when missing and named only while Incus names none: a setting Incus already has is
# kept whatever it names, because Incus moves the files when the setting changes.
step "Incus images and backups volumes"
if [ -z "$INCUS_IMAGES_GB" ]; then
    if [ "${#INCUS_POOL_NAMES[@]}" -gt 0 ]; then
        skip "no --incus-images-volume given: Incus keeps the images and backups it imports on the root filesystem (/var/lib/incus)"
    else
        skip "no --incus-pool given"
    fi
else
    images_asked="no"
    for images_kind in images backups; do
        images_key="storage.${images_kind}_volume"
        images_volume="hohenheim-$images_kind"
        images_named=""
        if [ "$INCUS_MISSING" = "no" ] && [ "$INCUS_UNJUDGED" = "no" ]; then
            images_named="$(incus config get "$images_key" 2>/dev/null)" \
                || fail "Incus did not say its $images_key (incus config get $images_key); Incus was left as it is now. Run this again once the daemon answers."
        fi
        if [ "$images_named" = "$INCUS_IMAGES_POOL/$images_volume" ]; then
            skip "$images_key is $images_named, as asked"
            continue
        fi
        if [ -n "$images_named" ]; then
            skip "$images_key names $images_named already: kept as it is"
            continue
        fi
        if [ "$INCUS_MISSING" = "no" ] && [ "$INCUS_UNJUDGED" = "no" ] \
                && incus storage volume show "$INCUS_IMAGES_POOL" "$images_volume" >/dev/null 2>&1; then
            skip "volume $images_volume exists on pool $INCUS_IMAGES_POOL: kept as it is"
        else
            info "making volume $images_volume on pool $INCUS_IMAGES_POOL, at most $INCUS_IMAGES_GB GB, for Incus's $images_kind"
            run incus storage volume create "$INCUS_IMAGES_POOL" "$images_volume" "size=${INCUS_IMAGES_GB}GiB"
        fi
        run incus config set "$images_key=$INCUS_IMAGES_POOL/$images_volume"
        images_asked="yes"
        INCUS_CHANGED="yes"
    done
    if [ "$DRY_RUN" = "yes" ] && [ "$images_asked" = "yes" ]; then
        info "after these changes a real run reads storage.images_volume and storage.backups_volume back from Incus"
    else
        for images_kind in images backups; do
            images_named="$(incus config get "storage.${images_kind}_volume" 2>/dev/null)" || images_named=""
            if [ -z "$images_named" ]; then
                INCUS_PROBLEMS+=("storage.${images_kind}_volume names no volume: Incus keeps its $images_kind on the root filesystem")
                printf 'ERROR: Incus: storage.%s_volume names no volume\n' "$images_kind" >&2
            else
                info "checked with the incus client: storage.${images_kind}_volume is $images_named"
            fi
        done
    fi
fi

# --- 6. directory layout ----------------------------------------------------

step "Directory layout"
# Every directory of OWNED_DIRS ends as the service user's with its mode: made when missing, corrected when found
# otherwise (a mount's root included), and said, never skipped (R15: a pre-mounted /opt/hohenheim left root's).
service_ids
for entry in "${OWNED_DIRS[@]}"; do
    mode="${entry%%:*}"
    dir="${entry#*:}"
    if [ ! -d "$dir" ]; then
        run install -d -o "$SERVICE_USER" -g "$SERVICE_USER" -m "$mode" "$dir"
    elif [ "$(stat -L -c '%u:%g %a' "$dir")" = "$SERVICE_UID:$SERVICE_GID ${mode#0}" ]; then
        skip "$dir is $SERVICE_USER's, mode $mode"
    else
        how="was made by useradd as"
        for found in "${FOUND_DIRS[@]}"; do
            [ "$found" != "$dir" ] || how="was found as"
        done
        info "$dir$(mountpoint -q "$dir" 2>/dev/null && printf ' (a mounted filesystem)' || true) $how $(stat -L -c '%U:%G %a' "$dir"); it is made $SERVICE_USER:$SERVICE_USER $mode, itself only"
        run chown "$SERVICE_USER:$SERVICE_USER" "$dir"
        run chmod "$mode" "$dir"
    fi
done

fi

# --- 7. sudoers grants and the privileged helper ---------------------------

step "Sudoers grants"
NEED_NFT="no"
if [ "$role_firewall" = "true" ] || [ "$role_proxy" = "true" ]; then
    # NftService (bans) and the workload network policies run under these roles.
    NEED_NFT="yes"
fi
# Installs one sudoers drop-in. The body is VALIDATED in a dot-named temp file (sudo
# ignores any name carrying a dot, so it is never live) and only a file visudo accepted
# is renamed into place, root-owned 0440: a syntax error can never break sudo host-wide.
write_sudoers() {
    local name="$1" body="$2"
    local path="/etc/sudoers.d/$name" tmp
    if [ -f "$path" ] && [ "$(cat "$path" 2>/dev/null)" = "$(printf '%s' "$body")" ]; then
        skip "$path up to date"
        return 0
    fi
    if [ "$DRY_RUN" = "yes" ]; then
        printf '   PLAN: validate with visudo -cf, then install %s (mode 0440, owner root:root):\n' "$path"
        printf '         %s' "$body"
        return 0
    fi
    tmp="$(mktemp "/etc/sudoers.d/.$name.XXXXXX")"
    if ! { printf '%s' "$body" > "$tmp" && chmod 0440 "$tmp" && chown root:root "$tmp"; }; then
        rm -f "$tmp"
        fail "could not stage $path"
    fi
    if ! visudo -cf "$tmp" >/dev/null; then
        rm -f "$tmp"
        fail "visudo refused the $name grant; nothing was installed"
    fi
    mv -f "$tmp" "$path"
    info "installed $path"
}

NEED_VOLUMES="no"
if [ -n "$VOLUME_ROOT_GB" ] || [ "$role_instances" = "true" ]; then
    NEED_VOLUMES="yes"
fi
# The helper script: THE root surface of the volume and nftables lanes (the Java side
# is be.elevenways.hohenheim.server.host.PrivilegedHelper; PrivilegedHelperDriftTest binds
# the path, the verbs and the uid floor below to it).
HELPER_BODY="$(cat <<'HELPER'
#!/bin/bash
# hohenheim-helper -- installed by tools/install-host.sh; do not edit, re-run the installer.
#
# The ONLY root surface the Hohenheim service user is granted for volume work and nftables.
# Every verb confines its paths to its own root, refuses a symlink and any
# unsafe component, and works from a working directory it entered PHYSICALLY and verified
# with pwd -P, so an ancestor renamed after the check cannot redirect the operation.
set -euo pipefail
shopt -s inherit_errexit
set -f
umask 022
export PATH=/usr/sbin:/usr/bin:/sbin:/bin
export LC_ALL=C

BELOW=""
VOLUME_ROOT='@VOLUME_ROOT@'
# The first storage area's root; VOLUME_ROOT is the root of the area a verb's path lies on (pick_root).
VOLUME_ROOT_FIRST="$VOLUME_ROOT"
# The further storage areas (install-host.sh --area), each a mount point of its own.
AREA_ROOTS=(@AREA_ROOTS@)
# Disk pools (install-host.sh --pool-drive, --pool-controller, --pool-fast): the only whole disks a pool may ever
# erase, by serial or by the controller they hang off, and the volume group its write journals live on.
POOL_DRIVES=(@POOL_DRIVES@)
POOL_CONTROLLERS=(@POOL_CONTROLLERS@)
POOL_FAST='@POOL_FAST@'
# The programs the programs-install arm installs, as <step>:<package>:<command>: the installer's own table,
# PROGRAM_PACKAGES, written in at install, so the two never name another package for a program.
PROGRAM_PACKAGES='@PROGRAM_PACKAGES@'
# The package program_package found.
PACKAGE=""
# The step of PROGRAM_PACKAGES program_package found PACKAGE in.
PACKAGE_STEP=""
# Where a pool's filesystem is mounted: /srv/pool/<name>, which the volume verbs take as an area root while it is.
POOL_MOUNTS=/srv/pool
# Project ids this helper hands an XFS folder lie above this one, clear of /etc/projid's.
FIRST_PROJECT_ID=99999
MIN_OWNER_UID=100000
MAX_OWNER_UID=4294967294
# The cards this machine leaves alone from its first moment (device-aside), one "<address> <vendor>:<device>" per
# line, which the initramfs's own script below reads at boot; the hook that carries it into the initramfs, that script,
# the kernel setting device-start writes for an Intel processor, and the unit a restart of the machine is scheduled as.
DEVICES_ASIDE=/etc/hohenheim/devices-aside
DEVICES_HOOK=/etc/initramfs-tools/hooks/hohenheim-devices-aside
DEVICES_SCRIPT=/etc/initramfs-tools/scripts/init-top/hohenheim-devices-aside
DEVICES_START=/etc/default/grub.d/hohenheim-devices.cfg
DEVICES_START_PARAMETER=intel_iommu=on
RESTART_UNIT=hohenheim-server-restart
# What this machine's own screen shows (screen-show): the account its screen's session runs as, which can do nothing
# else; the folder holding what a page opens (the account's alone); the unit, the script it runs, its PAM service and
# the terminal of its own it draws on.
SCREEN_USER=hohenheim-screen
SCREEN_HOME=/var/lib/hohenheim-screen
SCREEN_UNIT=hohenheim-screen
SCREEN_SCRIPT=/usr/local/libexec/hohenheim/hohenheim-screen
SCREEN_PAM=/etc/pam.d/hohenheim-screen
SCREEN_TTY=tty7
# The folder Hohenheim stages backups and dumps in on each storage area (staging-own), its dot name kept out of every
# folder glob below.
STAGING_FOLDER=.hohenheim-staging
# The folder Hohenheim keeps a storage's backups in on a storage area (backups-own), a dot name as the staging folder's.
BACKUPS_FOLDER=.hohenheim-backups
# The folder of one drive of a pool of drives as they are in which a folder stands whole on that drive (since 86),
# root's alone: PrivilegedHelper.PLACES_FOLDER.
PLACES_FOLDER=.hohenheim-places
# The helper's version, PrivilegedHelper.VERSION: raised with every change of what a verb does, so the controller
# can say a helper is older than it before it calls one (PrivilegedHelperDriftTest binds the two).
HELPER_VERSION=92
# The group numbers a shared folder is given (volume-share), clear of the host's own accounts' range and of the
# numbers an unprivileged guest's root maps to.
SHARED_GROUP_FIRST=8001
SHARED_GROUP_LAST=8999
# The NetBird client of a server routing its local network into the VPN (the vpn step of PROGRAM_PACKAGES): pinned to
# VpnLanRoute.CLIENT_VERSION, from NetBird's own repository, whose key is trusted only with this fingerprint (the key
# served at $NETBIRD_REPOSITORY/public.key on 2026-12-06; PrivilegedHelperDriftTest binds all three to the Java side).
NETBIRD_VERSION=0.84.1
NETBIRD_REPOSITORY=https://pkgs.netbird.io/debian
NETBIRD_FINGERPRINT=EFE37DF047DF7CCDF1FC54FA83F79AD029778355
NETBIRD_KEYRING=/etc/apt/keyrings/hohenheim-netbird.asc
NETBIRD_SOURCES=/etc/apt/sources.list.d/hohenheim-netbird.sources
# NetBird's own address range, the VPN addresses of its devices (VpnLanRoute.NETBIRD_RANGE).
NETBIRD_RANGE=100.64.0.0/10
# Why netbird_source could not add that repository.
NETBIRD_SAID=""
# What vpn-route keeps: that this helper installed the client (installed), the IPv4 forwarding it found before it
# turned it on (forwarding), and the ruleset scoping that forwarding (forward.nft), which the boot unit loads before
# the client starts, turning forwarding on only once it is loaded. The client's interface is named at enrollment.
VPN_ROUTE_DIR=/etc/hohenheim/vpn-route
VPN_ROUTE_TABLE=hohenheim_vpn_route
VPN_ROUTE_UNIT=/etc/systemd/system/hohenheim-vpn-route.service
VPN_ROUTE_INTERFACE=wt0
# The ranges vpn_route_ranges accepted, as an nft set's elements.
VPN_ROUTE_SET=""
# Which group number each shared folder of this machine holds, one "<group> <folder>" line each, whichever Hohenheim
# installation made it: the machine's one truth (volume-group hands numbers out from it, volume-share checks it), so
# two installations sharing the machine never give one number to two folders. Rewritten whole and crash-safe
# (replace_file) under the lock of its own lock file, which a rewrite never replaces.
SHARED_GROUPS=/etc/hohenheim/shared-groups
SHARED_GROUPS_LOCK="$SHARED_GROUPS.lock"
# The subordinate groups of the machine's accounts, where root's delegated range lets unprivileged guests map groups;
# written only through shadow's usermod, whose files lie under SHADOW_PREFIX (the machine's own: empty).
SHADOW_PREFIX=
SUBGID="$SHADOW_PREFIX/etc/subgid"
# A pool of drives as they are (pool-join): mergerfs's options for its join (design D1 3; RULINGS: inodecalc
# hybrid-hash keeps both names of a hard link one inode, FUSE passthrough keeps a read error an error, D1 E9), and the
# one release of mergerfs a server runs, pinned by version and SHA-256 here alone: programs-install fetches exactly
# that file from mergerfs's own releases and installs nothing whose SHA-256 differs (Debian 13 ships 2.40.2, which has
# no passthrough). minfreespace keeps 15 GiB of every member free: a member short of it takes no new file. posix_acl
# (since 57) hands the kernel an entry's ACL, so a group it names reaches a program through the join (access_walk).
# never-forget-nodes (since 92) keeps what a computer holds of it by NFS good: without it the kernel, short of memory,
# forgot a folder a computer stood in, which then was a stale file handle there until it was entered again (measured on
# Daystrom 2027-01-02; about 150 bytes for each file looked up through the join, until it is removed).
JOIN_OPTIONS=allow_other,category.create=mfs,minfreespace=15G,func.readdir=cosr,cache.files=auto-full,passthrough.io=rw,cache.readdir=true,inodecalc=hybrid-hash,posix_acl=true,never-forget-nodes=true
MERGERFS_VERSION=2.42.0
MERGERFS_SHA256=07241c090b33c56d07f09930bf71e3bfa1da86c326a3558b35d7ceaae7520337
# The file mergerfs_release fetched, and why it could not.
MERGERFS_FILE=""
MERGERFS_SAID=""
# Where the udev rule of a pool's member marks the moment its filesystem left (pool-join lost): one file per member,
# holding the epoch second; gone at the next boot, as the join itself is.
POOL_LOST=/run/hohenheim/pool-lost
# How long one member of such a pool may take to mount, and the join after its members: a large, nearly full Btrfs
# drive with the old free-space cache took 63 s alone and 79 s beside four others at boot (Gobelijn, 20 TB,
# 2026-12-16), against systemd's default 90 s that would fail it and keep the pool closed.
JOIN_MOUNT_TIMEOUT=15min
# The account a shared folder's files are reached as from outside (volume-files, since 35): no login and no home,
# made by the helper the first time it is needed, in no group but its own, given a folder's groups only for one verb.
FILES_USER=hohenheim-files
# Where volume-repair holds one lock per folder (since 40), so two repairs of one folder never walk it at once.
REPAIR_LOCKS=/run/hohenheim-repair
# The whole disks an operator allowed a pool since install, one serial per line (pool-admit: a making that named the
# drive under confirm), which pool_disk honours as it does POOL_DRIVES; the service reads it through pool-drives.
POOL_ADMITTED=/etc/hohenheim/pool-admitted

refuse() {
    printf 'hohenheim-helper: refused: %s\n' "$*" >&2
    exit 77
}

# The machine's own mount namespace, whoever called: Hohenheim's service runs under ProtectSystem=full and
# PrivateTmp=true, which mount /usr, /boot and /etc read-only for it and for every process it starts, this helper
# too when the service calls it on its own machine through sudo. Root leaves that view here, once, before any verb,
# so every verb does from the service exactly what it does over SSH; a helper that cannot leave it refuses in words
# before any work. The service itself keeps its sandbox.
# AIDEV-NOTE: no verb takes a path under /tmp or /var/tmp (the service's private ones): volume paths lie on the
# storage areas and pool mounts, which both namespaces share, and payloads (volume-read, volume-write, nft-apply)
# travel on stdin and stdout, which the re-entry keeps. The marker only stops a second re-entry; a caller that sets
# it can only make the helper refuse. Re-entered by its own path, $0, which sudo gives as the granted file.
machine_ns="$(readlink /proc/1/ns/mnt 2>/dev/null)" \
    || refuse "the machine's own mount namespace cannot be read, so this helper cannot work where the machine is writable; nothing was done"
if [ "$(readlink /proc/self/ns/mnt)" != "$machine_ns" ]; then
    [ "${HOHENHEIM_HELPER_ENTERED:-}" != yes ] \
        || refuse "this helper is still in a restricted mount namespace after entering the machine's own; nothing was done"
    nsenter --mount=/proc/1/ns/mnt -- true </dev/null >/dev/null 2>&1 \
        || refuse "this helper runs in a restricted mount namespace (the service's sandbox) and cannot enter the machine's own; nothing was done"
    export HOHENHEIM_HELPER_ENTERED=yes
    exec nsenter --mount=/proc/1/ns/mnt -- "$0" "$@"
fi
unset HOHENHEIM_HELPER_ENTERED machine_ns

# Where a shared folder of another machine is mounted (remote-mount): $REMOTE_ROOT/sf<its record's number>, each an
# empty directory made immutable before anything is mounted on it, so nothing lands on this machine's disk while that
# folder is not mounted there. Each folder's changes take a lock of its own in REMOTE_LOCKS, so a folder whose machine
# hangs never holds another's, and this machine's Kerberos takes one too; the credentials and keytabs passing through
# are written there, a folder only root reads.
REMOTE_ROOT=/srv/hohenheim/remote
REMOTE_LOCKS=/run/hohenheim-remote
# How long one step that touches a mount may take (its mount point's state, listing and flags, mount, umount, df,
# stat) before it is stopped, and the seconds after that before it is killed: a hung mount holds its step, never the
# helper.
REMOTE_STEP=10
REMOTE_KILL=2
# How long a change of one folder (or of this machine's Kerberos) waits for another change of it to end.
REMOTE_LOCK_WAIT=20
# The NFS security flavours the remote-mount arm mounts with: by address, or Kerberos (krb5 signs in, krb5i also checks
# every message, krb5p also encrypts it) once remote-kerberos gave this machine its realm and keytab.
REMOTE_NFS_SECURITIES="sys krb5 krb5i krb5p"
# This machine's Kerberos for NFS (remote-kerberos): its own krb5.conf and keytab, never /etc/krb5.conf or
# /etc/krb5.keytab, which belong to whoever else uses Kerberos here; rpc.gssd is pointed at them by a drop-in. Its
# state file records what the first set found and changed, which clear puts back.
KERBEROS_DIR=/etc/hohenheim/kerberos
KERBEROS_GSSD=/etc/systemd/system/rpc-gssd.service.d/hohenheim.conf
KERBEROS_NFS_CONF=/etc/nfs.conf.d/hohenheim-gssd.conf
# The most base64 a keytab may come as on stdin (64 KiB); a longer one is refused, never cut.
KERBEROS_KEYTAB_MAX=65536
# The machine's own name list, which holds a block of the helper's own (between HOSTS_BEGIN and HOSTS_END): one line
# per folder of another machine given by name at an address (an nfs folder's addr= option), "<address> <name> # sf<n>",
# written by its mount and taken away by its unmount, so neither DNS nor a hand-written line is ever needed for it.
# AIDEV-NOTE: the name must resolve on this machine, an address beside it is not enough (measured on daystrom
# 2026-12-06, Debian 13, nfs-utils 2.8.3): mount.nfs looks the source's name up and replaces any addr= with what it
# found, and rpc.gssd's machine credential, which a krb5* mount's own lookups as root need, calls getaddrinfo on the
# server's name whatever avoid-dns says ("getaddrinfo(nas) failed", the mount then "Couldn't follow remote path").
# With the line, the name is what the NFS client and rpc.gssd carry, so the principal stays nfs/<name>.
HOSTS_FILE=/etc/hosts
HOSTS_BEGIN='# hohenheim: shared folders of other machines by name at an address (its helper writes this block)'
HOSTS_END='# hohenheim: end of the shared folders of other machines'
# One empty file per package programs-install installed itself, named after the package: what this helper may later
# treat as its own (kerberos_set closes rpcbind only where it installed nfs-common, which brought rpcbind along).
PROGRAMS_INSTALLED=/etc/hohenheim/programs-installed
# Hohenheim's record that it masked rpcbind (kerberos_set, or since 92 files-serve, whose record says served): a file of
# its own, written atomically before the mask and removed after the unmask, never a line of a file another step
# rewrites, so no set that fails between keeps a mask without it. Only where it exists does clear or an NFS 3 mount unmask rpcbind: a mask without it is not Hohenheim's.
RPCBIND_CLOSED=/etc/hohenheim/rpcbind-closed
# Why a set left rpcbind open (rpcbind_kept), the first word of "rpcbind kept <why> [<detail>]": the one list the
# controller says each of in words (PrivilegedHelperDriftTest binds them to its microcopy).
RPCBIND_KEPT_WHY="not-installed masked-by-other unreadable not-ours nfs3-mount nfs3-listed autofs nis exports programs not-closed"
# A server serving its shared folders to computers over SMB (files-serve): the one file of Samba's settings this helper
# writes, which smb.conf includes by the one line SERVE_INCLUDE (and nothing else, SERVE_SMB_TEXT); the window of
# numbers its accounts are given, the mark in each account's comment by which it removes no account it did not make, the
# prefix of the name it gives a shared folder's group so an account can be its member, the rule of an account's name
# (ServedState.ACCOUNT_RULE: PrivilegedHelperDriftTest binds the two), its lock, and the folder, root's alone, an import
# of NT hashes lies in for the moment pdbedit reads it.
SERVE_CONF=/etc/samba/hohenheim.conf
SERVE_SMB_CONF=/etc/samba/smb.conf
SERVE_INCLUDE="include = $SERVE_CONF"
SERVE_UID_FIRST=9001
SERVE_UID_LAST=9999
SERVE_MARK='hohenheim served account'
SERVE_GROUP_PREFIX=hohenheim-
SERVE_ACCOUNT_RULE='^[a-z][a-z0-9_-]{0,30}$'
SERVE_LOCK=/run/hohenheim-serve.lock
SERVE_IMPORTS=/run/hohenheim-serve
# The import pdbedit reads, while it lies there, so the helper's end removes it whatever ended it.
SERVE_IMPORT=""
# Samba's own settings file as files-serve writes it whole (since 46): nothing but the one line including SERVE_CONF,
# so no section or setting Hohenheim did not write (Debian's [homes], [printers], [print$]) is ever in force; and where
# the file it first replaced, the packaged one, is kept beside it once, never overwritten again.
SERVE_SMB_TEXT="# Written whole by hohenheim-helper files-serve, Samba's settings all in $SERVE_CONF; do not edit.
$SERVE_INCLUDE"
SERVE_PACKAGED=/etc/samba/smb.conf.packaged
# A server opening shared folders by NFS (files-serve, since 92): nfsd's settings, its exports and the drop-in ordering
# nfs-server after their mounts, each written whole; where rpc.mountd keeps what it answers, and nfsd's own files.
NFS_CONF=/etc/nfs.conf.d/hohenheim-nfsd.conf
NFS_EXPORTS=/etc/exports.d/hohenheim.exports
NFS_ORDER=/etc/systemd/system/nfs-server.service.d/order-with-mounts.conf
NFS_ETAB=/var/lib/nfs/etab
NFSD=/proc/fs/nfsd

# Sets REMOTE_POINT to the mount point of the shared folder of another machine named $1: sf, then its record's number.
remote_point() {
    local plain='^sf[1-9][0-9]{0,8}$'
    [[ "$1" =~ $plain ]] || refuse "'$1' is not the name of a shared folder of another machine"
    REMOTE_POINT="$REMOTE_ROOT/$1"
}

# Runs "$@" as one step on a mount: stopped after REMOTE_STEP seconds and killed REMOTE_KILL seconds later, its status
# then 124 or 137.
remote_step() {
    timeout -k "$REMOTE_KILL" "$REMOTE_STEP" "$@"
}

# Takes lock $1 of REMOTE_LOCKS on descriptor 8 within $2 seconds, or refuses naming what it guards ($3).
remote_lock() {
    [ ! -L "$REMOTE_LOCKS" ] || refuse "'$REMOTE_LOCKS' lies through a symlink"
    mkdir -p -m 0700 -- "$REMOTE_LOCKS" || refuse "'$REMOTE_LOCKS' cannot be made"
    exec 8>"$REMOTE_LOCKS/$1.lock" || refuse "the lock of $3 cannot be opened"
    flock -w "$2" 8 || refuse "another change of $3 works on this machine now; nothing was done"
}

# Sets REMOTE_HELD to the source mounted at REMOTE_POINT, read from the mount table, which never touches the mount
# itself; empty while nothing is mounted there.
remote_held() {
    REMOTE_HELD="$(remote_step awk -v point="$REMOTE_POINT" '$5 == point {
        for (i = 7; i <= NF; i++) if ($i == "-") { print $(i + 2); exit } }' /proc/self/mountinfo)" || REMOTE_HELD=""
}

# Prints the mount points of this machine's NFS mounts signed in with Kerberos: $1 ours, those under REMOTE_ROOT, or
# elsewhere, every other one; one line, separated by spaces.
kerberos_mounts() {
    awk -v root="$REMOTE_ROOT/" -v want="$1" '{
        for (i = 7; i <= NF; i++) if ($i == "-") break
        if (($(i + 1) == "nfs" || $(i + 1) == "nfs4") && $(i + 3) ~ /(^|,)sec=krb5/) {
            if ((want == "ours") == (index($5, root) == 1)) print $5
        }
    }' /proc/self/mountinfo | tr '\n' ' ' | sed 's/ $//'
}

# Prints idmapd.conf's Domain, nothing where it names none.
idmapd_domain() {
    [ -f /etc/idmapd.conf ] || return 0
    awk -F'=' '/^[ \t]*Domain[ \t]*=/ { v = $2; gsub(/^[ \t]+|[ \t]+$/, "", v); print v; exit }' /etc/idmapd.conf
}

# Prints the value of key $1 in this machine's Kerberos state, nothing for none.
kerberos_state() {
    [ -f "$KERBEROS_DIR/state" ] || return 0
    awk -F'=' -v key="$1" '$1 == key { print substr($0, length(key) + 2); exit }' "$KERBEROS_DIR/state"
}

# Sets KERBEROS_KEYTAB to the base64 keytab on stdin, refusing one longer than KERBEROS_KEYTAB_MAX ($1 says what was
# then left undone).
kerberos_keytab_in() {
    KERBEROS_KEYTAB="$(head -c $((KERBEROS_KEYTAB_MAX + 2)))"
    [ "${#KERBEROS_KEYTAB}" -le "$KERBEROS_KEYTAB_MAX" ] \
        || refuse "the keytab is longer than $KERBEROS_KEYTAB_MAX characters of base64; $1"
}

# Prints how rpcbind's units stand, read from systemd's LoadState (a "systemctl cat" fails alike for a masked, a missing
# and an unreadable unit): absent where neither is installed, masked where either is masked, loaded, or unreadable.
rpcbind_units() {
    local socket service
    socket="$(systemctl show -p LoadState --value rpcbind.socket 2>/dev/null)" || { echo unreadable; return 0; }
    service="$(systemctl show -p LoadState --value rpcbind.service 2>/dev/null)" || { echo unreadable; return 0; }
    case "$socket $service" in
        masked\ *|*\ masked) echo masked ;;
        "not-found not-found") echo absent ;;
        "loaded loaded"|"loaded not-found"|"not-found loaded") echo loaded ;;
        *) echo unreadable ;;
    esac
}

# Whether /etc/fstab or a mount unit of systemd's lists an NFS mount that is not NFS 4 (type nfs without vers=4 may fall
# back to NFS 3), mounted or not: prints where, status 0; 1 for none; 2 where they cannot be read.
# AIDEV-NOTE: the helper runs under set -f (no globbing) and pipefail, so the units are listed by find and awk alone
# says which one: a head cutting awk off would kill it with SIGPIPE.
rpcbind_nfs3_listed() {
    local dir listing unit status=0 dirs=() units=()
    if [ -e /etc/fstab ]; then
        awk '$1 !~ /^#/ && $3 == "nfs" && $4 !~ /(^|,)(nfs)?vers=4/ { found = 1 } END { exit !found }' /etc/fstab \
            || status=$?
        case "$status" in
            0) echo /etc/fstab; return 0 ;;
            1) ;;
            *) return 2 ;;
        esac
    fi
    for dir in /etc/systemd/system /run/systemd/system /usr/local/lib/systemd/system /usr/lib/systemd/system; do
        if [ -d "$dir" ]; then
            dirs+=("$dir")
        fi
    done
    [ "${#dirs[@]}" -gt 0 ] || return 1
    listing="$(find "${dirs[@]}" -maxdepth 1 -name '*.mount' 2>/dev/null)" || return 2
    [ -n "$listing" ] || return 1
    mapfile -t units <<< "$listing"
    status=0
    unit="$(awk 'function judge() { if (type == "nfs" && options !~ /(^|,)(nfs)?vers=4/ && !found) { print name; found = 1 }
                     type = ""; options = "" }
                 FNR == 1 { judge(); name = FILENAME }
                 /^[ \t]*Type[ \t]*=/ { type = $0; sub(/^[^=]*=[ \t]*/, "", type); sub(/[ \t]+$/, "", type) }
                 /^[ \t]*Options[ \t]*=/ { options = $0; sub(/^[^=]*=[ \t]*/, "", options) }
                 END { judge(); exit !found }' "${units[@]}")" || status=$?
    case "$status" in
        0) echo "$unit"; return 0 ;;
        1) return 1 ;;
        *) return 2 ;;
    esac
}
# Prints why rpcbind (port 111) stays open beside this machine's Kerberos for NFS, one word of RPCBIND_KEPT_WHY and
# what it names, nothing when it may be closed: only where this helper installed nfs-common, which brought rpcbind
# along, and nothing here uses or may use rpcbind; whatever cannot be read keeps it open.
# AIDEV-NOTE: NFS 4 with Kerberos needs no rpcbind, NFS 3 does (measured on daystrom 2026-12-07, Debian 13, nfs-utils
# 2.8.3: with rpcbind.socket and rpcbind.service masked a sec=krb5p vers=4.2 mount mounted and read, a vers=3 mount
# failed "rpc.statd is not running but is required for remote locking"). nfs-common Depends on rpcbind, whose socket
# listens on 0.0.0.0:111 and [::]:111 from its install on.
rpcbind_kept() {
    local programs others listed status=0 state
    case "$(rpcbind_units)" in
        absent) echo not-installed; return 0 ;;
        masked) echo masked-by-other; return 0 ;;
        unreadable) echo "unreadable its units"; return 0 ;;
    esac
    [ -f "$PROGRAMS_INSTALLED/nfs-common" ] || { echo not-ours; return 0; }
    if awk '{ for (i = 7; i <= NF; i++) if ($i == "-") break; if ($(i + 1) == "nfs") found = 1 }
            END { exit !found }' /proc/self/mountinfo; then
        echo nfs3-mount
        return 0
    fi
    listed="$(rpcbind_nfs3_listed)" || status=$?
    case "$status" in
        0) echo "nfs3-listed $listed"; return 0 ;;
        1) ;;
        *) echo "unreadable the mounts listed"; return 0 ;;
    esac
    for state in autofs ypbind; do
        case "$(systemctl show -p LoadState --value "$state.service" 2>/dev/null)" in
            not-found) ;;
            loaded|masked) [ "$state" = autofs ] && echo autofs || echo nis; return 0 ;;
            *) echo "unreadable $state.service"; return 0 ;;
        esac
    done
    if [ -x /usr/sbin/automount ]; then
        echo autofs
        return 0
    fi
    if [ -e /etc/yp.conf ]; then
        echo nis
        return 0
    fi
    # The NFS server Hohenheim runs itself (files-serve) answers NFS 4.2 alone, which asks rpcbind nothing.
    if [ -n "$(nfs_foreign)" ]; then
        echo exports
        return 0
    fi
    programs="$(timeout 5 rpcinfo -p 127.0.0.1 2>/dev/null)" || { echo "unreadable rpcinfo"; return 0; }
    others="$(printf '%s\n' "$programs" | awk 'NR > 1 && $1 != 100000 && !seen[$1]++ {
        printf "%s%s", sep, ($5 != "" ? $5 : $1); sep = "," }')"
    [ -z "$others" ] || echo "programs $others"
}

# Masks rpcbind where rpcbind_kept found nothing that needs it: the record first (RPCBIND_CLOSED, written atomically),
# then the mask, so no failure between leaves a mask without it; a mask that fails is undone and the record taken away.
# Prints why it stays open, nothing once closed. $1 is what the record says: served while files-serve wants it closed
# whatever becomes of this machine's Kerberos, closed (nothing given) for Kerberos alone.
rpcbind_close() {
    local fresh
    fresh="$(mktemp -- "$RPCBIND_CLOSED.XXXXXX")" && printf '%s\n' "${1:-closed}" > "$fresh" && mv -fT -- "$fresh" "$RPCBIND_CLOSED" \
        || { rm -f -- "${fresh:-}"; echo "unreadable its record"; return 0; }
    if ! systemctl mask --now rpcbind.socket rpcbind.service >/dev/null 2>&1; then
        systemctl unmask rpcbind.socket rpcbind.service >/dev/null 2>&1 \
            && systemctl start rpcbind.socket >/dev/null 2>&1 && rm -f -- "$RPCBIND_CLOSED"
        echo not-closed
    fi
}

# Opens rpcbind again where Hohenheim's record says it closed it, the record removed only once it runs again; refuses
# with $1 where it does not start. Nothing where there is no record: a mask without it is someone else's.
rpcbind_open() {
    [ -f "$RPCBIND_CLOSED" ] || return 0
    systemctl unmask rpcbind.socket rpcbind.service >/dev/null 2>&1 \
        && systemctl start rpcbind.socket rpcbind.service >/dev/null 2>&1 \
        || refuse "$1"
    rm -f -- "$RPCBIND_CLOSED"
}

# Opens rpcbind again as the machine's Kerberos goes (rpcbind_open), unless files-serve closed it for itself too.
rpcbind_given_back() {
    [ "$(cat -- "$RPCBIND_CLOSED" 2>/dev/null)" = served ] || rpcbind_open "$1"
}

# Sets key $1 of this machine's Kerberos state to $2, written whole beside it and moved over it; nothing without a state.
kerberos_state_put() {
    local state="$KERBEROS_DIR/state" fresh
    [ -f "$state" ] || return 0
    fresh="$(mktemp -- "$state.XXXXXX")" || refuse "this machine's Kerberos state cannot be written"
    { grep -v -- "^$1=" "$state" || true; printf '%s=%s\n' "$1" "$2"; } > "$fresh" && mv -fT -- "$fresh" "$state" \
        || { rm -f -- "$fresh"; refuse "this machine's Kerberos state cannot be written"; }
}

# Opens rpcbind again where kerberos_set closed it, for an NFS 3 mount, which needs it; the state then says an NFS 3
# mount keeps it, which it does until the next set judges again: an unmount never closes it (one judge, the set's).
# Under the Kerberos lock.
rpcbind_reopen() {
    [ -f "$RPCBIND_CLOSED" ] || return 0
    rpcbind_open "rpcbind, which NFS 3 needs, did not start again; nothing was mounted"
    kerberos_state_put rpcbind "kept nfs3-mount"
}

# Holds the Kerberos lock shared on descriptor 7, as a mount does, so this machine's Kerberos stays as it is meanwhile.
kerberos_lock_shared() {
    exec 7>"$REMOTE_LOCKS/kerberos.lock" || refuse "the lock of this machine's Kerberos cannot be opened"
    flock -s -w 20 7 || refuse "another change of this machine's Kerberos works now; nothing was mounted"
}

# Whether $1 is an address a folder's machine may be reached at: an IPv4 dotted quad, or an IPv6 address of eight
# groups (fewer around one ::, an IPv4 tail counting two); never unspecified, "this network" (0.x), loopback (127.x,
# ::1) or loopback mapped into IPv6 (::ffff:127.x).
remote_address_valid() {
    local a="$1" octet='(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])' head="" rest="" tail fill i IFS=$' \t\n'
    local -a left=() right=() groups=() quad=()
    if [[ "$a" =~ ^($octet\.){3}$octet$ ]]; then
        case "$a" in 0.*|127.*) return 1 ;; esac
        return 0
    fi
    [[ "$a" =~ ^[0-9A-Fa-f:.]{2,45}$ ]] && [[ "$a" == *:* ]] && [[ "$a" != *:::* ]] || return 1
    if [[ "$a" == *.* ]]; then
        tail="${a##*:}"
        [[ "$tail" =~ ^($octet\.){3}$octet$ ]] || return 1
        IFS=. read -r -a quad <<< "$tail"
        a="${a%:*}:$(printf '%x:%x' $(( quad[0] * 256 + quad[1] )) $(( quad[2] * 256 + quad[3] )))"
    fi
    if [[ "$a" == *::* ]]; then
        head="${a%%::*}"
        rest="${a#*::}"
        [[ "$rest" != *::* ]] && [[ "$head" != :* ]] && [[ "$rest" != *: ]] || return 1
        [ -z "$head" ] || IFS=: read -r -a left <<< "$head"
        [ -z "$rest" ] || IFS=: read -r -a right <<< "$rest"
        fill=$(( 8 - ${#left[@]} - ${#right[@]} ))
        [ "$fill" -ge 1 ] || return 1
    else
        [[ "$a" != :* ]] && [[ "$a" != *: ]] || return 1
        IFS=: read -r -a left <<< "$a"
        fill=0
    fi
    groups=(${left[@]+"${left[@]}"})
    for (( i = 0; i < fill; i++ )); do groups+=(0); done
    groups+=(${right[@]+"${right[@]}"})
    [ "${#groups[@]}" -eq 8 ] || return 1
    for i in "${groups[@]}"; do
        [[ "$i" =~ ^[0-9A-Fa-f]{1,4}$ ]] || return 1
    done
    for i in 0 1 2 3 4; do
        [ $(( 16#${groups[i]} )) -eq 0 ] || return 0
    done
    case "$(( 16#${groups[5]} )):$(( 16#${groups[6]} )):$(( 16#${groups[7]} ))" in
        0:0:0|0:0:1) return 1 ;;
    esac
    [ $(( 16#${groups[5]} )) -ne 65535 ] || [ $(( 16#${groups[6]} >> 8 )) -ne 127 ] || return 1
    return 0
}

# Checks, puts or takes away folder $2's line in the helper's block of HOSTS_FILE, under the block's own lock, the
# check and the change in one pass ($1): check refuses as put would and writes nothing; put makes the folder's line
# "REMOTE_ADDR REMOTE_HOST # $2"; take takes it away, and the block with its last line. Written beside (owner and mode
# kept) and renamed into place; the file beside is removed whatever ends the helper (remote_mount_cleanup). Refused in
# words, changing nothing: a name of this machine itself (localhost, its own short or full name, any name the file
# gives a loopback address), a line of the machine's own or another folder's giving the name another address, and a
# file whose block is not the helper's own as it writes it (a line like its markers that is not one, a second begin,
# an end without a begin, a begin without an end); markers compare trimmed of spaces and carriage returns.
remote_hosts() {
    local mode="$1" folder="$2" said fresh="" name="" mine undone="nothing was mounted"
    [ "$mode" != take ] || undone="its line stays"
    if [ "$mode" != take ]; then
        [ -n "$REMOTE_ADDR" ] || return 0
        name="${REMOTE_HOST,,}"
        mine="$(uname -n)"
        mine="${mine,,}"
        case "$name" in
            localhost|*.localhost|"$mine"|"${mine%%.*}")
                refuse "'$REMOTE_HOST' names this machine itself; $undone" ;;
        esac
    fi
    exec 6>"$REMOTE_LOCKS/hosts.lock" || refuse "the lock of '$HOSTS_FILE' cannot be opened; $undone"
    flock -w "$REMOTE_LOCK_WAIT" 6 || refuse "another change of '$HOSTS_FILE' works on this machine now; $undone"
    [ ! -L "$HOSTS_FILE" ] || refuse "'$HOSTS_FILE' lies through a symlink; $undone"
    if [ -e "$HOSTS_FILE" ] || [ "$mode" = put ]; then
        if [ "$mode" != check ]; then
            fresh="$(mktemp -- "$HOSTS_FILE.hohenheim.XXXXXX")" || refuse "'$HOSTS_FILE' could not be written; $undone"
            REMOTE_HOSTS_FRESH="$fresh"
        fi
        said="$({ cat -- "$HOSTS_FILE" 2>/dev/null || true; } | awk -v begin="$HOSTS_BEGIN" -v end="$HOSTS_END" \
            -v name="$name" -v addr="${REMOTE_ADDR:-}" -v folder="$folder" -v mode="$mode" -v out="$fresh" '
            function trim(text) { gsub(/^[ \t\r]+|[ \t\r]+$/, "", text); return text }
            {
                text = trim($0)
                if (text == begin) {
                    if (inside || began) {
                        said = "it holds a second begin of the helper'"'"'s block at line " NR; exit
                    }
                    inside = 1; began = 1; next
                }
                if (text == end) {
                    if (!inside) {
                        said = "it holds an end of the helper'"'"'s block without its begin at line " NR; exit
                    }
                    inside = 0; next
                }
                if (index(text, "# hohenheim:") == 1) {
                    said = "line " NR " looks like a line of the helper'"'"'s block but is not one"; exit
                }
                count = split(text, word, /[ \t]+/)
                owner = word[count]
                line = text
                sub(/#.*/, "", line)
                fields = split(trim(line), field, /[ \t]+/)
                for (i = 2; name != "" && i <= fields; i++) {
                    if (tolower(field[i]) != name) continue
                    if (field[1] ~ /^127\./ || field[1] == "::1") {
                        said = "it gives " name " the loopback address " field[1] ", so it names this machine itself"
                        exit
                    }
                    if (field[1] == addr) continue
                    if (!inside) { said = "this machine names " name " " field[1] " already, not " addr; exit }
                    if (owner != folder) {
                        said = "shared folder " owner " gives " name " address " field[1] ", not " addr; exit
                    }
                }
                if (inside) { if (owner != folder) kept[++held] = text }
                else outside[++lines] = $0
            }
            END {
                if (said == "" && inside) said = "the helper'"'"'s block in it has no end"
                if (said != "") { print said; exit }
                if (out == "") exit
                for (i = 1; i <= lines; i++) print outside[i] > out
                if (mode == "put") kept[++held] = addr " " name " # " folder
                if (held) { print begin > out; for (i = 1; i <= held; i++) print kept[i] > out; print end > out }
                close(out)
            }')" || refuse "'$HOSTS_FILE' could not be read; $undone"
        [ -z "$said" ] || refuse "'$HOSTS_FILE': $said; $undone"
        if [ -n "$fresh" ]; then
            if [ -e "$HOSTS_FILE" ] && cmp -s -- "$fresh" "$HOSTS_FILE"; then
                rm -f -- "$fresh"
            else
                if [ -e "$HOSTS_FILE" ]; then
                    chown --reference="$HOSTS_FILE" -- "$fresh" && chmod --reference="$HOSTS_FILE" -- "$fresh" \
                        || refuse "'$HOSTS_FILE' could not be written with its owner and mode; $undone"
                else
                    chmod 0644 -- "$fresh"
                fi
                mv -fT -- "$fresh" "$HOSTS_FILE" || refuse "'$HOSTS_FILE' could not be replaced; $undone"
            fi
            REMOTE_HOSTS_FRESH=""
        fi
    fi
    exec 6>&-
}

# What the remote-mount arm leaves behind whatever ends it: the credentials file, the hosts file being written, and
# the folder's line of HOSTS_FILE written for a mount that did not come about (REMOTE_HOSTS_LINE names its folder).
remote_mount_cleanup() {
    [ -z "${credentials:-}" ] || rm -f -- "$credentials"
    [ -z "${REMOTE_HOSTS_FRESH:-}" ] || rm -f -- "$REMOTE_HOSTS_FRESH"
    if [ -n "${REMOTE_HOSTS_LINE:-}" ]; then
        local folder="$REMOTE_HOSTS_LINE"
        REMOTE_HOSTS_LINE=""
        REMOTE_HOSTS_FRESH=""
        remote_hosts take "$folder"
        [ -z "${REMOTE_HOSTS_FRESH:-}" ] || rm -f -- "$REMOTE_HOSTS_FRESH"
    fi
}

# Sets REMOTE_KIND, REMOTE_SOURCE, REMOTE_HOST, REMOTE_ADDR, REMOTE_PORT, REMOTE_TYPE, REMOTE_ACCOUNT and
# REMOTE_OPTIONS from a folder of another machine: kind $1 (nfs or smb), the machine $2 (a host name, an IPv4 address
# or a bracketed IPv6 one), its folder $3, the version $4, the options $5 ('-' for none, else a comma list of the
# kind's allowed set) and, for smb only, the account $6. nfs: a plain absolute path, by address (sec=sys), version 3,
# 4, 4.0, 4.1 or 4.2, options noatime, nconnect=1..16, rsize=N and wsize=N (N 1024..1048576), and addr=<IPv4 or IPv6>
# for a machine given by name, which is then reached at that address and named so in HOSTS_FILE (REMOTE_ADDR), never
# looked up. smb: a share and folders in it (archive or archive/films), always encrypted (seal), version 3, 3.0, 3.02 or
# 3.1.1, options noatime, uid=N, gid=N, file_mode=0NNN and dir_mode=0NNN, which choose who owns the files as this
# machine shows them (the other machine stores what the account writes as the account). Every mount is hard (an app's
# reads and writes wait while the machine is away), nosuid and nodev; no other option is ever passed. The options are
# split with globbing off (the helper's own set -f, never turned back on), so no file name of the working folder ever
# stands in for one.
remote_spec() {
    local kind="$1" host="$2" folder="$3" version="$4" options="$5" account="${6:-}" option value extra=""
    local name='^[A-Za-z0-9]([A-Za-z0-9-]{0,62})(\.[A-Za-z0-9]([A-Za-z0-9-]{0,62}))*$' v6='^\[[0-9A-Fa-f:.]{2,45}\]$'
    local path='^/[A-Za-z0-9._@+/-]{1,1023}$' share='^[A-Za-z0-9._@+$-]{1,80}(/[A-Za-z0-9._@+$-]{1,255}){0,16}$'
    local user='^[A-Za-z0-9][A-Za-z0-9._@-]{0,63}$' streams='^([1-9]|1[0-6])$' block='^[1-9][0-9]{3,6}$'
    local number='^(0|[1-9][0-9]{0,9})$' mode='^0[0-7]{3}$'
    local octet='(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])' secured=""
    local v4="^($octet\\.){3}$octet\$"
    REMOTE_ADDR=""
    if [[ "$host" =~ $v6 ]]; then
        REMOTE_HOST="${host:1:${#host}-2}"
    elif [[ "$host" =~ $name ]] && [ "${#host}" -le 253 ]; then
        REMOTE_HOST="$host"
    else
        refuse "'$host' is not a machine's name or address"
    fi
    case "$kind" in
        nfs)
            [[ "$folder" =~ $path ]] || refuse "'$folder' is not a plain absolute path"
            case "$folder/" in
                *//*|*/./*|*/../*) refuse "'$folder' is not a plain absolute path" ;;
            esac
            case "$version" in
                3|4|4.0|4.1|4.2) ;;
                *) refuse "'$version' is not an NFS version (3, 4, 4.0, 4.1 or 4.2)" ;;
            esac
            REMOTE_TYPE=nfs
            REMOTE_PORT=2049
            REMOTE_SOURCE="$host:$folder"
            REMOTE_ACCOUNT=""
            REMOTE_OPTIONS="vers=$version,hard,nosuid,nodev"
            ;;
        smb)
            [[ "$folder" =~ $share ]] || refuse "'$folder' is not a share and plain folders in it"
            case "/$folder/" in
                */./*|*/../*) refuse "'$folder' is not a share and plain folders in it" ;;
            esac
            case "$version" in
                3|3.0|3.02|3.1.1) ;;
                *) refuse "'$version' is not an SMB 3 version (3, 3.0, 3.02 or 3.1.1)" ;;
            esac
            [[ "$account" =~ $user ]] || refuse "'$account' is not a plain account name"
            REMOTE_TYPE=cifs
            REMOTE_PORT=445
            REMOTE_SOURCE="//$host/$folder"
            REMOTE_ACCOUNT="$account"
            REMOTE_OPTIONS="vers=$version,seal,hard,nosuid,nodev"
            ;;
        *) refuse "'$kind' is not a kind of folder this helper mounts" ;;
    esac
    REMOTE_KIND="$kind"
    # NFS's security flavour: sec=sys (by address) unless an option names another of REMOTE_NFS_SECURITIES; krb5,
    # krb5i and krb5p join that set once the machine is given a keytab, rpc.gssd and its idmapd domain.
    local security=sys
    if [ "$options" != - ]; then
        local IFS=,
        for option in $options; do
            value="${option#*=}"
            case "$kind:$option" in
                nfs:noatime|smb:noatime) ;;
                nfs:sec=*)
                    [ -z "$secured" ] || refuse "'$option' is a second security beside '$secured'"
                    secured="$option"
                    case " $REMOTE_NFS_SECURITIES " in
                        *" $value "*) security="$value" ;;
                        *) refuse "'$option' is not a security this helper mounts NFS with ($REMOTE_NFS_SECURITIES)" ;;
                    esac
                    [ "$security" = sys ] || [ -s "$KERBEROS_DIR/krb5.keytab" ] \
                        || refuse "'$option' needs this machine's Kerberos settings first (remote-kerberos); nothing was mounted"
                    continue
                    ;;
                nfs:nconnect=*) [[ "$value" =~ $streams ]] || refuse "'$option' is not nconnect=1..16" ;;
                nfs:addr=*)
                    remote_address_valid "$value" \
                        || refuse "'$option' is not addr=<another machine's IPv4 or IPv6 address>"
                    [ -z "$REMOTE_ADDR" ] || refuse "'$option' is a second address"
                    [[ ! "$host" =~ $v4 ]] && [[ ! "$host" =~ $v6 ]] \
                        || refuse "'$host' is an address already; addr= is for a machine given by its name"
                    REMOTE_ADDR="$value"
                    ;;
                nfs:rsize=*|nfs:wsize=*)
                    [[ "$value" =~ $block ]] && [ "$value" -ge 1024 ] && [ "$value" -le 1048576 ] \
                        || refuse "'$option' is not ${option%%=*}=1024..1048576"
                    ;;
                smb:uid=*|smb:gid=*)
                    [[ "$value" =~ $number ]] && [ "$value" -le 4294967294 ] \
                        || refuse "'$option' is not ${option%%=*}=<a number>"
                    ;;
                smb:file_mode=*|smb:dir_mode=*)
                    [[ "$value" =~ $mode ]] || refuse "'$option' is not ${option%%=*}=0NNN"
                    ;;
                *) refuse "'$option' is not an option this helper mounts a $kind folder with" ;;
            esac
            extra="$extra,$option"
        done
    fi
    REMOTE_OPTIONS="$REMOTE_OPTIONS$extra"
    REMOTE_SECURITY=""
    if [ "$kind" = nfs ]; then
        REMOTE_OPTIONS="$REMOTE_OPTIONS,sec=$security"
        REMOTE_SECURITY="$security"
    fi
}

# Writes this machine's Kerberos for NFS from realm $1, domain $2 (the idmapd domain owners are mapped by name in) and
# KDCs $3 (a comma list of names or addresses, each with an optional :port), the host keytab coming base64 on stdin:
# KERBEROS_DIR's krb5.conf and keytab, rpc.gssd pointed at them (its keytab-file in nfs.conf.d, KRB5_CONFIG and its
# start condition in a drop-in), idmapd.conf's Domain (its first text kept beside), then rpc.gssd restarted.
# AIDEV-NOTE: never a silent take-over of what is not Hohenheim's: rpc.gssd running without Hohenheim's drop-in, NFS
# mounts with Kerberos outside REMOTE_ROOT, or an idmapd Domain naming another domain that Hohenheim did not write are
# each named and refused, unless $4 is take-over (or an earlier set took it over), which the state records. The first
# set records what it found (whether rpc.gssd ran, which folders it made) so clear puts back exactly that.
kerberos_set() {
    local realm='^[A-Z0-9]([A-Z0-9.-]{0,252})$' domain='^[a-z0-9]([a-z0-9-]{0,62})(\.[a-z0-9]([a-z0-9-]{0,62}))*$'
    local kdc='^[A-Za-z0-9]([A-Za-z0-9.-]{0,252})(:[1-9][0-9]{0,4})?$' one kdcs="" fresh listed found="" current
    local state="$KERBEROS_DIR/state" ours=no wrote="" taken elsewhere gssd_was conf_dir dropin_dir kept
    [[ "$1" =~ $realm ]] || refuse "'$1' is not a Kerberos realm (capitals, digits, dots and dashes)"
    [[ "$2" =~ $domain ]] || refuse "'$2' is not a domain name"
    IFS=, read -r -a listed <<< "$3"
    [ "${#listed[@]}" -ge 1 ] && [ "${#listed[@]}" -le 8 ] || refuse "give one to eight KDCs"
    for one in "${listed[@]}"; do
        [[ "$one" =~ $kdc ]] || refuse "'$one' is not a KDC's name or address"
        kdcs="$kdcs        kdc = $one"$'\n'
    done
    kerberos_keytab_in "nothing was changed"
    command -v kinit >/dev/null 2>&1 && command -v klist >/dev/null 2>&1 \
        || refuse "kinit is missing (package krb5-user); nothing was changed"
    command -v rpc.gssd >/dev/null 2>&1 || refuse "rpc.gssd is missing (package nfs-common); nothing was changed"
    [ ! -L /etc/hohenheim ] && [ ! -L "$KERBEROS_DIR" ] || refuse "'$KERBEROS_DIR' lies through a symlink"
    if [ -f "$state" ]; then
        ours=yes
        wrote="$(kerberos_state domain)"
    fi
    taken="$(kerberos_state taken_over)"
    if systemctl is-active --quiet rpc-gssd && [ ! -f "$KERBEROS_GSSD" ]; then
        found="rpc.gssd runs with settings Hohenheim did not write"
    fi
    elsewhere="$(kerberos_mounts elsewhere)"
    [ -z "$elsewhere" ] || found="${found:+$found; }NFS mounts with Kerberos that Hohenheim did not make: $elsewhere"
    current="$(idmapd_domain)"
    if [ -n "$current" ] && [ "$current" != "$2" ] && { [ "$ours" = no ] || [ "$current" != "$wrote" ]; }; then
        found="${found:+$found; }idmapd's Domain is $current"
    fi
    if [ -n "$found" ]; then
        [ "$4" = take-over ] || [ "$taken" = yes ] \
            || refuse "this machine's NFS Kerberos is not Hohenheim's: $found; nothing was changed (take_over takes it over)"
        taken=yes
    fi
    mkdir -p -m 0755 -- "$KERBEROS_DIR"
    fresh="$(mktemp -- "$KERBEROS_DIR/keytab.XXXXXX")" || refuse "the keytab could not be written; nothing was changed"
    trap 'rm -f -- "${fresh:-}"' EXIT
    printf '%s' "$KERBEROS_KEYTAB" | base64 -d > "$fresh" 2>/dev/null && [ -s "$fresh" ] \
        || refuse "the keytab is not base64; nothing was changed"
    KRB5_CONFIG=/dev/null klist -k -t "$fresh" >/dev/null 2>&1 || refuse "the keytab is not a keytab; nothing was changed"
    if [ "$ours" = no ]; then
        # What the first set finds, before it changes anything: what clear puts back.
        gssd_was=no
        systemctl is-active --quiet rpc-gssd && gssd_was=yes
        conf_dir=no
        [ -d "${KERBEROS_NFS_CONF%/*}" ] || conf_dir=yes
        dropin_dir=no
        [ -d "${KERBEROS_GSSD%/*}" ] || dropin_dir=yes
        cp -p -- /etc/idmapd.conf "$KERBEROS_DIR/idmapd.conf.orig" 2>/dev/null || : > "$KERBEROS_DIR/idmapd.conf.orig"
    else
        gssd_was="$(kerberos_state gssd_was_active)"
        conf_dir="$(kerberos_state nfs_conf_dir_made)"
        dropin_dir="$(kerberos_state gssd_dropin_dir_made)"
    fi
    printf 'gssd_was_active=%s\nnfs_conf_dir_made=%s\ngssd_dropin_dir_made=%s\ntaken_over=%s\ndomain=%s\n' \
        "$gssd_was" "$conf_dir" "$dropin_dir" "${taken:-no}" "$2" > "$state"
    chmod 0600 -- "$fresh"
    mv -fT -- "$fresh" "$KERBEROS_DIR/krb5.keytab"
    printf '[libdefaults]\n    default_realm = %s\n    dns_lookup_kdc = false\n    dns_lookup_realm = false\n' "$1" \
        > "$KERBEROS_DIR/krb5.conf"
    printf '    rdns = false\n    dns_canonicalize_hostname = false\n\n[realms]\n    %s = {\n%s    }\n\n' "$1" "$kdcs" \
        >> "$KERBEROS_DIR/krb5.conf"
    printf '[domain_realm]\n    .%s = %s\n    %s = %s\n' "$2" "$1" "$2" "$1" >> "$KERBEROS_DIR/krb5.conf"
    mkdir -p -- "${KERBEROS_NFS_CONF%/*}" "${KERBEROS_GSSD%/*}"
    printf '[gssd]\nkeytab-file=%s\navoid-dns=1\n' "$KERBEROS_DIR/krb5.keytab" > "$KERBEROS_NFS_CONF"
    printf '[Unit]\nConditionPathExists=\nConditionPathExists=%s\n\n[Service]\nEnvironment=KRB5_CONFIG=%s\n' \
        "$KERBEROS_DIR/krb5.keytab" "$KERBEROS_DIR/krb5.conf" > "$KERBEROS_GSSD"
    if grep -qE '^[#; ]*Domain[ ]*=' /etc/idmapd.conf 2>/dev/null; then
        sed -i -E "0,/^[#; ]*Domain[ ]*=.*/s//Domain = $2/" /etc/idmapd.conf
    elif grep -q '^\[General\]' /etc/idmapd.conf 2>/dev/null; then
        sed -i -E "s/^\[General\]$/[General]\nDomain = $2/" /etc/idmapd.conf
    else
        printf '[General]\nDomain = %s\n' "$2" >> /etc/idmapd.conf
    fi
    systemctl daemon-reload
    systemctl restart rpc-gssd || refuse "rpc.gssd did not start with these settings"
    nfsidmap -c >/dev/null 2>&1 || true
    # Port 111 closes only where nothing here needs rpcbind (rpcbind_kept); once closed it stays closed until clear,
    # or until an NFS 3 mount opens it again (rpcbind_reopen). A record whose mask is gone (a set that died between
    # the two) is judged again.
    if [ -f "$RPCBIND_CLOSED" ] && [ "$(rpcbind_units)" != masked ]; then
        rm -f -- "$RPCBIND_CLOSED"
    fi
    kept=""
    if [ ! -f "$RPCBIND_CLOSED" ]; then
        kept="$(rpcbind_kept)"
        [ -n "$kept" ] || kept="$(rpcbind_close)"
    fi
    if [ -z "$kept" ]; then
        kerberos_state_put rpcbind closed
    else
        kerberos_state_put rpcbind "kept $kept"
    fi
}

# Takes this machine's Kerberos for NFS away, refused while a Kerberos folder of Hohenheim's is mounted: exactly what
# the first set changed is put back (idmapd.conf as it was, its own rpc.gssd settings and the folders it made gone, and
# rpcbind open again where a set closed it), and rpc.gssd is stopped only when Hohenheim started it, else started again
# on the machine's own settings.
kerberos_clear() {
    local gssd_was conf_dir dropin_dir
    [ -f "$KERBEROS_DIR/state" ] || { rpcbind_given_back "rpcbind did not start again"; return 0; }
    [ -z "$(kerberos_mounts ours)" ] || refuse "a folder is mounted with Kerberos, so the settings stay"
    gssd_was="$(kerberos_state gssd_was_active)"
    conf_dir="$(kerberos_state nfs_conf_dir_made)"
    dropin_dir="$(kerberos_state gssd_dropin_dir_made)"
    rm -f -- "$KERBEROS_GSSD" "$KERBEROS_NFS_CONF"
    [ "$dropin_dir" != yes ] || rmdir -- "${KERBEROS_GSSD%/*}" 2>/dev/null || true
    [ "$conf_dir" != yes ] || rmdir -- "${KERBEROS_NFS_CONF%/*}" 2>/dev/null || true
    if [ -e "$KERBEROS_DIR/idmapd.conf.orig" ]; then
        if [ -s "$KERBEROS_DIR/idmapd.conf.orig" ]; then
            cat -- "$KERBEROS_DIR/idmapd.conf.orig" > /etc/idmapd.conf
        else
            rm -f -- /etc/idmapd.conf
        fi
    fi
    systemctl daemon-reload
    if [ "$gssd_was" = yes ]; then
        systemctl restart rpc-gssd || refuse "rpc.gssd did not start again on this machine's own settings"
    else
        systemctl stop rpc-gssd 2>/dev/null || true
    fi
    nfsidmap -c >/dev/null 2>&1 || true
    rpcbind_given_back "rpcbind did not start again"
    rm -f -- "$KERBEROS_DIR/krb5.keytab" "$KERBEROS_DIR/krb5.conf" "$KERBEROS_DIR/idmapd.conf.orig" \
        "$KERBEROS_DIR/state"
    rmdir -- "$KERBEROS_DIR" 2>/dev/null || true
}

# Prints this machine's Kerberos for NFS: its realm and domain, none where it has none, whether rpc.gssd runs, whether
# Hohenheim took it over, and rpcbind: closed while Hohenheim's record says it closed it, else kept with why as the
# last set or NFS 3 mount said, untouched without a set.
kerberos_facts() {
    local rpcbind
    if [ -s "$KERBEROS_DIR/krb5.keytab" ]; then
        printf 'kerberos %s %s\n' "$(awk '/default_realm/ {print $3; exit}' "$KERBEROS_DIR/krb5.conf")" \
            "$(idmapd_domain)"
    else
        printf 'kerberos none\n'
    fi
    if systemctl is-active --quiet rpc-gssd; then printf 'gssd active\n'; else printf 'gssd inactive\n'; fi
    printf 'taken-over %s\n' "$( [ "$(kerberos_state taken_over)" = yes ] && echo yes || echo no)"
    if [ -f "$RPCBIND_CLOSED" ]; then
        rpcbind=closed
    else
        rpcbind="$(kerberos_state rpcbind)"
        [ "$rpcbind" != closed ] || rpcbind=""
    fi
    printf 'rpcbind %s\n' "${rpcbind:-untouched}"
}

# Whether the ticket cache $1 holds a ticket of principal $2 that has not ended; sets TICKET_START and TICKET_END.
ticket_valid() {
    local listed start end
    klist -s -c "FILE:$1" 2>/dev/null || return 1
    listed="$(LC_ALL=C klist -c "FILE:$1" 2>/dev/null)" || return 1
    printf '%s\n' "$listed" | grep -qxF "Default principal: $2" || return 1
    start="$(printf '%s\n' "$listed" | awk '/krbtgt\// {print $1" "$2; exit}')"
    end="$(printf '%s\n' "$listed" | awk '/krbtgt\// {print $3" "$4; exit}')"
    start="$(date -d "$start" +%s 2>/dev/null)" && end="$(date -d "$end" +%s 2>/dev/null)" || return 1
    TICKET_START="$start"
    TICKET_END="$end"
}

# Whether the ticket cache $1 holds a ticket of principal $2 not yet halfway through its life; sets TICKET_END.
ticket_fresh() {
    ticket_valid "$1" "$2" || return 1
    [ "$(date +%s)" -lt $(( TICKET_START + (TICKET_END - TICKET_START) / 2 )) ]
}

# Whether the machine of REMOTE_HOST (at REMOTE_ADDR where it has one) answers on its kind's port within $1 seconds;
# a mount never waits past it.
remote_answers() {
    timeout -k 1 "$1" bash -c 'exec 3<>"/dev/tcp/$1/$2"' remote "${REMOTE_ADDR:-$REMOTE_HOST}" "$REMOTE_PORT" \
        >/dev/null 2>&1
}

# Prints what is at REMOTE_POINT: whether REMOTE_SOURCE is mounted there (other: something else is), whether its
# machine answers within three seconds, and while both its size and room, its top folder's owner, group and mode and
# whether this machine's root may write there (the other machine's answer: it may squash root), each a step of three
# seconds. A step that did not end in time says stalled and ends the read, which the controller reads as not known.
remote_facts() {
    local mounted=no answers=no line status REMOTE_STEP=3 REMOTE_KILL=1
    remote_held
    if [ "$REMOTE_HELD" = "$REMOTE_SOURCE" ]; then mounted=yes; elif [ -n "$REMOTE_HELD" ]; then mounted=other; fi
    if remote_answers 3; then answers=yes; fi
    printf 'mounted %s\nanswers %s\n' "$mounted" "$answers"
    if [ "$mounted" != yes ] || [ "$answers" != yes ]; then
        return 0
    fi
    status=0
    line="$(remote_step df -B1 --output=size,avail -- "$REMOTE_POINT" 2>/dev/null)" || status=$?
    if [ "$status" -eq 124 ] || [ "$status" -eq 137 ]; then printf 'stalled yes\n'; return 0; fi
    line="$(printf '%s\n' "$line" | tail -n 1 | tr -s ' ' | sed 's/^ //')"
    [ "$status" -ne 0 ] || [ -z "$line" ] || printf 'space %s\n' "$line"
    status=0
    line="$(remote_step stat -c '%u %g %a' -- "$REMOTE_POINT" 2>/dev/null)" || status=$?
    if [ "$status" -eq 124 ] || [ "$status" -eq 137 ]; then printf 'stalled yes\n'; return 0; fi
    [ "$status" -ne 0 ] || [ -z "$line" ] || printf 'owner %s\n' "$line"
    status=0
    remote_step test -w "$REMOTE_POINT" || status=$?
    case "$status" in
        0) printf 'writable yes\n' ;;
        124|137) printf 'stalled yes\n' ;;
        *) printf 'writable no\n' ;;
    esac
}

# A machine's fans (fan-control, since 47). The fan chips Hohenheim may drive, as <driver>:<module>
# (ThermalSources.FAN_CHIPS, bound by PrivilegedHelperDriftTest); where the kernel lists them; the connectors Hohenheim
# drives, one "<chip> <connector> <mode found>" line each; Hohenheim's last word, a file under /run, so a start of the
# machine has none; how old that word may grow (ServerCooling.LAST_WORD_SECONDS); the unit that sets every connector
# taken to full at the machine's start and while the word is older; the file that loads each chip's module at start.
FAN_CHIPS='nct6106:nct6775 nct6116:nct6775 nct6775:nct6775 nct6776:nct6775 nct6779:nct6775 nct6791:nct6775 nct6792:nct6775 nct6793:nct6775 nct6795:nct6775 nct6796:nct6775 nct6797:nct6775 nct6798:nct6775 nct6799:nct6775'
FAN_HWMON=/sys/class/hwmon
FAN_STATE=/etc/hohenheim/fans
FAN_WORD=/run/hohenheim-fans.word
FAN_WORD_SECONDS=180
FAN_UNIT=hohenheim-fans
FAN_MODULES=/etc/modules-load.d/hohenheim-fans.conf
# The highest each temperature input of the machine read since Hohenheim last set its fans, one "<input>
# <millidegrees>" line each (ServerCooling.PEAK_FILE, which the minute's reading reads): the guard reads them every
# FAN_PEAK_SECONDS while Hohenheim speaks, so a processor that swings in seconds is followed at its peak. Never one of a
# device that sleeps (since 91): reading it wakes a graphics card, which the guard did every 30 seconds.
FAN_PEAK=/run/hohenheim-fans.peak
FAN_PEAK_READS=10
FAN_PEAK_SECONDS=2

# Sets FAN_MODULE to the kernel module of fan chip $1; refuses a chip that is none of FAN_CHIPS.
fan_chip() {
    local entry
    FAN_MODULE=""
    for entry in $FAN_CHIPS; do
        if [ "${entry%%:*}" = "$1" ]; then
            FAN_MODULE="${entry#*:}"
            return 0
        fi
    done
    refuse "'$1' is no fan chip Hohenheim drives"
}

# Sets FAN_DIR to the one hwmon folder of chip $1 the kernel lists, empty for none; refuses two of that name. The
# folder is found here, never given: only its pwm<n> and pwm<n>_enable are ever written.
fan_dir() {
    local dir count=0
    FAN_DIR=""
    while IFS= read -r dir; do
        [ -n "$dir" ] || continue
        if [ "$(cat -- "$dir/name" 2>/dev/null || true)" = "$1" ]; then
            count=$((count + 1))
            FAN_DIR="$dir"
        fi
    done <<< "$(set +f; for dir in "$FAN_HWMON"/hwmon*; do [ -e "$dir/name" ] && printf '%s\n' "$dir"; done; true)"
    [ "$count" -le 1 ] || refuse "this machine has $count fan chips called $1; Hohenheim does not guess which one"
}

# Prints the mode connector $2 of chip $1 had when Hohenheim took it; nothing where Hohenheim does not drive it.
fan_found() {
    [ -f "$FAN_STATE" ] || return 0
    awk -v c="$1" -v n="$2" '$1 == c && $2 == n { print $3; exit }' "$FAN_STATE"
}

# Writes $3 to the attribute $2 of the chip's folder $1 and reads it back; 1 where it did not take it.
fan_write() {
    local now=""
    [ -f "$1/$2" ] || return 1
    printf '%s\n' "$3" > "$1/$2" 2>/dev/null || return 1
    read -r now < "$1/$2" || return 1
    [ "$now" = "$3" ]
}

# Writes a file of the fans' unit where its text differs, saying so in FAN_CHANGED.
fan_file() {
    if [ -f "$1" ] && [ "$(cat -- "$1")" = "$3" ]; then
        return 0
    fi
    devices_file "$1" "$2" "$3"
    FAN_CHANGED=yes
}

# The unit and timer that keep the connectors taken safe, and the modules of their chips loaded at every start: each
# written where it differs, enabled, the timer started.
fan_units() {
    local chip modules="" module self="$0"
    case "$self" in
        /*) ;;
        *) refuse "this helper does not know its own path, so no unit can call it; nothing was set" ;;
    esac
    while read -r chip _; do
        fan_chip "$chip"
        case " $modules " in
            *" $FAN_MODULE "*) ;;
            *) modules="$modules $FAN_MODULE" ;;
        esac
    done < "$FAN_STATE"
    FAN_CHANGED=""
    fan_file "$FAN_MODULES" 0644 "$(printf '%s\n' '# Written by hohenheim-helper fan-control: the modules of the fan chips Hohenheim drives.'
        for module in $modules; do printf '%s\n' "$module"; done)"
    fan_file "/etc/systemd/system/$FAN_UNIT.service" 0644 "$(printf '%s\n' \
        '# Written by hohenheim-helper fan-control; do not edit: every fan Hohenheim drives at full until it speaks.' \
        '[Unit]' \
        'Description=Hohenheim: the fans it drives turn at full until it sets them' \
        'After=systemd-modules-load.service' \
        '[Service]' \
        'Type=oneshot' \
        "ExecStart=$self fan-control guard" \
        '[Install]' \
        'WantedBy=multi-user.target')"
    fan_file "/etc/systemd/system/$FAN_UNIT.timer" 0644 "$(printf '%s\n' \
        '# Written by hohenheim-helper fan-control; do not edit: the fans at full again once Hohenheim falls silent.' \
        '[Unit]' \
        'Description=Hohenheim: the fans it drives at full while it is silent' \
        '[Timer]' \
        'OnBootSec=30s' \
        'OnUnitActiveSec=30s' \
        'AccuracySec=5s' \
        '[Install]' \
        'WantedBy=timers.target')"
    if [ -n "$FAN_CHANGED" ]; then
        systemctl daemon-reload || refuse "systemd did not read the fans' unit; nothing was set"
    fi
    systemctl is-enabled --quiet "$FAN_UNIT.service" 2>/dev/null && systemctl is-enabled --quiet "$FAN_UNIT.timer" \
        2>/dev/null || systemctl enable --quiet "$FAN_UNIT.service" "$FAN_UNIT.timer" \
        || refuse "the unit that keeps the fans safe could not be enabled; nothing was set"
    systemctl is-active --quiet "$FAN_UNIT.timer" || systemctl start "$FAN_UNIT.timer" \
        || refuse "the timer that keeps the fans safe did not start; nothing was set"
}

# Whether the device whose folder is $1 says it sleeps, which wakes nothing (HostReadings.ASLEEP).
device_asleep() {
    local status=""
    read -r status 2>/dev/null < "$1/power/runtime_status" || true
    [[ "$status" == suspend* ]]
}

# Reads every temperature input of the machine FAN_PEAK_READS times, FAN_PEAK_SECONDS apart, keeping in FAN_PEAK the
# highest each read since set emptied it; under the fans' lock, so a set never loses its emptying to a read in flight.
fan_peak() {
    local round=0 input value
    local -A peak
    exec 8>/run/hohenheim-fans.lock || return 0
    while [ "$round" -lt "$FAN_PEAK_READS" ]; do
        if [ "$round" -gt 0 ]; then
            sleep "$FAN_PEAK_SECONDS"
        fi
        round=$((round + 1))
        flock -w 5 8 || continue
        peak=()
        if [ -f "$FAN_PEAK" ]; then
            while read -r input value; do
                if [[ "$value" =~ ^-?[0-9]+$ ]]; then
                    peak["$input"]="$value"
                fi
            done < "$FAN_PEAK"
        fi
        set +f
        for input in "$FAN_HWMON"/hwmon*/temp*_input; do
            value=""
            if [ -e "$input" ] && ! device_asleep "${input%/*}/device" \
                    && read -r value < "$input" 2>/dev/null && [[ "$value" =~ ^-?[0-9]+$ ]]; then
                if [ -z "${peak[$input]-}" ] || [ "$value" -gt "${peak[$input]}" ]; then
                    peak["$input"]="$value"
                fi
            fi
        done
        set -f
        for input in "${!peak[@]}"; do
            printf '%s %s\n' "$input" "${peak[$input]}"
        done > "$FAN_PEAK.new"
        chmod 0644 "$FAN_PEAK.new"
        mv -f -- "$FAN_PEAK.new" "$FAN_PEAK"
        flock -u 8
    done
}

# The operating system's own updates (updates-*, since 78): what waits, what an install would do, and an install that
# runs in a unit of its own, so neither a restart of Hohenheim nor a lost connection ends it. One folder per install
# below UPDATES_DIR holds what was asked and what came of it; updates-follow reads it back.
UPDATES_DIR=/var/lib/hohenheim-updates
# Whoever changes this machine's packages through this helper holds this lock for as long as it works.
UPDATES_LOCK=/run/hohenheim-updates.lock
# apt's own setting that switches off this machine's own nightly updates while Hohenheim does them: a file of the
# helper's own, never an edit of an administrator's; the last name in the folder wins.
UPDATES_TAKEN=/etc/apt/apt.conf.d/zz-hohenheim-updates
# How long one step of apt waits for another apt or dpkg before it says who holds the lock.
UPDATES_LOCK_WAIT=300
# How many packages one step of an install takes: what an interruption can leave half done at most.
UPDATES_STEP=10
# The packages a nightly install never touches, by name (SystemKept.PACKAGES): each one's update takes apps away.
UPDATES_KEPT_PACKAGES='^(docker|docker-.*|docker\.io|containerd|containerd\.io|runc|moby-.*|podman|incus|incus-.*|lxc|lxcfs|liblxc.*|netbird|netbird-.*|hohenheim.*)$'
# The services a library's update never starts again (SystemKept.SERVICES): apps, the network, sign-ins, storage.
UPDATES_KEPT_SERVICES='^(docker|containerd|podman|incus|incus-.*|lxcfs|lxc-.*|hohenheim.*|netbird|networking|NetworkManager|systemd-.*|wpa_supplicant|dbus|dbus-broker|user@.*|getty@.*|serial-getty@.*|gdm.*|sddm|lightdm|display-manager|multipathd|iscsid|open-iscsi|dm-event|lvm2-.*|mdmonitor|zfs-.*|nfs-.*|rpc-.*|rpcbind|libvirtd|virt.*|cloud-.*|apt-daily.*|unattended-upgrades)\.service$'
# A package's name as an arm takes it; never one ending in "-", which apt reads as "remove it".
updates_plain='^[a-z0-9]([a-z0-9+.-]{0,126}[a-z0-9+.])?(:[a-z0-9]{1,16})?$'

# apt as every step here runs it: no question, nothing removed, a changed configuration file kept, a lock waited for,
# and what it fetches in a folder of the helper's own, which no setting of the machine empties between two steps.
updates_apt() {
    LC_ALL=C DEBIAN_FRONTEND=noninteractive NEEDRESTART_SUSPEND=1 UCF_FORCE_CONFFOLD=1 APT_LISTCHANGES_FRONTEND=none \
        apt-get -q -y -o DPkg::Lock::Timeout="$UPDATES_LOCK_WAIT" -o Dpkg::Options::=--force-confdef \
        -o Dpkg::Options::=--force-confold -o Dpkg::Use-Pty=0 -o APT::Get::Remove=false \
        -o Dir::Cache::archives="$UPDATES_DIR/archives/" "$@" </dev/null 2>&1
}

# apt asked what it would do, which takes no lock and changes nothing.
updates_try() {
    LC_ALL=C apt-get -s -q -y -o APT::Get::Remove=false --only-upgrade install "$@" </dev/null 2>&1
}

# Who holds a lock of the package manager now, one "<pid> <command>" per holder; root's reading of /proc/locks.
updates_holders() {
    local file inode pid
    for file in /var/lib/dpkg/lock-frontend /var/lib/dpkg/lock /var/lib/apt/lists/lock /var/cache/apt/archives/lock; do
        inode="$(stat -c %i "$file" 2>/dev/null)" || continue
        while read -r pid; do
            [ "$pid" != "$$" ] || continue
            printf '%s %s\n' "$pid" "$(tr '\0\n' '  ' < "/proc/$pid/cmdline" 2>/dev/null | cut -c1-120)"
        done < <(awk -v i="$inode" '$2 != "->" { n = split($6, at, ":"); if (at[n] == i) print $5 }' /proc/locks)
    done | sort -u
}

# Whether the package database is whole, by what dpkg and apt say of it, never by an exit status alone.
updates_healthy() {
    local audit
    audit="$(LC_ALL=C dpkg --audit 2>&1)" && [ -z "$audit" ] && LC_ALL=C apt-get check >/dev/null 2>&1
}

# The running programs that still hold a program file or library an update replaced, or with $1 those that hold one of
# the files it lists, one "<service or word> <program>" per line: a service of this machine's own, "session" for
# somebody's sign-in, "system" for the machine's first process. What runs in a container is that app's own and left out.
# AIDEV-NOTE: whoever runs a program names it and a container names the groups below its own, so neither is taken as it
# is: a service only straight below this machine's own slices, a program's name without what could end its line.
updates_stale() {
    local dir pid cgroup unit how=-qE
    local what=' /(usr/)?(lib(32|64)?/.*\.so[^ ]*|s?bin/[^ ]+) \(deleted\)$'
    [ $# -eq 0 ] || { how=-qFf; what="$1"; }
    for dir in /proc/[0-9]*; do
        pid="${dir#/proc/}"
        grep "$how" "$what" "$dir/maps" 2>/dev/null || continue
        cgroup="$(awk -F: '$1 == 0 { print $3 }' "$dir/cgroup" 2>/dev/null)"
        case "$cgroup" in
            /init.scope) [ "$pid" -eq 1 ] || continue; unit=system ;;
            /system.slice/hohenheim-updates-*) continue ;;
            /user.slice/*) unit=session ;;
            *) [[ "$cgroup" =~ ^/system\.slice/([^/]+\.slice/)*([^/]+\.service)$ ]] || continue; unit="${BASH_REMATCH[2]}" ;;
        esac
        printf '%s %s\n' "$unit" "$(tr -cd '[:alnum:] ._@:+()/-' < "$dir/comm" 2>/dev/null)"
    done | sort -u
}

# What an install of UPDATES_SIM makes start again, from the files of its packages and what runs now: "again <service>",
# or "waits <service or word> <program>" for what goes on with the old ones until the machine restarts.
updates_would_start() {
    local files unit program
    files="$(mktemp)" || return 0
    # shellcheck disable=SC2046
    dpkg-query -L $(printf '%s\n' "$UPDATES_SIM" | awk '$1 == "Inst" { print $2 }') 2>/dev/null \
        | sed -nE 's#^/(usr/)?(lib(32|64)?/.*\.so(\..*)?|s?bin/.+)$#/\2#p' | sort -u > "$files"
    [ ! -s "$files" ] || updates_stale "$files" | awk '!seen[$1]++' | while read -r unit program; do
        if [[ "$unit" == *.service ]] && ! [[ "$unit" =~ $UPDATES_KEPT_SERVICES ]]; then
            echo "again $unit"
        else
            echo "waits $unit $program"
        fi
    done
    rm -f -- "$files"
}

updates_section() {
    printf '@@ %s\n' "$1"
}

# What this machine says of its system, each section as the program prints it; the controller reads it (AptReading).
updates_read() {
    updates_section os; cat /etc/os-release
    updates_section kernel; uname -r
    find /boot -maxdepth 1 -name 'vmlinuz-*' -printf '%f\n' 2>/dev/null | sed 's/^vmlinuz-//' | sort -V
    # The zone of the times in its logs.
    updates_section zone; readlink -f /etc/localtime | sed 's#.*/zoneinfo/##'
    updates_section lists
    stat -c '%Y' "$UPDATES_DIR/lists-read" /var/lib/apt/periodic/update-stamp /var/lib/apt/lists 2>/dev/null \
        | sort -n | tail -1
    updates_section sources; cat "$UPDATES_DIR/sources" 2>/dev/null
    updates_section audit; LC_ALL=C dpkg --audit 2>&1
    updates_section check; LC_ALL=C apt-get check 2>&1 | grep -E '^( |E:|W:|You )'
    updates_section holds; apt-mark showhold 2>/dev/null
    updates_section upgradable; LC_ALL=C apt list --upgradable 2>/dev/null | grep '/'
    updates_section releases; LC_ALL=C apt-cache policy 2>/dev/null
    updates_section policy
    # shellcheck disable=SC2046
    set -- $(LC_ALL=C apt list --upgradable 2>/dev/null | awk -F/ 'NF > 1 { print $1 }')
    if [ $# -gt 0 ]; then
        LC_ALL=C apt-cache policy "$@" 2>/dev/null
        updates_section words; LC_ALL=C dpkg-query -W -f '${Package}\t${binary:Summary}\n' "$@" 2>/dev/null
    fi
    updates_section installed; dpkg-query -W -f '${db:Status-Abbrev}\n' 2>/dev/null | grep -c '^ii'
    updates_section stale; updates_stale
    updates_section restart; cat /run/reboot-required.pkgs 2>/dev/null
    updates_section auto
    apt-config dump 2>/dev/null | grep -E '^APT::Periodic::(Enable|Unattended-Upgrade|Update-Package-Lists) '
    [ ! -x /usr/bin/unattended-upgrade ] || echo installed
    [ ! -e "$UPDATES_TAKEN" ] || echo taken
    updates_section kept
    find /etc -xdev \( -name '*.dpkg-dist' -o -name '*.dpkg-new' -o -name '*.ucf-dist' \) -printf '%p\n' 2>/dev/null
    updates_section copy
    if [ -s /var/backups/dpkg.status.0 ]; then
        stat -c '%Y' /var/backups/dpkg.status.0
        grep -c '^Status: install ok installed' /var/backups/dpkg.status.0
        awk -v since="$(date -d "@$(stat -c %Y /var/backups/dpkg.status.0)" '+%Y-%m-%d %H:%M:%S')" \
            '($1 " " $2) > since && ($3 == "install" || $3 == "upgrade" || $3 == "remove") { print $4 }' \
            /var/log/dpkg.log 2>/dev/null | sort -u
    fi
    updates_section holders; updates_holders
    updates_section history
    { zcat -f /var/log/apt/history.log.1.gz; cat /var/log/apt/history.log; } 2>/dev/null | tail -c 60000
    updates_section end
}

# Reads the package lists anew, one line per source that would not be read; what did read counts, so one broken
# source never keeps the others' updates out.
updates_lists() {
    local said status at
    mkdir -p -m 0711 -- "$UPDATES_DIR"
    said="$(LC_ALL=C timeout 600 apt-get -q -o DPkg::Lock::Timeout="$UPDATES_LOCK_WAIT" -o Acquire::Retries=2 \
        -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 update </dev/null 2>&1)"
    status=$?
    printf '%s\n' "$said" | grep -E '^(E: |W: (Failed to fetch|An error occurred|GPG error|OpenPGP))' | awk '!seen[$0]++' \
        > "$UPDATES_DIR/sources.new"
    if printf '%s\n' "$said" | grep -qE 'Could not get lock|Unable to lock'; then
        updates_holders | sed 's/^/held /'
        rm -f "$UPDATES_DIR/sources.new"
        return 75
    fi
    mv "$UPDATES_DIR/sources.new" "$UPDATES_DIR/sources"
    # Read counts once a source answered: apt says Get or Hit for it, and Err after that when it broke off or its
    # signature is not good.
    at="$(printf '%s\n' "$said" | awk '{ split($1, at, ":") } /^(Get|Hit):[0-9]+ .*Release/ { read[at[2]] = 1 }
        /^(Err|Ign):[0-9]+ / { delete read[at[2]] } END { for (each in read) n++; print n + 0 }')"
    [ "$at" -eq 0 ] || touch "$UPDATES_DIR/lists-read"
    printf 'answered %s\n' "$at"
    sed 's/^/source /' "$UPDATES_DIR/sources"
    [ "$at" -gt 0 ] || return "$(( status > 0 ? status : 1 ))"
}

# Chooses from the asked names (stdin of the arm, UPDATES_ASKED) what an install would really take: UPDATES_TAKES, and
# in UPDATES_SIM what apt says it does then; prints "left <package> <why> <detail>" for each one left out.
updates_choose() {
    local mode="$1" name gone why held
    held="$(apt-mark showhold 2>/dev/null)"
    local -a names=() good=()
    for name in "${UPDATES_ASKED[@]}"; do
        if [ "$mode" = nightly ] && [[ "${name%%:*}" =~ $UPDATES_KEPT_PACKAGES ]]; then
            echo "left $name kept"
        elif printf '%s\n' "$held" | grep -qxF -- "$name"; then
            echo "left $name held"
        else
            names+=("$name")
        fi
    done
    UPDATES_TAKES=()
    UPDATES_SIM=""
    [ "${#names[@]}" -gt 0 ] || return 0
    if ! UPDATES_SIM="$(updates_try "${names[@]}")" || updates_touches_kept "$mode"; then
        # Together it will not go: each one alone, so one bad package is left out and the others go on.
        for name in "${names[@]}"; do
            if UPDATES_SIM="$(updates_try "$name")" && ! updates_touches_kept "$mode"; then
                good+=("$name")
                continue
            fi
            gone="$(LC_ALL=C apt-get -s -q -y --only-upgrade install "$name" </dev/null 2>/dev/null \
                | awk '$1 == "Remv" { printf "%s ", $2 }')"
            why=needs
            if [ -n "$gone" ]; then
                why=removes
            elif updates_touches_kept "$mode"; then
                why=pulls-kept
            fi
            echo "left $name $why ${gone:-$(printf '%s\n' "$UPDATES_SIM" | awk '/Depends:|^E:/ { sub(/^ +/, ""); print; exit }')}"
        done
        [ "${#good[@]}" -gt 0 ] || { UPDATES_SIM=""; return 0; }
        names=("${good[@]}")
        if ! UPDATES_SIM="$(updates_try "${names[@]}")" || updates_touches_kept "$mode"; then
            for name in "${names[@]}"; do echo "left $name together"; done
            UPDATES_SIM=""
            return 0
        fi
    fi
    UPDATES_TAKES=("${names[@]}")
}

# Whether what apt would do (UPDATES_SIM) touches a package a nightly install keeps its hands off.
updates_touches_kept() {
    local name
    [ "$1" = nightly ] || return 1
    while read -r name; do
        [[ "${name%%:*}" =~ $UPDATES_KEPT_PACKAGES ]] && return 0
    done < <(printf '%s\n' "$UPDATES_SIM" | awk '$1 == "Inst" { print $2 }')
    return 1
}

# The bytes an install of UPDATES_TAKES still has to fetch, "unknown" when apt does not say.
updates_bytes() {
    local uris
    uris="$(LC_ALL=C apt-get -q -q -y --print-uris -o Dir::Cache::archives="$UPDATES_DIR/archives/" \
        -o APT::Get::Remove=false --only-upgrade install "${UPDATES_TAKES[@]}" </dev/null 2>/dev/null)" \
        || { echo unknown; return 0; }
    printf '%s\n' "$uris" | awk '$1 ~ /^\x27/ && $3 ~ /^[0-9]+$/ { sum += $3 } END { printf "%d\n", sum }'
}

# Prints "room <folder> <needed> <free>" for each place too full for an install fetching $1 bytes; nothing when all fit.
# What is fetched lies in /var until it is in; unpacked it takes about four times that beside what it replaces; a new
# kernel takes a kernel and a start image of the size of the largest there now.
updates_room() {
    local fetch="$1" free kernel
    # A size apt does not say asks the least room; what then does not fit fails at its fetch, before anything goes in.
    [ "$fetch" != unknown ] || fetch=0
    free="$(df -B1 --output=avail /var/lib | tail -1)"
    [ "$free" -ge "$(( fetch + 104857600 ))" ] || echo "room /var $(( fetch + 104857600 )) $(( free ))"
    free="$(df -B1 --output=avail /usr | tail -1)"
    [ "$free" -ge "$(( fetch * 4 + 209715200 ))" ] || echo "room / $(( fetch * 4 + 209715200 )) $(( free ))"
    if printf '%s\n' "$UPDATES_SIM" | grep -qE '^Inst linux-image-[0-9]'; then
        kernel="$(find /boot -maxdepth 1 \( -name 'initrd.img-*' -o -name 'vmlinuz-*' \) -printf '%f %s\n' 2>/dev/null \
            | awk '/^initrd/ && $2 > i { i = $2 } /^vmlinuz/ && $2 > v { v = $2 } END { printf "%d\n", (i ? i : 104857600) + v + 20971520 }')"
        free="$(df -B1 --output=avail /boot | tail -1)"
        [ "$free" -ge "$kernel" ] || echo "room /boot $kernel $(( free ))"
    fi
}

# Takes away the kernels apt itself calls no longer needed, never the running one nor the newest, whatever apt says.
updates_old_kernels() {
    local running newest name said
    local -a old=()
    running="$(uname -r)"
    newest="$(find /boot -maxdepth 1 -name 'vmlinuz-*' -printf '%f\n' 2>/dev/null | sed 's/^vmlinuz-//' | sort -V | tail -1)"
    [ -n "$newest" ] || return 0
    while read -r name; do
        case "$name" in
            *"$running"*|*"$newest"*) ;;
            linux-image-[0-9]*|linux-headers-[0-9]*|linux-modules-[0-9]*|linux-binary-[0-9]*) old+=("$name") ;;
        esac
    done < <(LC_ALL=C apt-get -s -q autoremove </dev/null 2>/dev/null | awk '$1 == "Remv" { print $2 }')
    [ "${#old[@]}" -gt 0 ] || return 0
    # Only when that removes these and nothing beside them.
    said="$(LC_ALL=C apt-get -s -q purge "${old[@]}" </dev/null 2>/dev/null | awk '$1 == "Purg" || $1 == "Remv" { print $2 }' | sort -u)"
    [ "$said" = "$(printf '%s\n' "${old[@]}" | sort -u)" ] || return 0
    updates_apt -o APT::Get::Remove=true purge "${old[@]}" >/dev/null && echo "cleaned ${old[*]}"
}

# Mends what an interrupted install or a broken download left, each step judged by updates_healthy after it; prints
# "mended <what>" per step that helped and "broken <what dpkg or apt says>" when it is still not whole. The package
# database itself is never put back here: that is a person's own press (updates-start ... database).
updates_mend() {
    local said gone lists
    updates_healthy && return 0
    if LC_ALL=C dpkg --audit 2>&1 | grep -q "parsing file '/var/lib/dpkg/status'"; then
        echo "broken database $(LC_ALL=C dpkg --audit 2>&1 | tr '\n' ' ' | cut -c1-300)"
        return 1
    fi
    if LC_ALL=C apt-get check 2>&1 | grep -qE '/var/lib/apt/lists/|package lists or status file could not be'; then
        lists="$(mktemp -d -p "$UPDATES_DIR" lists.XXXXXX)"
        find /var/lib/apt/lists -maxdepth 1 -type f ! -name lock -exec mv -t "$lists" {} +
        if updates_lists >/dev/null; then
            echo "mended lists"
        else
            find "$lists" -type f -exec mv -t /var/lib/apt/lists {} +
        fi
        find "$lists" -delete
        updates_healthy && return 0
    fi
    said="$(LC_ALL=C DEBIAN_FRONTEND=noninteractive timeout 1800 dpkg --force-confdef --force-confold --configure -a </dev/null 2>&1 9>&-)"
    updates_healthy && { echo "mended interrupted"; return 0; }
    gone="$(LC_ALL=C apt-get -s -q -y -f install </dev/null 2>/dev/null | awk '$1 == "Remv" { printf "%s ", $2 }')"
    if [ -n "$gone" ]; then
        echo "broken removes $gone"
        return 1
    fi
    said="$(updates_apt -f install)"
    updates_healthy && { echo "mended missing"; return 0; }
    echo "broken said $( { LC_ALL=C dpkg --audit 2>&1 | grep '^ '; printf '%s\n' "$said" | grep -E '^E:'; } | tr -s ' \n' ' ' | cut -c1-500)"
    return 1
}

# Says one line of an install's story, kept where updates-follow reads it.
updates_say() {
    printf '%s %s\n' "$(date +%s)" "$*" >> "$UPDATES_RUN/said"
}

# Says each line of what a step printed; nothing when it printed nothing.
updates_say_all() {
    local line
    while IFS= read -r line; do [ -z "$line" ] || updates_say "$line"; done <<<"$1"
}

updates_end() {
    updates_say "end $*"
    printf '%s\n' "$*" > "$UPDATES_RUN/end.new" && mv "$UPDATES_RUN/end.new" "$UPDATES_RUN/end"
    exit 0
}

# Starts again the services that hold replaced libraries, each one alone and looked at after; the kept ones, sign-ins
# and the machine's first process wait for a restart and are named.
updates_start_again() {
    local unit program
    while read -r unit program; do
        case "$unit" in
            *.service) [[ "$unit" =~ $UPDATES_KEPT_SERVICES ]] && continue ;;
            *) continue ;;
        esac
        if timeout 120 systemctl try-restart -- "$unit" >/dev/null 2>&1 && ! systemctl is-failed --quiet -- "$unit"; then
            updates_say "again $unit"
        else
            updates_say "again-failed $unit"
        fi
    done < <(updates_stale | awk '!seen[$1]++')
    updates_stale | awk '!seen[$1]++ { print $1, $2 }' | while read -r unit program; do
        updates_say "waits $unit $program"
    done
}

# Puts UPDATES_TAKES in the order apt itself would install them, so packages that belong together share a step.
updates_in_apts_order() {
    local name
    local -A waits=()
    local -a ordered=()
    for name in "${UPDATES_TAKES[@]}"; do waits["$name"]=1; done
    while read -r name; do
        [ -n "$name" ] && [ -n "${waits[$name]:-}" ] || continue
        ordered+=("$name")
        unset "waits[$name]"
    done < <(printf '%s\n' "$UPDATES_SIM" | awk '$1 == "Inst" { print $2 }')
    for name in "${UPDATES_TAKES[@]}"; do [ -z "${waits[$name]:-}" ] || ordered+=("$name"); done
    UPDATES_TAKES=("${ordered[@]}")
}

# Installs one step's packages; $1 the mode. At night apt is asked first, since it may choose otherwise for a part than
# it did for the whole.
updates_step() {
    local mode="$1"
    shift
    if [ "$mode" = nightly ]; then
        UPDATES_SIM="$(updates_try "$@")"
        if updates_touches_kept nightly; then
            echo "E: it takes along a package a night leaves alone"
            return 1
        fi
    fi
    updates_apt --only-upgrade install "$@"
}

# The install itself, in its own unit: mend, choose, room, fetch everything, then in small steps, then the programs.
updates_work() {
    local mode name fetch said total done_ held
    local -a group
    mode="$(cat "$UPDATES_RUN/mode")"
    mapfile -t UPDATES_ASKED < "$UPDATES_RUN/asked"
    exec 9>"$UPDATES_LOCK"
    flock -w "$UPDATES_LOCK_WAIT" 9 || updates_end "busy"
    mkdir -p -- "$UPDATES_DIR/archives/partial"
    updates_say "step mend"
    held="$(updates_holders)"
    [ -z "$held" ] || updates_say "waiting $(printf '%s' "$held" | head -1)"
    # The lock is waited for once, by taking and leaving it, so a holder is named instead of a step failing later.
    if ! said="$(updates_apt --no-download --fix-missing install)" && printf '%s' "$said" | grep -q 'Could not get lock'; then
        updates_end "locked $(updates_holders | head -1)"
    fi
    if [ "$mode" = database ]; then
        # One that is whole stays: the copy knows nothing of what was installed since.
        if updates_healthy && grep -q '^Status: install ok installed' /var/lib/dpkg/status; then
            updates_end "nothing whole"
        fi
        [ -s /var/backups/dpkg.status.0 ] || updates_end "failed no-copy"
        # The old one is replaced only by a copy that is there whole, on the disk.
        cp -p /var/lib/dpkg/status /var/lib/dpkg/status.hohenheim-damaged \
            && cp /var/backups/dpkg.status.0 /var/lib/dpkg/status.hohenheim-new \
            && chmod 0644 /var/lib/dpkg/status.hohenheim-new && sync /var/lib/dpkg/status.hohenheim-new \
            && cmp -s /var/backups/dpkg.status.0 /var/lib/dpkg/status.hohenheim-new \
            && mv /var/lib/dpkg/status.hohenheim-new /var/lib/dpkg/status \
            || { rm -f /var/lib/dpkg/status.hohenheim-new; updates_end "failed copy"; }
        updates_say "mended database"
    fi
    if ! said="$(updates_mend)"; then
        updates_say_all "$said"
        updates_end "broken"
    fi
    updates_say_all "$said"
    case "$mode" in mend|database) updates_end "ok" ;; esac

    updates_choose "$mode" > "$UPDATES_RUN/left"
    updates_say_all "$(cat "$UPDATES_RUN/left")"
    [ "${#UPDATES_TAKES[@]}" -gt 0 ] || updates_end "nothing"
    fetch="$(updates_bytes)"
    said="$(updates_room "$fetch")"
    if [ -n "$said" ]; then
        updates_say_all "$(updates_old_kernels)"
        updates_apt clean >/dev/null
        fetch="$(updates_bytes)"
        said="$(updates_room "$fetch")"
        if [ -n "$said" ]; then
            updates_say_all "$said"
            updates_end "full"
        fi
    fi

    updates_say "step fetch ${#UPDATES_TAKES[@]} $fetch"
    if ! updates_apt --download-only --only-upgrade install "${UPDATES_TAKES[@]}" >> "$UPDATES_RUN/log"; then
        # One that cannot be fetched is left out with its reason; the others go on.
        local -a fetched=()
        for name in "${UPDATES_TAKES[@]}"; do
            if said="$(updates_apt --download-only --only-upgrade install "$name")"; then
                fetched+=("$name")
            else
                updates_say "left $name fetch $(printf '%s\n' "$said" | grep -E '^(E|Err):' | head -1)"
            fi
        done
        [ "${#fetched[@]}" -gt 0 ] || updates_end "failed fetch"
        UPDATES_TAKES=("${fetched[@]}")
    fi

    updates_in_apts_order
    total="${#UPDATES_TAKES[@]}"
    updates_say "step install $total"
    for (( done_ = 0; done_ < total; done_ += UPDATES_STEP )); do
        group=("${UPDATES_TAKES[@]:done_:UPDATES_STEP}")
        updates_say "at $(( done_ + 1 )) $total ${group[*]}"
        # One already in as a part of an earlier step: apt says so and does nothing.
        if said="$(updates_step "$mode" "${group[@]}")"; then
            printf '%s\n' "$said" >> "$UPDATES_RUN/log"
            continue
        fi
        printf '%s\n' "$said" >> "$UPDATES_RUN/log"
        if [ "${#group[@]}" -gt 1 ]; then
            # What a step left is mended first; then each of it alone, so one bad package is named and the others go in.
            said="$(updates_mend)" || { updates_say_all "$said"; updates_end "failed install"; }
            updates_say_all "$said"
        fi
        for name in "${group[@]}"; do
            if ! said="$(updates_step "$mode" "$name")"; then
                printf '%s\n' "$said" >> "$UPDATES_RUN/log"
                updates_say "failed $name $(printf '%s\n' "$said" | grep -E '^(E:|dpkg: error)' | head -1)"
                said="$(updates_mend)" || { updates_say_all "$said"; updates_end "failed install"; }
                updates_say_all "$said"
            fi
        done
    done
    updates_say_all "$(updates_old_kernels)"
    updates_apt clean >/dev/null

    updates_say "step again"
    updates_start_again
    updates_healthy || updates_end "broken"
    if grep -qE '^[0-9]+ (failed |again-failed |left [^ ]+ fetch)' "$UPDATES_RUN/said"; then
        updates_end "part"
    fi
    updates_end "ok"
}

usage() {
    printf 'usage: hohenheim-helper volume-create|volume-usage|volume-destroy|volume-in-place <path>\n' >&2
    printf '       hohenheim-helper volume-prune <instance folder>\n' >&2
    printf '       hohenheim-helper volume-quota <path> <bytes|none>\n' >&2
    printf '       hohenheim-helper volume-snapshot <path> <target>\n' >&2
    printf '       hohenheim-helper volume-revert <path> <snapshot>\n' >&2
    printf '       hohenheim-helper volume-own <path> <uid> [<gid>]\n' >&2
    printf '       hohenheim-helper volume-read <snapshot>\n' >&2
    printf '       hohenheim-helper volume-copy-usage <snapshot>\n' >&2
    printf '       hohenheim-helper volume-copies-apart <oldest snapshot> <snapshot>...\n' >&2
    printf '       hohenheim-helper volume-fixed <path> list [<below>]|read <since>|add\n' >&2
    printf '       hohenheim-helper volume-split <path> <below> <target> probe|fill <copy>|take [mirror]|back|clear\n' >&2
    printf '       hohenheim-helper volume-write <path> <uid|keep> [confined]\n' >&2
    printf '       hohenheim-helper volume-renumber <path> <uid>\n' >&2
    printf '       hohenheim-helper nft-apply < ruleset\n' >&2
    printf '       hohenheim-helper nft-list table inet|bridge <table> | chain inet|bridge <table> <chain> | table bridge incus\n' >&2
    printf '       hohenheim-helper helper-version\n' >&2
    printf '       hohenheim-helper smart-health [<serial>...]\n' >&2
    printf '       hohenheim-helper helper-roots\n' >&2
    printf '       hohenheim-helper pool-drives\n' >&2
    printf '       hohenheim-helper pool-health <serial> short|long\n' >&2
    printf '       hohenheim-helper pool-claim <pool> <serial> <part>:<start MiB>:<size MiB>:<uuid>... | release\n' >&2
    printf '       hohenheim-helper pool-journal <pool> make <part> <MiB> | remove <part>\n' >&2
    printf '       hohenheim-helper pool-part <pool> make|remove <part> <uuid> <serial>...\n' >&2
    printf '       hohenheim-helper pool-part <pool> fail|add <part> <uuid> <serial>\n' >&2
    printf '       hohenheim-helper pool-part <pool> swap <part> <uuid> <old serial> <new serial>\n' >&2
    printf '       hohenheim-helper pool-volume <pool> make|join <part> <uuid> | extend <part> <uuid> [<most bytes>]\n' >&2
    printf '       hohenheim-helper pool-volume <pool> move <part> <uuid> [<part>:<uuid>...] | shrink <bytes>\n' >&2
    printf '       hohenheim-helper pool-volume <pool> remove <part>:<uuid>...\n' >&2
    printf '       hohenheim-helper pool-read <pool> [<part>:<uuid>...]\n' >&2
    printf '       hohenheim-helper pool-mend <pool> log <cursor>|- | file <root> <inode> <offset> | where <logical>\n' >&2
    printf '       hohenheim-helper pool-mend <pool> read <part> <uuid> <offset> | write <part> <uuid> <offset>' >&2
    printf ' <slot> <sha256> <page>\n' >&2
    printf '       hohenheim-helper pool-check <pool> scrub | check <part> <uuid>\n' >&2
    printf '       hohenheim-helper pool-check <pool> scrub <uuid> start|resume|stop|status | findings <epoch>\n' >&2
    printf '       hohenheim-helper pool-join <pool> read|look <serial>... | state|conflicts <uuid>...\n' >&2
    printf '       hohenheim-helper pool-join <pool> adopt <folder> <group> <uuid>... | open <uuid>... | close\n' >&2
    printf '       hohenheim-helper pool-join <pool> release <uuid>... | lost <uuid>\n' >&2
    printf '       hohenheim-helper pool-join <pool> watch <seconds> <known|-> <uuid>... | units <uuid>...\n' >&2
    printf '       hohenheim-helper programs-install <program>...\n' >&2
    printf '       hohenheim-helper device-aside add|remove <address> <vendor>:<device>\n' >&2
    printf '       hohenheim-helper device-start\n' >&2
    printf '       hohenheim-helper server-restart\n' >&2
    printf '       hohenheim-helper screen-read\n' >&2
    printf '       hohenheim-helper screen-show console|page|nothing < page address\n' >&2
    printf '       hohenheim-helper screen-bright <percent, 1 to 100>\n' >&2
    printf '       hohenheim-helper staging-own <area root>\n' >&2
    printf '       hohenheim-helper network-route <bridge> <table> <gateway>|direct <own address> <block> [<way in> <range>...] | <bridge> <table> none\n' >&2
    printf '       hohenheim-helper volume-share <path> <group>\n' >&2
    printf '       hohenheim-helper vpn-route up <https management address> <peer name> <ranges> < setup key\n' >&2
    printf '       hohenheim-helper vpn-route ranges <ranges> | down | read\n' >&2
    printf '       hohenheim-helper volume-group <path> claim [<group>]|map [<group>]|release\n' >&2
    printf '       hohenheim-helper volume-group list\n' >&2
    printf '       hohenheim-helper remote-mount <name> mount|read nfs|smb <machine> <folder> <version> <options|-> [<account>] | unmount\n' >&2
    printf '       hohenheim-helper remote-kerberos set <realm> <domain> <kdc>[,<kdc>...] [take-over] < base64 keytab | read | clear\n' >&2
    printf '       hohenheim-helper remote-ticket <name> <uid> <principal> [host-user] < base64 keytab\n' >&2
    printf '       hohenheim-helper incus-quota <pool>|<area root> state|rescan|sync | <pool> root <container>\n' >&2
    printf '       hohenheim-helper volume-files <path> list <dir> <most> | stat|read|mkdir <path> | write <path> <mode> [<size>]\n' >&2
    printf '       hohenheim-helper volume-files <path> rename <from> <to> | delete <path> [recursive]\n' >&2
    printf '       hohenheim-helper volume-files <path> mode <path> <octal> | time <path> <epoch>\n' >&2
    printf '       hohenheim-helper files-serve write < served state | read\n' >&2
    printf '       hohenheim-helper volume-repair <path> preview|repair|preview-close|repair-close <top folder>|- <cursor>|- <most entries> <most seconds> [<changed since>|- [<users>|- <users leaving>|-]]\n' >&2
    printf '       hohenheim-helper volume-reach <path> <changed before>|- <uid>:<gid>:<groups>...\n' >&2
    printf '       hohenheim-helper fan-control set <chip> <connector>:<pwm>... | release <chip> <connector>... | guard\n' >&2
    printf '       hohenheim-helper drive-stop <serial>...\n' >&2
    printf '       hohenheim-helper system-mirror <new serial> <healthy serial>\n' >&2
    printf '       hohenheim-helper processor-boost set <way> on|off\n' >&2
    printf '       hohenheim-helper ssh-penalties write <range>[,<range>...]\n' >&2
    printf '       hohenheim-helper ssh-passwords write auto|on|off\n' >&2
    printf '       hohenheim-helper ssh-keys\n' >&2
    printf '       hohenheim-helper ssh-recording on|off|state\n' >&2
    printf '       hohenheim-helper memory-guard write on|off <after> < apps | state <after>\n' >&2
    printf '       hohenheim-helper area-look <root> [<volume>...]\n' >&2
    printf '       hohenheim-helper reset-reason\n' >&2
    printf '       hohenheim-helper backups-own <area root>\n' >&2
    printf '       hohenheim-helper card-speed set <pci address> <vendor>:<device> auto|low\n' >&2
    printf '       hohenheim-helper machine-firmware <machine>\n' >&2
    printf '       hohenheim-helper guest-swap probe|reflink <machine> <pool> [<device>@<pool>...] [<state file>...]\n' >&2
    printf '       hohenheim-helper guest-swap measure <container> <pool>\n' >&2
    printf '       hohenheim-helper guest-swap subvolume|drop <container> <pool>\n' >&2
    printf '       hohenheim-helper guest-swap back <container> <pool> <way back>\n' >&2
    printf '       hohenheim-helper loop-direct\n' >&2
    printf '       hohenheim-helper updates-read [packages]\n' >&2
    printf '       hohenheim-helper updates-lists\n' >&2
    printf '       hohenheim-helper updates-rehearse pressed|nightly\n' >&2
    printf '       hohenheim-helper updates-start <number> pressed|nightly|mend|database\n' >&2
    printf '       hohenheim-helper updates-follow <number> <line>\n' >&2
    printf '       hohenheim-helper updates-own on|off\n' >&2
    exit 64
}

# A machine's processor boost (processor-boost, since 53). Where the kernel keeps the processor's settings
# (ProcessorBoost.CPU) and the ways it offers the boost, as <way>:<files below BOOST_CPU>:<value while boosting>
# (ProcessorBoost.WAYS, bound by PrivilegedHelperDriftTest).
BOOST_CPU=/sys/devices/system/cpu
BOOST_WAYS='global:cpufreq/boost:1 policy:cpufreq/policy*/boost:1 no_turbo:intel_pstate/no_turbo:0'

# What sets a boost held off from the machine's start on (since 82): until Hohenheim's first minute it came back on, two
# minutes at 97 degrees on Gobelijn (2026-12-30). A held one that is given back has no unit.
BOOST_UNIT_HOME=/etc/systemd/system
BOOST_UNIT=hohenheim-boost.service

# Keeps way $1's boost off at every start for $2 off, and lets it be for on. The link is what enabling makes, so
# systemd needs not be asked: it reads both at the next start.
boost_at_start() {
    local unit="$BOOST_UNIT_HOME/$BOOST_UNIT" wants="$BOOST_UNIT_HOME/multi-user.target.wants"
    if [ "$2" = on ]; then
        rm -f -- "$wants/$BOOST_UNIT" "$unit"
        return
    fi
    case "$0" in /*) ;; *) return 1 ;; esac
    devices_file "$unit" 0644 "$(printf '%s\n' \
        '# Written by hohenheim-helper processor-boost; do not edit: the processor boost Hohenheim holds off.' \
        '[Unit]' \
        'Description=Hohenheim: the processor boost it holds off' \
        'After=systemd-modules-load.service' \
        'Before=docker.service incus.service hohenheim.service' \
        '[Service]' \
        'Type=oneshot' \
        "ExecStart=$0 processor-boost set $1 off" \
        '[Install]' \
        'WantedBy=multi-user.target')" && mkdir -p "$wants" && ln -sfn "../$BOOST_UNIT" "$wants/$BOOST_UNIT"
}

# Sets BOOST_ON to the value of way $1 while the processor boosts and BOOST_FILES to that way's files on this machine,
# one per line, empty for none; refuses a way that is none of BOOST_WAYS.
boost_way() {
    local entry files
    BOOST_FILES=""
    BOOST_ON=""
    for entry in $BOOST_WAYS; do
        if [ "${entry%%:*}" = "$1" ]; then
            files="${entry#*:}"
            BOOST_ON="${files##*:}"
            files="${files%:*}"
            BOOST_FILES="$(set +f; for file in "$BOOST_CPU"/$files; do [ -f "$file" ] && printf '%s\n' "$file"; done; true)"
            return 0
        fi
    done
    refuse "'$1' is no way of a processor's boost Hohenheim knows"
}

# The memory guard (since 79): what it is told, where it tells what it did, and its unit.
MEMORY_GUARD_LIST=/etc/hohenheim/memory-guard.apps
MEMORY_GUARD_HOME=/var/lib/hohenheim-memory-guard
MEMORY_GUARD_PROGRAM=/usr/local/libexec/hohenheim/memory-guard
MEMORY_GUARD_UNIT=hohenheim-memory-guard

# What the host's own services keep of the memory whatever the apps do, in MB: the ways in (sshd, its sessions), what
# acts on the apps, and the log. A service this machine does not have is left out.
MEMORY_KEPT_SERVICES="ssh:64 sshd:64 hohenheim:1024 incus:256 docker:192 containerd:128 systemd-journald:64
systemd-logind:16 dbus:16 dbus-broker:16 systemd-udevd:32 systemd-networkd:32 systemd-resolved:32 NetworkManager:48
hohenheim-memory-guard:32"
MEMORY_KEPT_SESSIONS=128
MEMORY_KEPT_INIT=64

# The guard itself: ends ONE process when the whole machine stands still for memory.
# AIDEV-NOTE: perl, as perl-base is on every Debian and its syscall reaches mlockall, pidfd and process_mrelease. While
# the machine stands still it asks no daemon, starts no process and writes to no disk: it reads /proc and /sys alone,
# its own memory is locked, it loads no module beyond strict and warnings, and what it did is written once the stall
# is over. /proc/<pid>/status is read and never cmdline or smaps, which wait for the process's own memory lock.
# AIDEV-NOTE: pgscan_kswapd and pgscan_direct count what the MACHINE looked through for memory, pgscan_anon and
# pgscan_file that and what every app at its own limit did: such an app stalls everything it runs, but nothing is ended
# for it here (HungWorkloads is its cure). Never allocstall_*: once the swap is full kswapd alone reclaims, and a
# frozen machine counted none a second for as long as it stood (Debian 13's 6.12, 2026-12-29).
# AIDEV-NOTE: the figures behind the trigger, 2026-12-29, a virtual machine of 2 GB with the host's part kept, "full"
# over windows of 30 seconds: frozen, 0.50 to 0.72 (over 10 seconds as low as 0.41) with 10% of the memory available;
# heavy builds that swap and stay usable, 0.17 to 0.34, but up to 0.65 over 10 seconds, so 10 would end a process of a
# busy machine. An app at its own limit: 0.28 to 0.40, the machine's own share of the looking 0.11, 74% available. An
# app reading more files than fit: 0.70, but 81% available, which ending a process does not cure. Kumulus, frozen the
# same day: some 0.61 to 0.96 of a minute and full about 0.73 of some, so 0.45 to 0.70, with 3 to 21% available.
# AIDEV-NOTE: not seen by it: apps whose lost file pages the kernel does not count as lost, as their files stood in the
# host's own kept part. They wait as long, for the disk by the kernel's count (io 0.99, full 0.20 to 0.30), which no
# figure here tells from a busy machine; sshd answered within a second and the kernel ended a process after 4 minutes.
# AIDEV-NOTE: "full" and never "some" near all of the time: a machine that swaps and stays usable reached some 0.99
# over 5 seconds. The kernel counts both per processor and weighs them by the processors that had work
# (kernel/sched/psi.c), so one busy virtual machine lowers either by its share alone.
memory_guard_program() {
    cat <<'MEMORYGUARD'
use strict;
use warnings;

# "look <root>": says whom it would end below another root, and ends nothing.
my $look = @ARGV && $ARGV[0] eq 'look';
my $root = $look ? ($ARGV[1] // '') : '';
my ($LIST, $HOME) = ("$root/etc/hohenheim/memory-guard.apps", "$root/var/lib/hohenheim-memory-guard");
my ($CG, $PROC) = ("$root/sys/fs/cgroup", "$root/proc");
my ($WINDOW, $STILL, $SHORT_SECONDS) = (30, 0.4, 24);
my ($docker_root, @apps, %docker, @untold) = ('/var/lib/docker');
my $listed = -1;
my $CLOSE;

sub slurp {
    my ($path) = @_;
    open(my $in, '<', $path) or return undef;
    local $/;
    my $text = <$in>;
    close($in);
    return $text;
}

sub children {
    my ($dir) = @_;
    opendir(my $in, $dir) or return ();
    my @names = grep { $_ ne '.' && $_ ne '..' } readdir($in);
    closedir($in);
    return @names;
}

# The apps, read again only when the list changed; a line it does not know is left out, so nothing is ended for it.
sub read_list {
    my $changed = (stat($LIST))[9] // 0;
    return if $changed == $listed;
    $listed = $changed;
    @apps = ();
    for (split /\n/, slurp($LIST) // '') {
        my ($what, @rest) = split /\t/;
        if (($what // '') eq 'docker-root' && @rest) { $docker_root = $rest[0]; next; }
        next unless ($what // '') eq 'app' && @rest == 4;
        my ($key, $kind, $handle, $reserved) = @rest;
        next unless $kind =~ /^(?:incus|docker|vm)$/ && $reserved =~ /^\d+$/;
        push @apps, { key => $key, kind => $kind, handle => $handle, reserved => $reserved };
    }
}

# Docker's containers by name, from its own files: only while the machine is calm.
sub read_docker {
    my %now;
    for my $base ("$CG/system.slice", "$CG/docker") {
        for my $dir (children($base)) {
            my ($id) = $dir =~ /^(?:docker-)?([0-9a-f]{64})(?:\.scope)?$/ or next;
            my ($known) = grep { $docker{$_}{id} eq $id } keys %docker;
            my $name = $known;
            if (!defined $name) {
                my $config = slurp("$root$docker_root/containers/$id/config.v2.json") // '';
                ($name) = $config =~ m{"Name":"/([^"]+)"};
            }
            $now{$name} = { id => $id, dir => "$base/$dir" } if defined $name;
        }
    }
    %docker = %now;
}

sub qemu_of {
    my ($handle) = @_;
    for my $file ("$root/run/incus/$handle/qemu.pid", "$root/var/log/incus/$handle/qemu.pid") {
        my ($pid) = (slurp($file) // '') =~ /^(\d+)/ or next;
        my $process = process_of($pid) or next;
        # A process begun after its machine's file was written is another one, given the same number since.
        my $stat = slurp("$PROC/$pid/stat") // '';
        my ($began) = $stat =~ /\) \S (?:\S+ ){18}(\d+)/ or next;
        my ($up) = (slurp("$PROC/uptime") // '') =~ /^([\d.]+)/ or next;
        next if time() - $up + $began / 100 > ((stat($file))[9] // 0) + 5;
        return $process if $process->{name} =~ /^qemu/;
    }
    return undef;
}

sub process_of {
    my ($pid) = @_;
    my $status = slurp("$PROC/$pid/status") or return undef;
    my ($name) = $status =~ /^Name:\t(.*)$/m;
    my $held = 0;
    $held += $1 * 1024 while $status =~ /^(?:RssAnon|RssShmem|VmSwap):\s+(\d+) kB$/mg;
    my ($first) = $status =~ /^NSpid:\t\d+\t(\d+)/m;
    return { pid => $pid, name => $name // '?', held => $held, first => ($first // 0) == 1 ? 1 : 0 };
}

# What an app holds that cannot be thrown away and read again.
sub held_by {
    my ($dir) = @_;
    my $current = slurp("$dir/memory.current");
    my $stat = slurp("$dir/memory.stat");
    return undef unless defined $current && defined $stat;
    my ($file) = $stat =~ /^file (\d+)$/m;
    my ($shmem) = $stat =~ /^shmem (\d+)$/m;
    my ($swap) = (slurp("$dir/memory.swap.current") // '0') =~ /^(\d+)/;
    my $held = $current - ($file // 0) + ($shmem // 0) + ($swap // 0);
    return $held > 0 ? $held : 0;
}

# The process of an app to end: its largest, but its first one (whose end ends the whole app) only when no other holds
# at least a tenth of what the first does, as ending a small child would free nothing.
sub largest_in {
    my ($dir) = @_;
    my ($largest, $first, @dirs) = (undef, undef, $dir);
    while (defined(my $here = shift @dirs)) {
        for my $pid (split /\n/, slurp("$here/cgroup.procs") // '') {
            next unless $pid =~ /^[1-9]\d*$/;
            my $process = process_of($pid) or next;
            next unless $process->{held} > 0;
            $process->{dir} = $here;
            if ($process->{first}) { $first = $process; next; }
            $largest = $process if !$largest || $process->{held} > $largest->{held};
        }
        push @dirs, map { "$here/$_" } grep { -d "$here/$_" && !-l "$here/$_" } children($here);
    }
    return $first if $first && (!$largest || $largest->{held} * 10 < $first->{held});
    return $largest;
}

# The app farthest above what it reserved and its largest process; a virtual machine only when no container is above.
sub choose {
    my (@over, @machines);
    for my $app (@apps) {
        if ($app->{kind} eq 'vm') {
            my $qemu = qemu_of($app->{handle}) or next;
            push @machines, { %$app, held => $qemu->{held}, process => $qemu } if $qemu->{held} > $app->{reserved};
            next;
        }
        my $dir = $app->{kind} eq 'incus' ? "$CG/lxc.payload.$app->{handle}" : ($docker{$app->{handle}} // {})->{dir};
        my $held = defined $dir ? held_by($dir) : undef;
        push @over, { %$app, held => $held, dir => $dir } if defined $held && $held > $app->{reserved};
    }
    my $far = sub { $_[1]{held} - $_[1]{reserved} <=> $_[0]{held} - $_[0]{reserved} };
    for my $app (sort { $far->($a, $b) } @over) {
        my $process = largest_in($app->{dir}) or next;
        return { %$app, process => $process };
    }
    return (sort { $far->($a, $b) } @machines)[0];
}

# Ends exactly the process chosen: by its pidfd, once it is seen again as what was chosen. "ended" only when it is gone.
sub end_process {
    my ($chosen) = @_;
    my $pid = $chosen->{process}{pid};
    my $fd = syscall(434, $pid + 0, 0);
    # 3 is ESRCH, no such process: any other failure says nothing of whether it lives.
    return $! + 0 == 3 ? 'gone' : 'refused' if $fd < 0;
    my $again = process_of($pid);
    my $same = $again && $again->{name} eq $chosen->{process}{name};
    if ($same && $chosen->{process}{dir}) {
        my ($group) = (slurp("$PROC/$pid/cgroup") // '') =~ /^0::(.*)$/m;
        $same = defined $group && "$CG$group" eq $chosen->{process}{dir};
    }
    my $outcome = 'gone';
    if ($same) {
        $outcome = 'refused';
        if (syscall(424, $fd, 9, 0, 0) == 0) {
            $outcome = 'asked';
            syscall(448, $fd, 0);
            for (1 .. 50) {
                my $status = slurp("$PROC/$pid/status");
                if (!defined $status || $status =~ /^State:\s+[ZX]/m) { $outcome = 'ended'; last; }
                select(undef, undef, undef, 0.1);
            }
        }
    }
    syscall($CLOSE, $fd);
    return $outcome;
}

sub meminfo {
    my %kb = (slurp("$PROC/meminfo") // '') =~ /^(\w+):\s+(\d+) kB$/mg;
    return map { ($kb{$_} // 0) * 1024 } qw(MemTotal MemAvailable SwapTotal SwapFree);
}

# How long all work stood still, how much the machine itself and how much everybody looked through for memory, so far.
sub stall_now {
    my ($full) = (slurp("$PROC/pressure/memory") // '') =~ /^full .*total=(\d+)/m;
    my %seen = (own => 0, all => 0);
    my $vmstat = slurp("$PROC/vmstat") // '';
    $seen{$1 eq 'kswapd' || $1 eq 'direct' ? 'own' : 'all'} += $2
        while $vmstat =~ /^pgscan_(kswapd|direct|anon|file) (\d+)$/mg;
    my ($at) = (slurp("$PROC/uptime") // '') =~ /^([\d.]+)/;
    return defined $full && defined $at ? { at => $at, full => $full, %seen } : undef;
}

# Whether the machine as a whole stands still over the looks in @_ for memory that cannot be thrown away: all work
# waited $STILL of the time, the machine itself looked for memory nearly every second and did most of the looking, and
# less than half of its memory is available.
sub stands_still {
    my ($first, $now) = @_[0, -1];
    my $span = $now->{at} - $first->{at};
    return 0 if $span < $WINDOW || ($now->{full} - $first->{full}) / 1e6 < $STILL * $span;
    # A look that itself had to wait covers the seconds it waited, so seconds are counted, never looks.
    my $short = 0;
    for my $i (1 .. $#_) {
        $short += $_[$i]{at} - $_[$i - 1]{at} if $_[$i]{own} > $_[$i - 1]{own};
    }
    return 0 if $short < $SHORT_SECONDS || ($now->{own} - $first->{own}) * 2 < $now->{all} - $first->{all};
    my ($total, $available) = meminfo();
    return $available * 2 < $total;
}

# What was done, on the disk and in the journal: only once the machine moves again, or at the guard's own end.
sub tell_events {
    return unless @untold;
    open(my $out, '>>', "$HOME/events") or return;
    my $text = join('', map { "$_\n" } @untold);
    print {$out} $text or return;
    close($out) or return;
    print $text;
    @untold = ();
}

if ($look) {
    read_list();
    read_docker();
    my $chosen = choose();
    print $chosen ? join("\t", 'choice', $chosen->{key}, $chosen->{process}{pid}, $chosen->{process}{name},
        $chosen->{process}{held}, $chosen->{held}, $chosen->{reserved}) . "\n" : "choice none\n";
    exit 0;
}

$| = 1;
chomp(my $arch = `uname -m`);
# mlockall and close by number: the two that differ between processors.
my %calls = (x86_64 => [151, 3], aarch64 => [230, 57]);
my $calls = $calls{$arch} or die "this processor's mlockall is not known, so the guard cannot stay in memory\n";
$CLOSE = $calls->[1];
stall_now() or die "this kernel counts no memory pressure (/proc/pressure/memory), so there is nothing to act on\n";
(slurp("$PROC/meminfo") // '') =~ /^MemAvailable:/m or die "this kernel does not say how much memory is available\n";
my $end = 0;
$SIG{TERM} = $SIG{INT} = sub { $end = 1 };
read_list();
read_docker();
choose();
syscall($calls->[0], 3) == 0 or die "its memory could not be locked: $!\n";
my (@seen, $turn);
while (!$end) {
    my $now = stall_now();
    if ($now) {
        push @seen, $now;
        shift @seen while @seen > 1 && $seen[1]{at} <= $now->{at} - $WINDOW;
        my $span = $now->{at} - $seen[0]{at};
        my $still = $span > 0 ? ($now->{full} - $seen[0]{full}) / 1e6 / $span : 0;
        if (stands_still(@seen)) {
            read_list();
            my $chosen = choose();
            my $outcome = $chosen ? end_process($chosen) : 'none';
            my $process = $chosen ? $chosen->{process} : {};
            # Nobody above its reservation is told once a stall, never every half minute of it.
            my $again = !$chosen && @untold && $untold[-1] =~ /^event\t\d+\tnone\t/;
            push @untold, join("\t", 'event', time(), $outcome, $chosen ? $chosen->{key} : '-',
                $process->{pid} // 0, ($process->{name} // '-') =~ s/[\t\n]/ /gr, $process->{held} // 0,
                $chosen ? $chosen->{held} : 0, $chosen ? $chosen->{reserved} : 0, sprintf('%.2f', $still), meminfo())
                if !$again && @untold < 1000;
            @seen = ();
        } elsif ($span >= $WINDOW && $still < $STILL) {
            # Below the trigger, not only in full calm: an app thrashing at its own limit holds full near 0.3 for hours.
            tell_events();
            if (++$turn % 10 == 0) { read_list(); read_docker(); }
        }
    }
    sleep(1);
}
tell_events();
MEMORYGUARD
}

# Writes $2 to $1 where it differs; 1 where it stood already.
memory_guard_file() {
    [ ! -L "$1" ] || refuse "a link stands at $1; nothing was written there"
    [ ! -f "$1" ] || [ "$(cat -- "$1")" != "$2" ] || return 1
    mkdir -p -- "$(dirname -- "$1")"
    { printf '%s\n' "$2" > "$1.new" && chmod 0644 -- "$1.new" && mv -f -- "$1.new" "$1"; } \
        || refuse "$1 could not be written"
}

# Gives the host's own services their part (MEMORY_KEPT_*), all of it scaled to at most a quarter of the machine, set
# through systemd only where it differs. system.slice gets exactly its services' sum: a cgroup's part counts only
# below a parent that has it, and Docker's containers stand in that slice.
memory_keep_host() {
    local total=0 sum=0 one unit mb share=1000 wanted=() entry
    read -r _ total _ < <(grep '^MemTotal:' /proc/meminfo)
    total=$((total / 1024))
    for one in $MEMORY_KEPT_SERVICES; do
        unit="${one%:*}.service"
        [ "$(systemctl show -p LoadState --value "$unit" 2>/dev/null)" = loaded ] || continue
        # An alias (dbus for dbus-broker, ssh for sshd) is the same unit: counted once, under its own name.
        [ "$(systemctl show -p Id --value "$unit" 2>/dev/null)" = "$unit" ] || continue
        wanted+=("$unit:${one##*:}")
        sum=$((sum + ${one##*:}))
    done
    mb=$((sum + MEMORY_KEPT_SESSIONS + MEMORY_KEPT_INIT))
    [ "$mb" -le $((total / 4)) ] || share=$((total * 250 / mb))
    sum=0
    for entry in "${wanted[@]}"; do sum=$((sum + ${entry##*:} * share / 1000)); done
    # The slice first: a service's part counts from the moment its parent has it.
    memory_keep system.slice "$sum"
    memory_keep user.slice $((MEMORY_KEPT_SESSIONS * share / 1000))
    memory_keep init.scope $((MEMORY_KEPT_INIT * share / 1000))
    for entry in "${wanted[@]}"; do memory_keep "${entry%:*}" $((${entry##*:} * share / 1000)); done
}

# Gives the unit $1 a part of $2 MB and prints what its cgroup says after: "kept <unit> <bytes>|unread".
memory_keep() {
    local bytes=$(($2 * 1048576)) group now=unread
    if [ "$(systemctl show -p MemoryMin --value "$1" 2>/dev/null)" != "$bytes" ]; then
        systemctl set-property "$1" "MemoryMin=$bytes" >/dev/null 2>&1 || true
    fi
    group="$(systemctl show -p ControlGroup --value "$1" 2>/dev/null)" || group=""
    if [ -n "$group" ] && [ -r "/sys/fs/cgroup$group/memory.min" ]; then
        now="$(cat -- "/sys/fs/cgroup$group/memory.min")"
    fi
    printf 'kept %s %s\n' "$1" "$now"
}

# Whether this machine is a container itself (since 81): the server it runs on looks after its memory, and systemd in
# it may give the guard neither its scheduling nor its locked memory. A unit written there before is taken away; prints
# the one line that says it.
memory_guard_contained() {
    local unit="/etc/systemd/system/$MEMORY_GUARD_UNIT.service"
    systemd-detect-virt --quiet --container 2>/dev/null || return 1
    if [ -e "$unit" ]; then
        systemctl disable --now --quiet "$MEMORY_GUARD_UNIT.service" >/dev/null 2>&1 || true
        ! systemctl is-active --quiet "$MEMORY_GUARD_UNIT.service" || refuse "the memory guard did not stop"
        rm -f -- "$unit" || refuse "$unit could not be removed"
        systemctl daemon-reload >/dev/null 2>&1 || true
        systemctl reset-failed "$MEMORY_GUARD_UNIT.service" >/dev/null 2>&1 || true
    fi
    echo 'guard contained'
}

# Prints why the guard ended, by its journal: its own last words, else what systemd says it could not do for it.
memory_guard_why() {
    { journalctl --no-pager -q -o cat -u "$MEMORY_GUARD_UNIT.service" -n 40 2>/dev/null || true; } \
        | awk -v unit="$MEMORY_GUARD_UNIT" '
            index($0, unit) == 0 && !/systemd/ && NF { own = $0 }
            index($0, unit ".service: ") == 1 && /[Ff]ailed|denied|not permitted/ && !/Failed with result/ {
                its = substr($0, length(unit) + 11)
            }
            END { print own != "" ? own : its != "" ? its : "its journal gives no reason" }'
}

# Prints whether the guard runs and every event after the moment $1 (epoch seconds, 0 for all kept).
memory_guard_state() {
    if systemctl is-active --quiet "$MEMORY_GUARD_UNIT.service"; then echo 'guard on'; else echo 'guard off'; fi
    [ -f "$MEMORY_GUARD_HOME/events" ] || return 0
    awk -F '\t' -v after="$1" '$1 == "event" && $2 + 0 > after + 0 && told++ < 200' "$MEMORY_GUARD_HOME/events"
}

# What ssh-penalties writes (since 56): sshd's own configuration and folder of drop-ins, the one file of its own there,
# and the interim file written by hand on Gobelijn before it, which it removes and nothing else (SshPenalties.CONFIG,
# DROP_INS, FILE and INTERIM, bound by PrivilegedHelperDriftTest). sshd takes the first value it reads of a keyword, and
# Debian includes the drop-ins first, in name order, so a file named before this one wins over it.
SSH_CONFIG=/etc/ssh/sshd_config
SSH_DROP_INS=/etc/ssh/sshd_config.d
SSH_PENALTIES_FILE=/etc/ssh/sshd_config.d/10-hohenheim-never-penalised.conf
SSH_PENALTIES_INTERIM=/etc/ssh/sshd_config.d/50-own-addresses-never-penalised.conf

# sshd's configuration as sshd -T answers it, each keyword in lower case (since 84): OpenSSH 10.6 prints them as its
# manual spells them (PerSourcePenaltyExemptList), where every older one prints them in lower case. Fails as sshd does,
# with its words as they are. Further arguments are sshd's own (-C, for one account).
sshd_answers() {
    local said
    said="$(sshd -T "$@" 2>&1)" || { printf '%s\n' "$said"; return 1; }
    printf '%s\n' "$said" | sed 's/^[A-Za-z0-9]*/\L&/'
}

# Puts back what stood before ssh-penalties wrote, from the folder $1 it was kept in: its own file as it was, or none
# where there was none, and the interim file; tries every one, and fails saying which it could not put back.
ssh_penalties_restore() {
    local kept="$1" lost=""
    if [ -f "$kept/own" ]; then
        mv -f -- "$kept/own" "$SSH_PENALTIES_FILE" || lost="$lost $SSH_PENALTIES_FILE (kept as $kept/own)"
    else
        rm -f -- "$SSH_PENALTIES_FILE" || lost="$lost $SSH_PENALTIES_FILE (to be taken away)"
    fi
    if [ -f "$kept/interim" ]; then
        mv -f -- "$kept/interim" "$SSH_PENALTIES_INTERIM" || lost="$lost $SSH_PENALTIES_INTERIM (kept as $kept/interim)"
    fi
    rmdir -- "$kept" 2>/dev/null || true
    if [ -n "$lost" ]; then
        printf 'hohenheim-helper: refused: what stood could not all be put back:%s; sshd runs as it did, but restart it only after they are\n' "$lost" >&2
        return 1
    fi
}

# Reloads the sshd that runs as a unit (ssh.service, Debian's name, or sshd.service), or prints "reload none" where
# none runs: an sshd that starts later reads the files then. Fails with systemctl's own words.
# AIDEV-NOTE: its status is always named: a bare return answers, on a way out (a trap), what stood before the trap.
ssh_penalties_reload() {
    local unit
    for unit in ssh.service sshd.service; do
        if systemctl is-active --quiet "$unit" 2>/dev/null; then
            systemctl reload "$unit" 2>&1 || return 1
            return 0
        fi
    done
    echo 'reload none'
}

# What ssh-recording writes (since 89; SshRecording, bound by PrivilegedHelperDriftTest).
SSH_RECORDING_UNIT=hohenheim-ssh-recording.service
SSH_RECORDING_UNIT_FILE=/etc/systemd/system/hohenheim-ssh-recording.service
SSH_RECORDING_CONFIG=/etc/hohenheim-audit
SSH_RECORDING_RUN=/run/hohenheim-ssh
SSH_RECORDING_SPOOL=/usr/local/libexec/hohenheim/ssh-spool

# Whether the recorder runs with every rule it was given.
ssh_recording_runs() {
    systemctl is-active --quiet "$SSH_RECORDING_UNIT" || return 1
    # auditd lives on without its plugin, which it brings back ten times and no more.
    [ "$(grep -c . "/sys/fs/cgroup$(systemctl show -p ControlGroup --value "$SSH_RECORDING_UNIT")/cgroup.procs" 2>/dev/null)" -ge 2 ] || return 1
    [ "$(auditctl -l 2>/dev/null | grep -c 'hohenheim-')" = "$(grep -c 'hohenheim-' "$SSH_RECORDING_CONFIG/rules")" ] \
        && auditctl -s 2>/dev/null | grep -qx 'enabled [12]'
}

# The rules: who signed in is what a login uid says, so what has none is not even looked at ("never,task"), nor what
# signed in inside a container of its own users (from 65536).
ssh_recording_rules() {
    local bits place home homes=""
    printf '%s\n' '-D' '-b 8192' '-f 1' '--backlog_wait_time 0'
    for bits in PROCTITLE CRED_ACQ CRED_DISP CRED_REFR USER_CMD USER_ACCT USER_AUTH SERVICE_START SERVICE_STOP BPF NETFILTER_CFG; do
        printf -- '-a always,exclude -F msgtype=%s\n' "$bits"
    done
    printf '%s\n' '-a always,exclude -F auid=unset' '-a always,exclude -F auid>=65536' '-a never,task -F auid=unset' \
        '-a never,task -F auid>=65536' '-a always,exit -F arch=b64 -S execve -S execveat -F auid<65536 -k hohenheim-run'
    [ "$(uname -m)" != x86_64 ] \
        || printf '%s\n' '-a always,exit -F arch=b32 -S execve -S execveat -F auid<65536 -k hohenheim-run'
    while IFS=: read -r _ _ _ _ _ home _; do
        case " $homes " in *" $home "*) continue ;; esac
        [[ "$home" =~ ^/[A-Za-z0-9._/-]+$ ]] && [ -d "$home/.ssh" ] && homes+=" $home" || true
    done < <(getent passwd)
    for place in /etc/passwd /etc/shadow /etc/group /etc/sudoers /etc/sudoers.d /etc/ssh /etc/pam.d /etc/hohenheim-audit; do
        ssh_recording_rule "$place" hohenheim-in
    done
    for home in $homes; do ssh_recording_rule "$home/.ssh" hohenheim-in; done
    for place in /etc/crontab /etc/cron.d /etc/cron.hourly /etc/cron.daily /etc/cron.weekly /etc/cron.monthly \
            /var/spool/cron /etc/systemd/system /etc/ld.so.preload /etc/profile.d /etc/rc.local; do
        ssh_recording_rule "$place" hohenheim-starts
    done
}

ssh_recording_rule() {
    if [ -d "$1" ]; then
        printf -- '-a always,exit -F arch=b64 -F dir=%s -F perm=wa -F auid<65536 -k %s\n' "$1" "$2"
    elif [ -f "$1" ]; then
        printf -- '-a always,exit -F arch=b64 -F path=%s -F perm=wa -F auid<65536 -k %s\n' "$1" "$2"
    fi
}

# Puts the text on stdin at $1 with mode $2; prints "new" where something else stood there.
ssh_recording_put() {
    local fresh
    [ ! -L "$1" ] || refuse "a link stands at $1; nothing was written there"
    fresh="$(mktemp -- "$1.XXXXXX")" || refuse "$1 cannot be written"
    cat > "$fresh" && chmod "$2" -- "$fresh" || { rm -f -- "$fresh"; refuse "$1 could not be written"; }
    if [ -f "$1" ] && cmp -s -- "$fresh" "$1"; then
        rm -f -- "$fresh"
    else
        mv -f -- "$fresh" "$1" || refuse "$1 could not be written"
        echo new
    fi
}

# Writes the recorder for the group $1 that may read it, and starts it where it does not run as written.
ssh_recording_write() {
    local new="" known=no
    [ ! -e "$SSH_RECORDING_UNIT_FILE" ] || known=yes
    mkdir -p -m 0750 -- "$SSH_RECORDING_CONFIG" "$SSH_RECORDING_CONFIG/plugins.d"
    new+="$(ssh_recording_put "$SSH_RECORDING_CONFIG/auditd.conf" 0640 <<'CONF'
# Written whole by hohenheim-helper ssh-recording; do not edit. Nothing raw is written to a disk.
local_events = yes
write_logs = no
log_format = RAW
priority_boost = 4
name_format = NONE
space_left = 75
admin_space_left = 50
space_left_action = IGNORE
admin_space_left_action = IGNORE
disk_full_action = IGNORE
disk_error_action = IGNORE
q_depth = 20000
overflow_action = SYSLOG
max_restarts = 10
plugin_dir = /etc/hohenheim-audit/plugins.d
CONF
)"
    new+="$(ssh_recording_put "$SSH_RECORDING_CONFIG/plugins.d/spool.conf" 0640 <<'CONF'
active = yes
direction = out
path = /usr/local/libexec/hohenheim/ssh-spool
type = always
args = /run/hohenheim-ssh
format = string
CONF
)"
    new+="$(ssh_recording_put "$SSH_RECORDING_SPOOL" 0750 <<'PERL'
#!/usr/bin/perl
# Written whole by hohenheim-helper ssh-recording; do not edit. Puts what auditd says on files in memory, a new one at
# each start and every 8 MiB, the oldest gone past eight; Hohenheim reads them, blanks what is secret and keeps the rest.
use strict; use warnings;
my ($dir) = @ARGV; my ($each, $most) = (8388608, 8);
umask 0027; $SIG{HUP} = 'IGNORE';
open(my $up, '<', '/proc/uptime') or exit 1; my ($since) = split / /, <$up>; close $up;
my $born = sprintf('%012d', $since * 100); my ($part, $size, $buffer, $short) = (0, 0, '', 0); my $out;
my (%run, @run, %long);
sub all {
    opendir(my $all, $dir) or return ();
    my @all = sort grep { /^\d+-\d+$/ } readdir $all; closedir $all;
    return @all;
}
sub fresh {
    close $out if $out; undef $out;
    open($out, '>', sprintf('%s/%s-%06d', $dir, $born, $part++)) or do { undef $out; return; };
    $size = 0;
    my @old = all();
    unlink $dir . '/' . shift @old while @old > $most;
}
# Whether all of it was written; with no room left in memory the older files go first.
sub put {
    my ($text) = @_; my $at = 0;
    fresh() if !$out || $size + length($text) > $each;
    return 0 unless $out;
    while ($at < length $text) {
        my $wrote = syswrite($out, $text, length($text) - $at, $at);
        if ($wrote) { $at += $wrote; $size += $wrote; next; }
        my @old = all(); pop @old;
        return 0 unless @old && unlink(map { "$dir/$_" } @old);
    }
    return 1;
}
fresh();
while (my $got = sysread(STDIN, $buffer, 65536, length $buffer)) {
    my ($say, $from) = ('', 0);
    while ((my $end = index($buffer, "\n", $from)) >= 0) {
        my $line = substr($buffer, $from, $end - $from); $from = $end + 1;
        next unless $line =~ /^(?:node=\S+ )?type=(SYSCALL|EXECVE|PATH|CWD|EOE|LOGIN|USER_START|USER_END|CONFIG_CHANGE|DAEMON_\w+) msg=audit\([\d.]+:(\d+)\)/;
        my ($type, $serial) = ($1, $2);
        if ($type eq 'SYSCALL' && $line =~ /key="hohenheim-run"/) {
            next if $line =~ / success=no /;
            $run{$serial} = 1; push @run, $serial;
            if (@run > 4096) { my $gone = shift @run; delete $run{$gone}; delete $long{$gone}; }
        }
        next if ($type eq 'PATH' || $type eq 'CWD') && $run{$serial};
        if ($type eq 'EXECVE') { $long{$serial} += length $line; next if $long{$serial} > 40000; }
        $say .= "$line\n";
    }
    substr($buffer, 0, $from) = '';
    $buffer = '' if length($buffer) > 1048576;
    next if $say eq '';
    $short = put($short ? "\nlost\n$say" : $say) ? 0 : 1;
}
PERL
)"
    new+="$(ssh_recording_rules | ssh_recording_put "$SSH_RECORDING_CONFIG/rules" 0640)"
    new+="$(ssh_recording_put "$SSH_RECORDING_UNIT_FILE" 0644 <<CONF
# Written whole by hohenheim-helper ssh-recording; do not edit.
[Unit]
Description=Hohenheim: what is started after an SSH sign-in
[Service]
Type=exec
Group=$1
RuntimeDirectory=hohenheim-ssh
RuntimeDirectoryMode=0750
RuntimeDirectoryPreserve=yes
ExecStart=$(command -v auditd) -n -c $SSH_RECORDING_CONFIG
ExecStartPost=$(command -v auditctl) -R $SSH_RECORDING_CONFIG/rules
ExecStartPost=$(command -v auditctl) -e 1
ExecStop=$(command -v auditctl) -D
ExecStopPost=-$(command -v auditctl) -D
ExecStopPost=-$(command -v auditctl) -e 0
Restart=on-failure
[Install]
WantedBy=multi-user.target
CONF
)"
    if [ -n "$new" ] || ! ssh_recording_runs; then
        systemctl daemon-reload
        systemctl enable --quiet "$SSH_RECORDING_UNIT" 2>/dev/null || true
        [ "$known" = no ] || [ -n "$new" ] || echo 'again'
        systemctl reset-failed --quiet "$SSH_RECORDING_UNIT" 2>/dev/null || true
        systemctl restart "$SSH_RECORDING_UNIT" >/dev/null 2>&1 || refuse "the recorder did not start: $(journalctl -u "$SSH_RECORDING_UNIT" -n 3 -o cat --no-pager 2>/dev/null | tr '\n' ' ')"
    fi
}

# What ssh-passwords writes (since 83; SshPasswords.FILE, SERVICE and PAM, bound by PrivilegedHelperDriftTest): sshd goes
# on asking for a password and refuses every one, so whoever tries one is seen and nobody gets in by it. Two files of
# its own and no edit of another's: a PAM service that refuses in its auth stack and is sshd's own in everything else,
# and the drop-in that points sshd at it, named before every other as sshd keeps the first value it reads.
# AIDEV-NOTE: a key never passes PAM's auth stack, but sshd does set its credentials through it: pam_deny's answer to
# that (cred_err) is passed over, so a key's sign-in runs the rest of the stack as it did. The PAM file stands before the
# drop-in names it and goes after: for a service without a file PAM falls back to "other", which takes passwords.
SSH_PASSWORDS_FILE=/etc/ssh/sshd_config.d/05-hohenheim-passwords.conf
SSH_PASSWORDS_SERVICE=hohenheim-sshd
SSH_PASSWORDS_PAM=/etc/pam.d/hohenheim-sshd
SSH_PASSWORDS_REFUSES='auth [auth_err=die cred_err=ignore default=die] pam_deny.so'
SSH_PASSWORDS_LOCK=/run/hohenheim-ssh-passwords.lock
# The fingerprints of the keys ssh-passwords proved with since the machine started (since 88), one a line: ssh-keys says
# them, so that whoever reads the sign-ins knows these for the helper's own.
SSH_PROOFS=/run/hohenheim-ssh-proofs
# While a change is on its way: the folder what stood is kept in, whether sshd was told of it, and the proof's own
# folder, key, account and the one file that lets its key in.
SSH_KEPT=""
SSH_TOLD=""
SSH_PROOF=""
SSH_PROOF_NAME=""
SSH_PROOF_SLOT=""
SSH_PROOF_SAID=""

# Waits for another change of sshd's settings, the penalties' too, and keeps the next one out until this run ends.
ssh_passwords_alone() {
    exec 9> "$SSH_PASSWORDS_LOCK"
    flock -w 60 9 || refuse "another change of sshd works on this machine now; nothing was done"
}

# One line for each key that opens the account $1 by its file $2: "key <account> <fingerprint> <type> <whole|limited>
# <when the file last changed, seconds since 1970> <the key's own comment>". A key with options of its own is limited.
# AIDEV-NOTE: the file is its account's own, so what is in it is anybody's text: read as sshd does, through links, for
# its first 1 MB and 200 lines that could hold a key, as each costs a program run as root, and only what ssh-keygen
# takes for a public key is said, never a line itself.
ssh_keys_in() {
    local line said print kind comment changed limited lines=0
    changed="$(stat -L -c %Y -- "$2")" || return 1
    while IFS= read -r line || [ -n "$line" ]; do
        lines=$((lines + 1))
        line="${line#"${line%%[![:space:]]*}"}"
        case "$line" in ''|'#'*) continue ;; esac
        said="$(printf '%s\n' "$line" | timeout 5 ssh-keygen -lf - 2>/dev/null)" || continue
        said="$(printf '%s' "${said%%$'\n'*}" | tr -d '\000-\037\177')"
        print="${said#* }"
        print="${print%% *}"
        case "$print" in SHA256:*) ;; *) continue ;; esac
        kind="${said##*\(}"
        # What follows the key itself, never ssh-keygen's word for it: where nothing does, that is the options, whose
        # command may hold anything.
        comment=""
        ! [[ " $line" =~ ^.*[[:space:]]AAAA[A-Za-z0-9+/=]{40,}[[:space:]]+(.*)$ ]] || comment="${BASH_REMATCH[1]}"
        comment="$(printf '%s' "$comment" | tr -d '\000-\037\177')"
        limited=limited
        case "$line" in ssh-*|ecdsa-*|sk-*) limited=whole ;; esac
        printf 'key %s %s %s %s %s %s\n' "$1" "$print" "${kind%\)}" "$limited" "$changed" "${comment:0:120}"
    done < <(timeout 5 head -c 1048576 -- "$2" 2>/dev/null | tr -d '\000' | grep -a 'AAAA' | head -n 200 || true)
    # As many as are read at most: there may be more, so the account counts as not read.
    [ "$lines" -lt 200 ]
}

ssh_passwords_text() {
    printf '%s\n' '# Written whole by hohenheim-helper ssh-passwords; do not edit. sshd asks for a password and every one is' \
        "# refused, whoever's it is, by $SSH_PASSWORDS_PAM: who tries one is seen, and keys go on as they did." \
        'UsePAM yes' "PAMServiceName $SSH_PASSWORDS_SERVICE" 'PasswordAuthentication yes' \
        'KbdInteractiveAuthentication no' 'PermitEmptyPasswords no'
}

# Right or wrong, a password is never looked at: both wait as long as Debian lets a wrong one wait.
ssh_passwords_pam_text() {
    printf '%s\n' '# Written whole by hohenheim-helper ssh-passwords; do not edit. Every password is refused here, unread and after' \
        "# the wait of a wrong one; all else is sshd's own (/etc/pam.d/sshd)." \
        'auth optional pam_faildelay.so delay=2000000' "$SSH_PASSWORDS_REFUSES" '@include sshd'
}

# Whether sshd, whose settings are $1, refuses every password by the two files as they are written here.
ssh_passwords_refused() {
    local line
    [ ! -L "$SSH_PASSWORDS_PAM" ] && [ -f "$SSH_PASSWORDS_PAM" ] && [ ! -L "$SSH_PASSWORDS_FILE" ] \
        && [ -f "$SSH_PASSWORDS_FILE" ] || return 1
    [ "$(cat -- "$SSH_PASSWORDS_PAM")" = "$(ssh_passwords_pam_text)" ] || return 1
    [ "$(cat -- "$SSH_PASSWORDS_FILE")" = "$(ssh_passwords_text)" ] || return 1
    for line in 'usepam yes' "pamservicename $SSH_PASSWORDS_SERVICE" 'passwordauthentication yes' \
            'kbdinteractiveauthentication no'; do
        case $'\n'"$1"$'\n' in *$'\n'"$line"$'\n'*) ;; *) return 1 ;; esac
    done
}

# The accounts somebody could sign in to with a password now, comma separated, sshd's settings being $1: a password
# set, and sshd taking one for it; a directory service's accounts by its PAM module's name. One sshd does not answer
# for counts, as nothing says it is closed.
ssh_passwords_people() {
    local name hash rest seen said=""
    if [ -f "$SSH_PASSWORDS_PAM" ] && grep -qxF -- "$SSH_PASSWORDS_REFUSES" "$SSH_PASSWORDS_PAM"; then
        case $'\n'"$1"$'\n' in *$'\n'"pamservicename $SSH_PASSWORDS_SERVICE"$'\n'*) return 0 ;; esac
    fi
    while IFS=: read -r name hash rest; do
        case "$hash" in ''|'!'*|'*'*|x) continue ;; esac
        [ "${#hash}" -ge 13 ] || continue
        seen="$(sshd_answers -C "user=$name,host=localhost,addr=192.0.2.1")" \
            || seen=$'passwordauthentication yes\npermitrootlogin yes'
        printf '%s\n' "$seen" | grep -qE '^(password|kbdinteractive)authentication yes$' || continue
        [ "$name" != root ] || printf '%s\n' "$seen" | grep -qx 'permitrootlogin yes' || continue
        said="$said${said:+,}$name"
    done < /etc/shadow
    if printf '%s\n' "$1" | grep -qE '^(password|kbdinteractive)authentication yes$'; then
        for name in pam_sss pam_ldap pam_winbind pam_krb5; do
            ! grep -qsE "^[^#]*$name\\.so" /etc/pam.d/common-auth /etc/pam.d/sshd || said="$said${said:+,}$name"
        done
    fi
    printf '%s' "$said"
}

# Signs in to the running sshd over a new connection with the proof's key, trying $1 times a second apart: sshd reads
# its settings again shortly after it was told to. Else SSH_PROOF_SAID holds what ssh said.
ssh_passwords_sign_in() {
    local try said=""
    for ((try = 0; try < $1; try++)); do
        [ "$try" -eq 0 ] || sleep 1
        said="$(timeout 8 ssh -F none -n -T -i "$SSH_PROOF/key" -p "$SSH_PROOF_PORT" -o IdentitiesOnly=yes \
            -o IdentityAgent=none -o BatchMode=yes -o PreferredAuthentications=publickey -o ControlPath=none \
            -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null -o GlobalKnownHostsFile=/dev/null \
            -o LogLevel=ERROR -o ConnectTimeout=5 "$SSH_PROOF_NAME@$SSH_PROOF_AT" 2>&1)" || true
        case "$said" in *"$SSH_PROOF_WORD"*) return 0 ;; esac
    done
    SSH_PROOF_SAID="${said##*$'\n'}"
    SSH_PROOF_SAID="${SSH_PROOF_SAID:-no answer}"
    return 1
}

# Runs a command as the account $1, in whose folders nothing is written or removed as root.
ssh_passwords_as() {
    local name="$1"
    shift
    setpriv --reuid="$name" --regid="$(id -g -- "$name")" --init-groups -- "$@"
}

# Takes away the file that lets the proof's key in.
ssh_passwords_close() {
    [ -n "$SSH_PROOF_SLOT" ] || return 0
    ssh_passwords_as "$SSH_PROOF_NAME" rm -f -- "$SSH_PROOF_SLOT" || return 1
    SSH_PROOF_SLOT=""
}

# Finds an account that signs in here with a key and signs in to it with a key made for this run, before anything is
# changed: what this proves now it can prove again after. Its key goes in a file of its own beside the account's, which
# sshd reads too (Debian's authorized_keys2) and nobody else has, from this machine alone and for one harmless command.
ssh_passwords_prove() {
    local listen name home shell files file holds slot tried=0 mark='hohenheim-ssh-proof'
    SSH_PROOF="$(mktemp -d /run/hohenheim-ssh-proof.XXXXXX)" || refuse "no folder for a key could be made; nothing was written"
    ssh-keygen -q -t ed25519 -N '' -C "$mark" -f "$SSH_PROOF/key" </dev/null >/dev/null 2>&1 \
        || refuse "no key could be made to prove that one still gets in; nothing was written"
    # Written before it is tried, so no sign-in of it is ever read before its name stands here.
    ssh-keygen -lf "$SSH_PROOF/key.pub" | cut -d ' ' -f 2 >> "$SSH_PROOFS" \
        || refuse "the key to prove with could not be noted; nothing was written"
    SSH_PROOF_WORD="proof-${SSH_PROOF##*.}"
    listen="$(printf '%s\n' "$1" | sed -n 's/^listenaddress //p' | sort | head -n 1)"
    SSH_PROOF_PORT="${listen##*:}"
    SSH_PROOF_AT="${listen%:*}"
    SSH_PROOF_AT="${SSH_PROOF_AT#[}"
    SSH_PROOF_AT="${SSH_PROOF_AT%]}"
    case "$SSH_PROOF_AT" in 0.0.0.0) SSH_PROOF_AT=127.0.0.1 ;; ::) SSH_PROOF_AT=::1 ;; esac
    [ -n "$SSH_PROOF_AT" ] && [[ "$SSH_PROOF_PORT" =~ ^[0-9]+$ ]] \
        || refuse "sshd does not say where it listens; nothing was written"
    SSH_PROOF_SAID="none has a key beside which another can stand"
    while IFS=: read -r name _ _ _ _ home shell; do
        [ -d "$home" ] || continue
        case "$shell" in */nologin|*/false|'') continue ;; esac
        files="$(sshd_answers -C "user=$name,host=localhost,addr=$SSH_PROOF_AT" \
            | sed -n 's/^authorizedkeysfile //p')" || continue
        holds=""
        slot=""
        for file in $files; do
            file="${file//%h/$home}"
            file="${file//%u/$name}"
            case "$file" in none) continue ;; /*) ;; *) file="$home/$file" ;; esac
            # One left by a run that was cut off: its key is gone, so nothing gets in by it.
            if [ -f "$file" ] && [ ! -L "$file" ] && [ "$(wc -l < "$file")" -le 1 ] && grep -q " $mark\$" -- "$file"; then
                ssh_passwords_as "$name" rm -f -- "$file" || true
            fi
            if [ -s "$file" ]; then
                holds=yes
            elif [ ! -e "$file" ] && [ ! -L "$file" ] && [ -d "${file%/*}" ]; then
                slot="${slot:-$file}"
            fi
        done
        [ -n "$holds" ] && [ -n "$slot" ] || continue
        SSH_PROOF_NAME="$name"
        # The names stand in the inner shell's own words, never in this one's.
        # shellcheck disable=SC2016
        ssh_passwords_as "$name" sh -c 'umask 077; set -C; printf "%s\n" "$2" > "$1"' sh "$slot" \
            "restrict,from=\"$SSH_PROOF_AT\",command=\"echo $SSH_PROOF_WORD\" $(cat -- "$SSH_PROOF/key.pub")" 2>/dev/null \
            || continue
        SSH_PROOF_SLOT="$slot"
        ! ssh_passwords_sign_in 1 || return 0
        ssh_passwords_close || refuse "$slot could not be taken away again; nothing else was written"
        tried=$((tried + 1))
        [ "$tried" -lt 3 ] || break
    done < <(getent passwd)
    refuse "no account here could be signed in to with a key over a new connection, so it could not be proven that keys still get in after it; nothing was written: $SSH_PROOF_SAID"
}

# Tells the running sshd to read its settings again; an sshd found dead after it is started.
ssh_passwords_tell() {
    local said
    if [ -n "$SSH_UNIT" ] && ! systemctl is-active --quiet "$SSH_UNIT"; then
        systemctl reset-failed "$SSH_UNIT" >/dev/null 2>&1 || true
        systemctl start "$SSH_UNIT" 2>&1 || return 1
        return 0
    fi
    said="$(ssh_penalties_reload)" || { printf '%s' "$said"; return 1; }
    sleep 1
}

# Every way out: what stood is put back unless the change was proven, sshd told of it, and the proof's key taken away.
ssh_passwords_end() {
    local code=$? lost=""
    trap - EXIT HUP INT TERM
    if [ -n "$SSH_KEPT" ]; then
        # What refuses stands before sshd is pointed at it, and goes after.
        [ ! -f "$SSH_KEPT/pam" ] || mv -f -- "$SSH_KEPT/pam" "$SSH_PASSWORDS_PAM" || lost="$lost $SSH_PASSWORDS_PAM"
        if [ -f "$SSH_KEPT/conf" ]; then
            mv -f -- "$SSH_KEPT/conf" "$SSH_PASSWORDS_FILE" || lost="$lost $SSH_PASSWORDS_FILE"
        else
            rm -f -- "$SSH_PASSWORDS_FILE" || lost="$lost $SSH_PASSWORDS_FILE"
        fi
        if [ -n "$SSH_TOLD" ]; then
            ssh_passwords_tell >/dev/null 2>&1 || lost="$lost (sshd did not take it back)"
            ssh_passwords_sign_in 5 || lost="$lost (a key does not sign in yet: $SSH_PROOF_SAID)"
        fi
        if [ -n "$SSH_NO_PAM" ] && [ ! -e "$SSH_PASSWORDS_FILE" ]; then
            rm -f -- "$SSH_PASSWORDS_PAM" || lost="$lost $SSH_PASSWORDS_PAM"
        fi
        if [ -z "$lost" ]; then
            rmdir -- "$SSH_KEPT" 2>/dev/null || true
        else
            printf 'hohenheim-helper: refused: what stood is not all back:%s; keep this connection open and look at %s\n' \
                "$lost" "$SSH_KEPT" >&2
            code=77
        fi
    fi
    ssh_passwords_close || printf 'hohenheim-helper: %s could not be taken away; its key is gone\n' "$SSH_PROOF_SLOT" >&2
    [ -z "$SSH_PROOF" ] || rm -rf -- "$SSH_PROOF"
    exit "$code"
}

# Writes the file $1 with the text $2, whole or not at all.
ssh_passwords_write() {
    local fresh
    fresh="$(mktemp -- "$1.XXXXXX")" || return 1
    printf '%s\n' "$2" > "$fresh" && chmod 0644 -- "$fresh" && sync -- "$fresh" && mv -f -- "$fresh" "$1" && return 0
    rm -f -- "$fresh"
    return 1
}

# Switches every password's refusal $1 (on or off), sshd's settings being $2: proven with a key over a new connection
# before and after, and what stood put back by itself where any step fails. Open connections stay throughout.
ssh_passwords_switch() {
    local said after
    SSH_UNIT=""
    for said in ssh.service sshd.service; do
        [ -n "$SSH_UNIT" ] || ! systemctl is-active --quiet "$said" 2>/dev/null || SSH_UNIT="$said"
    done
    # An sshd nothing here can tell would go on by what it read at its start, whatever the files say.
    [ -n "$SSH_UNIT" ] || systemctl is-active --quiet ssh.socket 2>/dev/null \
        || refuse "sshd runs here by no unit that could be told (ssh.service, sshd.service, ssh.socket); nothing was written"
    SSH_NO_PAM=""
    [ -e "$SSH_PASSWORDS_PAM" ] || SSH_NO_PAM=yes
    trap ssh_passwords_end EXIT
    trap 'exit 143' HUP INT TERM
    ssh_passwords_prove "$2"
    said="$(mktemp -d /etc/ssh/hohenheim-kept.XXXXXX)" || refuse "what stands could not be kept aside; nothing was written"
    for after in "pam $SSH_PASSWORDS_PAM" "conf $SSH_PASSWORDS_FILE"; do
        [ ! -f "${after#* }" ] || cp -p -- "${after#* }" "$said/${after%% *}" \
            || { rm -rf -- "$said"; refuse "${after#* } could not be kept aside; nothing was written"; }
    done
    SSH_KEPT="$said"
    if [ "$1" = on ]; then
        ssh_passwords_write "$SSH_PASSWORDS_PAM" "$(ssh_passwords_pam_text)" \
            && ssh_passwords_write "$SSH_PASSWORDS_FILE" "$(ssh_passwords_text)" \
            || refuse "sshd's settings could not be written; what stood is back"
    else
        rm -f -- "$SSH_PASSWORDS_FILE" || refuse "$SSH_PASSWORDS_FILE could not be taken away; what stood is back"
    fi
    said="$(sshd -t 2>&1)" \
        || refuse "sshd's own check refused it, so what stood is back and sshd was not told: ${said##*$'\n'}"
    after="$(sshd_answers)" || refuse "sshd does not say its settings after it; what stood is back"
    [ "$1" = off ] || ssh_passwords_refused "$after" \
        || refuse "another of sshd's files is read before $SSH_PASSWORDS_FILE and says otherwise; what stood is back"
    SSH_TOLD=yes
    said="$(ssh_passwords_tell)" || refuse "sshd did not take it, so what stood is back: ${said##*$'\n'}"
    ssh_passwords_sign_in 5 \
        || refuse "no key got in over a new connection after it, so what stood is back: $SSH_PROOF_SAID"
    said="$SSH_KEPT"
    SSH_KEPT=""
    [ "$1" = on ] || rm -f -- "$SSH_PASSWORDS_PAM"
    rm -rf -- "$said"
    echo 'written'
}

# Refuses an nft table outside Hohenheim's own namespace.
nft_table() {
    local plain='^hohenheim_[a-z0-9_]{1,64}$'
    [[ "$1" =~ $plain ]] || refuse "'$1' is not a hohenheim_* table"
}

# Sets BELOW to PATH relative to ROOT when it is ROOT/<c1>/.../<cN>, MIN <= N <= MAX,
# every component plain (not empty, not . or .., no leading dash, no newline).
# A global, never a command substitution: a refusal inside $(...) would end only the
# subshell, and the verb would carry on with an empty path.
below() {
    local root="$1" path="$2" min="$3" max="$4" rel part count=0
    case "$path" in
        "$root"/*) ;;
        *) refuse "'$path' is not below $root" ;;
    esac
    rel="${path#"$root"/}"
    case "$rel" in
        ''|/*|*/|*//*) refuse "'$path' is not a plain path" ;;
    esac
    case "$rel" in
        *$'\n'*) refuse "a path may not carry a newline" ;;
    esac
    local IFS=/
    for part in $rel; do
        count=$((count + 1))
        case "$part" in
            .|..|-*) refuse "'$path' has an unsafe component '$part'" ;;
        esac
    done
    if [ "$count" -lt "$min" ] || [ "$count" -gt "$max" ]; then
        refuse "'$path' is not $min..$max levels below $root"
    fi
    BELOW="$rel"
}

# cd, physically, into ROOT/REL (REL may be empty), refusing a symlink on the way.
enter() {
    local root="$1" rel="$2" real part
    [ -d "$root" ] || refuse "$root is not a directory"
    cd -P -- "$root" || refuse "cannot enter $root"
    real="$(pwd -P)"
    [ -n "$rel" ] || return 0
    local IFS=/
    for part in $rel; do
        [ ! -L "$part" ] || refuse "'$part' is a symlink"
        [ -d "$part" ] || refuse "'$part' is not a directory"
        cd -P -- "$part" || refuse "cannot enter '$part'"
        real="$real/$part"
        [ "$(pwd -P)" = "$real" ] || refuse "'$part' moved while it was being entered"
    done
}

# Creates ROOT/NAME as a directory unless it is one already; never follows a symlink.
ensure_dir() {
    local name="$1"
    [ ! -L "$name" ] || refuse "'$name' is a symlink"
    [ -d "$name" ] || mkdir -- "./$name"
}

# Sets BELOW to a volume: <instance>/<name> below the volume root, never the snapshot tree.
volume() {
    below "$VOLUME_ROOT" "$1" 2 2
    case "$BELOW" in
        .snapshots/*) refuse "'$1' is in the snapshot tree" ;;
    esac
}

# Prints the mount point of every disk pool mounted now: /srv/pool/<name> over its own volume hoh_<name>/data.
pool_roots() {
    local target source name plain='^[a-z][a-z0-9]{0,15}$'
    findmnt -rn -o TARGET,SOURCE 2>/dev/null | while read -r target source; do
        case "$target" in
            "$POOL_MOUNTS"/*) ;;
            *) continue ;;
        esac
        name="${target#"$POOL_MOUNTS"/}"
        if [[ "$name" =~ $plain ]] && { [ "$source" = "/dev/mapper/hoh_$name-data" ] || [ "$source" = "hoh-$name" ] \
                || [ "$(lsblk -dnr -o PARTLABEL "$source" 2>/dev/null || true)" = "hoh-$name-one" ]; }; then
            printf '%s\n' "$target"
        fi
    done || true
}

# Sets PLACES_ROOT to the places folder of a pool's drive $1 is or lies below, and PLACES_MOUNT to where that drive is
# mounted, both empty for any other path. Judges the text alone: whether the drive is there is places_there's.
places_of() {
    local plain="^($POOL_MOUNTS/\\.[a-z][a-z0-9]{0,15}/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12})/\\.hohenheim-places(/|\$)"
    PLACES_ROOT=""
    PLACES_MOUNT=""
    [[ "$1" =~ $plain ]] || return 0
    PLACES_MOUNT="${BASH_REMATCH[1]}"
    PLACES_ROOT="$PLACES_MOUNT/$PLACES_FOLDER"
}

# Refuses unless the file system mounted at PLACES_MOUNT is the drive's own, the Btrfs its folder is named after: with
# the drive away its mount point is an empty folder of the system disk.
places_there() {
    [ "$(findmnt -n -o FSTYPE,UUID --mountpoint "$PLACES_MOUNT" 2>/dev/null | tr -s ' ' || true)" \
        = "btrfs ${PLACES_MOUNT##*/}" ] || refuse "the drive of $PLACES_MOUNT is away, so nothing is done there"
}

# Refuses $1 unless it is the root of a storage area of this server, a pool mounted now or a pool's drive's places.
known_root() {
    local candidate
    places_of "$1"
    [ -z "$PLACES_ROOT" ] || [ "$1" != "$PLACES_ROOT" ] || return 0
    for candidate in "$VOLUME_ROOT_FIRST" ${AREA_ROOTS[@]+"${AREA_ROOTS[@]}"}; do
        [ "$1" != "$candidate" ] || return 0
    done
    while read -r candidate; do
        [ -z "$candidate" ] || [ "$1" != "$candidate" ] || return 0
    done <<< "$(pool_roots)"
    refuse "'$1' is not the mount point of a storage area or pool of this server"
}

# Makes the folder $3 at the mount point $2 of a storage area or a mounted pool of this server when missing and gives
# it to the account sudo runs verb $1 for (the service), mode 0700 (staging-own, backups-own). A further area that is
# not mounted is refused (since 59), so nothing is made on the system disk beneath an area whose drive is away.
own_area_folder() {
    local verb="$1" root="$2" folder="$3"
    known_root "$root"
    [ "$root" = "$VOLUME_ROOT_FIRST" ] || mountpoint -q -- "$root" \
        || refuse "$root is not mounted: its drive is away, so nothing is made there"
    case "${SUDO_UID:-}" in
        ''|0|*[!0-9]*) refuse "$verb gives the folder to the account sudo runs it for, and sudo named none" ;;
    esac
    case "${SUDO_GID:-}" in
        ''|*[!0-9]*) refuse "$verb gives the folder to the group sudo runs it for, and sudo named none" ;;
    esac
    enter "$root" ""
    ensure_dir "$folder"
    # Entered with the per-component checks, then changed as "." alone: a symlink or a folder swapped in after the
    # check above is refused or never followed, so root changes nothing but the folder it stands in.
    enter "$root" "$folder"
    chown -h "$SUDO_UID:$SUDO_GID" .
    chmod 0700 .
}

# Sets VOLUME_ROOT to the root of the storage area PATH lies below: a further area's, a mounted pool's or the places
# folder of one drive of a pool (since 86), made root's alone when missing; else the first one's.
pick_root() {
    local candidate
    places_of "$1"
    if [ -n "$PLACES_ROOT" ]; then
        places_there
        enter "$PLACES_MOUNT" ""
        ensure_dir "$PLACES_FOLDER"
        enter "$PLACES_MOUNT" "$PLACES_FOLDER"
        chown root:root .
        chmod 0700 .
        VOLUME_ROOT="$PLACES_ROOT"
        return 0
    fi
    VOLUME_ROOT="$VOLUME_ROOT_FIRST"
    for candidate in ${AREA_ROOTS[@]+"${AREA_ROOTS[@]}"}; do
        case "$1" in
            "$candidate"/*) VOLUME_ROOT="$candidate"; return 0 ;;
        esac
    done
    while read -r candidate; do
        case "$1" in
            "$candidate"/*) [ -z "$candidate" ] || { VOLUME_ROOT="$candidate"; return 0; } ;;
        esac
    done <<< "$(pool_roots)"
}

# Removes from the volume $2 of area $1 what the folder stood in does not hold the same, by kind, size and time: what
# went from it, and a file a copy was cut off in, which its own newer time would keep. Stands in that folder again after.
split_mirror() {
    local from entry
    from="$(pwd -P)"
    enter "$1" "$2"
    # Reversed, a folder comes after what it held.
    comm -z -13 <(split_entries "$from" | sort -z) <(split_entries "$(pwd -P)" | sort -z) | sort -rz \
        | while IFS= read -r -d '' entry; do rm -d -f -- "./${entry#*/*/*/}"; done
    cd -P -- "$from"
}

# Every entry of the folder $1 as <kind>/<size>/<time>/<path>, a folder's size and time left out: storages count them
# differently.
split_entries() {
    find "$1" -xdev -mindepth 1 \( -type d -printf 'd/0/0/%P\0' \) -o -printf '%y/%s/%T@/%P\0'
}

# Holds the lock of the ledger of shared groups on fd 6 until the helper ends and reads the ledger; sets GROUP_OF to
# the group the folder $1 holds there, empty for none.
shared_ledger() {
    local folder="$1" group path
    mkdir -p -- "${SHARED_GROUPS%/*}" || refuse "the ledger of shared groups cannot be made"
    exec 6>>"$SHARED_GROUPS_LOCK" || refuse "the lock of the shared groups cannot be opened"
    flock -w 60 6 || refuse "another change of the shared groups works on this machine now; nothing was done"
    GROUP_OF=""
    [ -e "$SHARED_GROUPS" ] || return 0
    while read -r group path; do
        [ "$path" != "$folder" ] || GROUP_OF="$group"
    done < "$SHARED_GROUPS"
}

# Refuses a shared folder's group number that is not one plain decimal of the shared window (no sign, no leading zero,
# so "08001" never passes a comparison as text that 8001 would fail) or that the machine's own group database names.
shared_group() {
    local plain='^[1-9][0-9]{0,4}$'
    [[ "$1" =~ $plain ]] || refuse "'$1' is not a plain numeric group"
    if [ "$1" -lt "$SHARED_GROUP_FIRST" ] || [ "$1" -gt "$SHARED_GROUP_LAST" ]; then
        refuse "group $1 is outside $SHARED_GROUP_FIRST..$SHARED_GROUP_LAST"
    fi
    ! machine_group "$1" || refuse "group $1 is one of this machine's own groups"
}

# Whether the machine's own group database names group $1. The name files-serve gives a served folder's group, so its
# accounts can be members, is no group of the machine's (since 49 for a pool's inner groups too: volume-files and
# volume-repair dropped an inner group once files-serve had named it, so its top folders went unreached).
machine_group() {
    local named
    named="$(getent group "$1" 2>/dev/null | cut -d: -f1)" || true
    [ -n "$named" ] && [ "$named" != "$SERVE_GROUP_PREFIX$1" ]
}

# Replaces the file $1 whole with the text $2 and the mode $3, crash-safe: the text goes to a new file beside it,
# flushed, then renamed over it, so a reader or a crash sees the old text or the new one, never part of either.
replace_file() {
    local target="$1" text="$2" mode="$3" fresh
    fresh="$(mktemp -- "$target.XXXXXX")" || refuse "'$target' cannot be rewritten; it is as it was"
    if ! { printf '%s' "$text" > "$fresh" && chmod "$mode" -- "$fresh" && sync -- "$fresh" \
            && mv -f -- "$fresh" "$target"; }; then
        rm -f -- "$fresh"
        refuse "'$target' could not be rewritten; it is as it was"
    fi
}

# Enters "<group $1> <folder $2>" in the ledger of shared groups; the caller holds its lock (shared_ledger).
ledger_enter() {
    local held=""
    [ ! -e "$SHARED_GROUPS" ] || held="$(cat -- "$SHARED_GROUPS")"
    replace_file "$SHARED_GROUPS" "${held:+$held$'\n'}$1 $2"$'\n' 0644
}

# Prints, one per line, the group every OTHER shared folder of this machine holds than the folder $1: its line in the
# ledger, and the group a folder on this machine's storage areas (<root>/shared/<name>) carries, the ledger's or not (a
# folder a helper older than 23 made has no line there and still holds its number). The one reading of what is taken,
# for a claim and a share alike; the caller holds the ledger's lock (shared_ledger).
shared_groups_elsewhere() {
    local folder="$1" root group path
    if [ -e "$SHARED_GROUPS" ]; then
        while read -r group path; do
            [ "$path" = "$folder" ] || printf '%s\n' "$group"
        done < "$SHARED_GROUPS"
    fi
    while read -r root; do
        [ -n "$root" ] && [ -d "$root/shared" ] && [ ! -L "$root/shared" ] || continue
        find "$root/shared" -mindepth 1 -maxdepth 1 -type d -printf '%G %p\n' 2>/dev/null \
            | while read -r group path; do [ "$path" = "$folder" ] || printf '%s\n' "$group"; done || true
        # A pool of drives as they are holds the top folders of its drives inside its folder, each with the group it
        # came with (an inner group, which that folder's writers run in): no other folder is ever given one.
        if [ "$(findmnt -n -o FSTYPE --mountpoint "$root" 2>/dev/null || true)" = fuse.mergerfs ]; then
            find "$root/shared" -mindepth 2 -maxdepth 2 -type d -printf '%G %p\n' 2>/dev/null \
                | while read -r group path; do case "$path" in "$folder"/*) ;; *) printf '%s\n' "$group" ;; esac; done \
                || true
        fi
    done <<< "$(printf '%s\n' "$VOLUME_ROOT_FIRST" ${AREA_ROOTS[@]+"${AREA_ROOTS[@]}"}; pool_roots)"
}

# Prints, one per line, the owner and the group of every folder directly inside a shared folder of the storage area this
# verb is confined to ($VOLUME_ROOT): the numbers already owning files on the place a folder is made on (a pool of drives
# as they are holds its drives' top folders there, with the owners they came with), which no folder is ever handed as
# its group. Only that one level is read, never what the top folders hold.
shared_numbers_owning() {
    [ -d "$VOLUME_ROOT/shared" ] && [ ! -L "$VOLUME_ROOT/shared" ] || return 0
    find "$VOLUME_ROOT/shared" -mindepth 2 -maxdepth 2 -type d -printf '%U\n%G\n' 2>/dev/null | sort -un || true
}

# Sets FILES_GROUP to the group the shared folder $1 holds in the machine's ledger (the folder must carry it), and
# FILES_GROUPS to it and, on a pool of drives as they are, the inner groups its top folders carry that no other folder
# holds and the machine does not name, comma separated: the groups volume-files runs a verb in. The ledger is read as it
# stands, without its lock: it is only ever replaced whole.
files_groups() {
    local folder="$1" group path own taken
    FILES_GROUP=""
    if [ -e "$SHARED_GROUPS" ]; then
        while read -r group path; do
            [ "$path" != "$folder" ] || FILES_GROUP="$group"
        done < "$SHARED_GROUPS"
    fi
    [ -n "$FILES_GROUP" ] || refuse "'$folder' holds no group on this machine"
    shared_group "$FILES_GROUP"
    own="$(stat -c %g -- "$folder")"
    [ "$own" = "$FILES_GROUP" ] || refuse "'$folder' carries group $own, not its own $FILES_GROUP"
    FILES_GROUPS="$FILES_GROUP"
    [ "$(findmnt -n -o FSTYPE --mountpoint "$VOLUME_ROOT" 2>/dev/null || true)" = fuse.mergerfs ] || return 0
    taken=" $(shared_groups_elsewhere "$folder" | tr '\n' ' ') "
    while read -r group; do
        [ -n "$group" ] && [ "$group" != "$FILES_GROUP" ] || continue
        [ "$group" -ge "$SHARED_GROUP_FIRST" ] && [ "$group" -le "$SHARED_GROUP_LAST" ] || continue
        case "$taken" in *" $group "*) continue ;; esac
        ! machine_group "$group" || continue
        FILES_GROUPS="$FILES_GROUPS,$group"
    done <<< "$(find "$folder" -mindepth 1 -maxdepth 1 -type d -printf '%G\n' 2>/dev/null | sort -un)"
}

# Sets FILES_UID to the number of FILES_USER, making that account first where the machine has none.
files_account() {
    FILES_UID="$(getent passwd "$FILES_USER" | cut -d: -f3)" || FILES_UID=""
    if [ -z "$FILES_UID" ]; then
        # Two verbs may make it at once: the one that loses finds it made.
        useradd --system --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin --user-group \
            "$FILES_USER" >/dev/null 2>&1 || true
        FILES_UID="$(getent passwd "$FILES_USER" | cut -d: -f3)" || FILES_UID=""
    fi
    [[ "$FILES_UID" =~ ^[1-9][0-9]*$ ]] || refuse "the account $FILES_USER could not be made"
}

# Sets FILES_PARENT and FILES_LEAF to the parts of the path $1 inside a shared folder: "/" is the folder itself (both
# empty), "/a/b/c" is "a/b" and "c". Every part plain: not empty, not . or .., no newline.
files_path() {
    local path="$1" rel part parts
    if [ "$path" = / ]; then
        FILES_PARENT=""
        FILES_LEAF=""
        return 0
    fi
    case "$path" in
        /*) ;;
        *) refuse "'$path' is not a path inside the folder" ;;
    esac
    rel="${path#/}"
    case "$rel" in
        ''|*/|*//*) refuse "'$path' is not a plain path" ;;
        *$'\n'*) refuse "a path may not carry a newline" ;;
    esac
    IFS=/ read -r -a parts <<< "$rel"
    for part in "${parts[@]}"; do
        case "$part" in
            .|..) refuse "'$path' has an unsafe part '$part'" ;;
        esac
    done
    FILES_LEAF="${rel##*/}"
    if [ "$FILES_LEAF" = "$rel" ]; then FILES_PARENT=""; else FILES_PARENT="${rel%/*}"; fi
}

# cd, physically, into ROOT/REL as enter does, refusing a link or a file on the way; returns 1 where a part is absent.
files_enter() {
    local root="$1" rel="$2" real part parts
    cd -P -- "$root" || refuse "cannot enter $root"
    real="$(pwd -P)"
    [ -n "$rel" ] || return 0
    IFS=/ read -r -a parts <<< "$rel"
    for part in "${parts[@]}"; do
        [ ! -L "$part" ] || refuse "'$part' is a link"
        [ -e "$part" ] || return 1
        [ -d "$part" ] || refuse "'$part' is not a folder"
        cd -P -- "$part" || refuse "cannot enter '$part'"
        real="$real/$part"
        [ "$(pwd -P)" = "$real" ] || refuse "'$part' moved while it was being entered"
    done
}

# Runs the bash script $1 with the arguments after it as FILES_UID in FILES_GROUPS alone, with no new privileges and no
# capability, in place of this helper (its status is the helper's).
files_as() {
    local script="$1"
    shift
    exec setpriv --reuid="$FILES_UID" --regid="$FILES_GROUP" --groups="$FILES_GROUPS" --no-new-privs \
        --inh-caps=-all --bounding-set=-all -- bash -c "$script" volume-files "$@"
}

# Walks a shared folder for volume-repair (since 40): perl, one process and one pass, every entry reached through the
# directory handle it lies in, never by a path, so no link raced in is ever followed. Arguments: preview|repair, with
# -close (since 55) taking others' write away, 1 for a join (each top folder keeps its own group when it is one of the
# folder's groups, any other is left alone and named), the folder's group, the folder's groups (comma separated), the
# one top folder or "", where an earlier call stopped (hex) or "", the most entries and seconds this call walks, the
# epoch second from which on an entry changed is judged or "" for every entry (since 49), the folder as the join shows
# it, the users every entry names beside the groups and those whose name is taken off (since 85, comma separated or ""),
# then each place walked as <key>=<path> (a join's drive by its UUID, "-" for a plain folder). A directory gets its
# group, the setgid bit, group rwx and a default ACL giving that group rwx and others at most what they have without
# write; a file its group and group rw; owners and others' read and execute never change, nor a folder's sticky bit;
# with -close others lose write once the group has its rights (and, of a folder of several groups, once the entry names
# them all), so no member of a group of the folder loses write; without it others' write is left and counted as world.
# Of a folder of several groups (a pool's inner groups, since 57) every directory and file also names every group of
# the folder in its ACL with the rights its own group has, and every directory's default ACL names them all, so a
# program holding any ONE of them changes all of it (counted as named). Links, set-id files, other kinds and what lies
# on another filesystem are counted and left. A file of several names keeps any of the folder's groups it has (two top
# folders link one file: neither takes it from the other). Prints @@<count> lines, @@top/@@foreign <hex name> <group>,
# @@every <the groups every entry walked names>, up to ten @@sample lines, @@absent for a top folder that is not there,
# then @@next <hex> (where to go on) or @@done; a failure prints them too, then refuses in words.
# AIDEV-NOTE: an entry walked is changed in two steps: its group and the group's rights at once, then in a batch (one
# getfacl and one setfacl per 200 entries, on /proc/<pid>/fd/<n> of handles the walker holds) its ACL, and only after
# that others' write taken away. A file is opened (O_NOFOLLOW, O_NONBLOCK) for that only on a folder of several groups
# or when it needs a change. A top folder of a group none of the folder's is not walked at all, so it keeps others'
# write too (sf_repair_foreign).
# AIDEV-NOTE: -close closes an entry once its group after the walk is one of the folder's: until helper 57 only the
# group it is walked in, as a file of several names keeping another of the folder's groups could then be written by a
# member of this top folder's group only as "anyone"; since 57 every entry of a folder of several groups names them all,
# so that file is closed too.
# AIDEV-NOTE: a group named in an ACL reaches a program through a pool's join only where mergerfs was mounted with
# posix_acl=true (JOIN_OPTIONS since 57; measured on daystrom 2026-12-16, mergerfs 2.42: without it a member of the
# named group is refused through the join and let in on the drive itself). A join mounted before keeps its old
# options until it is mounted again; Hohenheim reads which (JoinedVolumeOperations.takesGroupsByName).
# AIDEV-NOTE: the default ACLs are read and set in batches by getfacl and setfacl on /proc/<pid>/fd/<n> of the
# walker's own open directories (measured on daystrom 2026-12-16: both follow that link to the very directory), so
# no process is started per entry and no path is followed. A file is opened (O_NOFOLLOW, O_NONBLOCK) only when it
# needs a change, and changed only when what was opened is the regular file lstat saw.
# AIDEV-NOTE: the default ACL is what makes a new entry right whatever its writer's umask (Btrfs, through the join,
# Samba and an Incus VM's virtiofs alike: measured on daystrom 2026-12-16, NA1); its "other" entry never carries
# write, or every file made in a 0777 folder would be writable by anyone. With a since, an entry whose ctime is older
# is walked and left unjudged: a chmod, a chown and a rename all set ctime, so what a writer set wrong, or moved in
# from another top folder, is met by the next walk from the folder's keeping (AccessRepairs.keep).
# AIDEV-NOTE: a user is named for a program that holds none of the folder's groups (its image switched to a user of its
# own): its user and never its group, as such a group is often one of the machine's own (100 is "users" on Debian) and
# naming it would let everyone in it change the folder. Which users is Hohenheim's to say (AccessRepairs).
# Mode reach (since 85) walks and changes nothing: it asks the kernel, as each program of <users> (here
# <uid>:<gid>:<group>,<group>;...) with no capability, whether it may read, write and enter the folder, its top folders
# and the folders directly in them, on every drive and through the join ("join"), at most <most entries> a place; a top
# folder of a group none of the folder's is left out, as the walk leaves it, and so is one changed from <since> on. It
# prints @@refused <program's place in the list> <key> denied|readonly <hex top folder or -> <hex path or ->, one per
# top folder and place, then @@asked <folders> and @@done.
access_walk() {
    perl - "$@" <<'ACCESSWALK'
use strict;
use warnings;
use Fcntl qw(O_RDONLY O_DIRECTORY O_NOFOLLOW O_NONBLOCK O_NOCTTY S_ISDIR S_ISREG S_ISLNK);
use Errno;
use POSIX ();
my ($mode, $joined, $own, $groups, $top, $cursor, $most, $seconds, $since, $view, $users, $leaving, @roots) = @ARGV;
my $repair = $mode eq 'repair' || $mode eq 'repair-close';
my $closing = $mode eq 'preview-close' || $mode eq 'repair-close';
my %in = map { $_ => 1 } split /,/, $groups;
my @every = sort { $a <=> $b } keys %in;
my @users = $mode eq 'reach' ? () : split /,/, $users;
my @leaving = split /,/, $leaving;
# Whether an entry names anyone beside its own group, so its ACL is read and set.
my $many = @every > 1 || @users || @leaving;
my $deadline = time + $seconds;
my %n = map { $_ => 0 } qw(walked entries groups modes acls named world closed links other elsewhere);
my (@samples, @batch, %tops, %foreign, %top_gid, %linked);
my ($last, $rootkey, $stopped, $failing, $batch_from) = ('', '', 0, 0, '');
my @seen_top = length $top ? lstat("$view/$top") : ();
my $found_top = !length $top || (@seen_top && S_ISDIR($seen_top[2]));
my @resume = length $cursor ? split(m{/}, pack('H*', $cursor)) : ();

sub hex_of { return unpack('H*', $_[0]); }

sub report {
    print "\@\@$_ $n{$_}\n" for sort keys %n;
    print "\@\@drives ", scalar(@roots), "\n";
    print "\@\@top ", hex_of($_), " $tops{$_}\n" for sort keys %tops;
    print "\@\@every ", join(',', @every), "\n";
    print "\@\@foreign ", hex_of($_), " $foreign{$_}\n" for sort keys %foreign;
    print "\@\@sample $_\n" for @samples;
    print "\@\@absent\n" unless $found_top;
    print $stopped ? "\@\@next " . hex_of($last) . "\n" : "\@\@done\n";
}

sub fail {
    my ($words) = @_;
    if (!$failing) {
        $failing = 1;
        flush();
    }
    $stopped = 1;
    report();
    print STDERR "hohenheim-helper: refused: $words; the walk stopped there\n";
    exit 77;
}

sub sample {
    my ($path, $og, $ng, $om, $nm, $acl) = @_;
    push @samples, join(' ', $og, $ng, sprintf('%o', $om), sprintf('%o', $nm), $acl ? 'acl' : '-', hex_of($path))
        if @samples < 10;
}

sub over {
    $stopped = 1 if $n{walked} >= $most || time >= $deadline;
    return $stopped;
}

sub flush {
    return unless @batch;
    # A batch whose access cannot be read or set leaves the walk where it was before the batch's first entry.
    my $from = $batch_from;
    my @paths = map { "/proc/$$/fd/" . fileno($_->{fh}) } @batch;
    my (%lines, $file);
    open(my $out, '-|', 'getfacl', '-n', '-p', '--', @paths)
        or do { $last = $from; fail("getfacl could not be started: $!"); };
    while (my $line = <$out>) {
        chomp $line;
        if ($line =~ m{^# file: (.*)$}) { $file = $1; next; }
        $line =~ s/\s*#.*$//;
        $lines{$file}{$line} = 1 if defined $file && length $line;
    }
    close($out) or do { $last = $from; fail('the access of the entries walked could not be read'); };
    my %wanted;
    for my $i (0 .. $#batch) {
        my $e = $batch[$i];
        my $has = $lines{$paths[$i]} || {};
        my ($gid, $p) = ($e->{gid}, $e->{perms});
        my (@want, @spec);
        if ($e->{dir}) {
            my ($others) = map { substr($_, 15) } grep { /^default:other::/ } keys %$has;
            $others = join('', map { $e->{want} & $_->[0] ? $_->[1] : '-' } [4, 'r'], [2, 'w'], [1, 'x'])
                unless defined $others;
            (my $kept = $others) =~ tr/w/-/;
            push @want, "default:group:$gid:rwx", 'default:mask::rwx', "default:other::$kept";
            push @spec, "d:g:$gid:rwx", "d:o::$kept";
        }
        my @named = $many ? grep { $_ != $gid } @every : ();
        if ($many) {
            # The mask is set, never recalculated: an entry may carry a named entry for its own group from a default
            # (rwx), which would otherwise widen the mask to rwx and give a file the execute bit (live, 2026-12-16).
            push @want, "group::$p", "mask::$p", (map { "group:$_:$p" } @named), map { "user:$_:$p" } @users;
            push @spec, "g::$p", "m::$p", (map { "g:$_:$p" } @named), map { "u:$_:$p" } @users;
            if ($e->{dir}) {
                push @want, (map { "default:group:$_:rwx" } @named), map { "default:user:$_:rwx" } @users;
                push @spec, (map { "d:g:$_:rwx" } @named), map { "d:u:$_:rwx" } @users;
            }
        }
        my %named_users = map { /^(?:default:)?user:([0-9]+):/ ? ($1 => 1) : () } @leaving ? keys %$has : ();
        my @gone = grep { $named_users{$_} } @leaving;
        my $need = @gone + grep { !$has->{$_} } @want;
        my $unnamed = (grep { !$has->{"group:$_:$p"} } @named) + grep { !$has->{"user:$_:$p"} } @users;
        if ($need) {
            $n{acls}++ if $e->{dir} && grep { !$has->{$_} } @want[0 .. 2];
            $n{named}++ if $unnamed;
            push @{ $wanted{ join(',', @spec) . ' ' . join(',', map { $e->{dir} ? ("u:$_", "d:u:$_") : "u:$_" } @gone) } },
                $paths[$i];
        }
        if ($e->{changed} || $need) {
            $n{entries}++;
            sample($e->{path}, $e->{og}, $gid, $e->{om}, $e->{want}, $need);
        }
    }
    if ($repair) {
        for my $spec (sort keys %wanted) {
            my ($set, $off) = split / /, $spec, -1;
            system('setfacl', (length $off ? ('-x', $off) : ()), '-m', $set, '--', @{ $wanted{$spec} }) == 0
                or do { $last = $from; fail('the access of the entries walked could not be set'); };
        }
        # Others lose write only now, once the entry names every group that may change it.
        for my $e (@batch) {
            next if $e->{want} == $e->{open};
            chmod($e->{want}, $e->{fh}) or do { $last = $from; fail("the mode of '$e->{path}' could not be set: $!"); };
        }
    }
    @batch = ();
}

# Takes an entry into the batch, which reads and sets its ACL and then takes others' write away (flush).
sub batched {
    my ($entry) = @_;
    $batch_from = $last unless @batch;
    push @batch, $entry;
    flush() if @batch >= 200;
}

sub fix_dir {
    my ($fh, $st, $gid, $path) = @_;
    my $mode = $st->[2] & 07777;
    my $group = $mode | 02070;
    my $close = $closing && ($mode & 0002);
    my $want = $close ? $group & ~0002 : $group;
    my ($ch_g, $ch_m) = ($st->[5] != $gid, $mode != $want);
    $n{world}++ if ($mode & 0002) && !$close;
    if ($repair && $ch_g) { chown(-1, $gid, $fh) or fail("the group of '$path' could not be set: $!"); }
    if ($repair && $mode != $group) { chmod($group, $fh) or fail("the mode of '$path' could not be set: $!"); }
    $n{groups}++ if $ch_g;
    $n{modes}++ if $group != $mode;
    $n{closed}++ if $close;
    batched({ fh => $fh, dir => 1, gid => $gid, path => $path, og => $st->[5], om => $mode, open => $group,
        want => $want, changed => $ch_g || $ch_m, perms => 'rwx' });
}

sub fix_file {
    my ($name, $st, $gid, $path) = @_;
    # A file of several names is judged at its first name this call walks, never counted again at another.
    return if $st->[3] > 1 && $linked{"$st->[0]:$st->[1]"}++;
    my $mode = $st->[2] & 07777;
    if ($mode & 06000) {
        $n{world}++ if $mode & 0002;
        $n{other}++;
        return;
    }
    my $ch_g = $st->[3] > 1 ? !$in{ $st->[5] } : $st->[5] != $gid;
    my $to = $ch_g ? $gid : $st->[5];
    my $group = $mode | 0060;
    # Its group after the walk is always one of the folder's, which (of a folder of several) the entry names all of.
    my $close = $closing && ($mode & 0002);
    my $want = $close ? $group & ~0002 : $group;
    my $ch_m = $mode != $want;
    $n{world}++ if ($mode & 0002) && !$close;
    return unless $ch_g || $ch_m || $many;
    my $fh;
    if ($repair || $many) {
        if (!sysopen($fh, $name, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_NOCTTY)) {
            return if $!{ENOENT} || $!{ELOOP};
            fail("'$path' could not be opened: $!");
        }
        my @fs = stat($fh);
        # Changed since it was looked at (another name, another group or mode): the next walk judges it again.
        return unless @fs && $fs[0] == $st->[0] && $fs[1] == $st->[1] && S_ISREG($fs[2])
            && $fs[2] == $st->[2] && $fs[5] == $st->[5];
    }
    my $now = $many ? $group : $want;
    if ($repair) {
        if ($ch_g) { chown(-1, $to, $fh) or fail("the group of '$path' could not be set: $!"); }
        if ($mode != $now) { chmod($now, $fh) or fail("the mode of '$path' could not be set: $!"); }
    }
    $n{groups}++ if $ch_g;
    $n{modes}++ if $group != $mode;
    $n{closed}++ if $close;
    if ($many) {
        batched({ fh => $fh, dir => 0, gid => $to, path => $path, og => $st->[5], om => $mode, open => $now,
            want => $want, changed => $ch_g || $ch_m, perms => ($want & 0010) ? 'rwx' : 'rw-' });
        return;
    }
    $n{entries}++;
    sample($path, $st->[5], $to, $mode, $want, 0);
}

# Whether the entry stat gave was last changed before the since asked for: walked, not judged.
sub unchanged {
    my ($st) = @_;
    return length $since && $st->[10] < $since;
}

# The entry $name of the directory $pfh (the working directory), $resume defined once it was handled before.
sub entry {
    my ($pfh, $name, $path, $gid, $resume, $dev, $depth) = @_;
    my @st = lstat($name);
    if (!@st) {
        return if $!{ENOENT};
        fail("'$path' could not be read: $!");
    }
    # The entry counts as walked, and the walk goes on after it, only once its own work is done: a failure there
    # leaves the cursor before it, so the next call does it again.
    my $key = "$rootkey/$path";
    if (!defined $resume) {
        return if over();
        if (S_ISLNK($st[2])) { $n{links}++; }
        elsif (S_ISREG($st[2])) { fix_file($name, \@st, $gid, $path) unless unchanged(\@st); }
        elsif (!S_ISDIR($st[2])) { $n{other}++; }
        elsif ($st[0] != $dev) { $n{elsewhere}++; }
        if (!S_ISDIR($st[2]) || $st[0] != $dev) {
            $n{walked}++;
            $last = $key;
            return;
        }
    }
    return if !S_ISDIR($st[2]) || $st[0] != $dev;
    my $fh;
    if (!sysopen($fh, $name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW)) {
        return if $!{ENOENT} || $!{ELOOP} || $!{ENOTDIR};
        fail("'$path' could not be opened: $!");
    }
    my @fs = stat($fh);
    return unless @fs && $fs[0] == $st[0] && $fs[1] == $st[1];
    if (!defined $resume) {
        fix_dir($fh, \@fs, $gid, $path) unless unchanged(\@fs);
        $n{walked}++;
        $last = $key;
    }
    chdir($fh) or fail("'$path' could not be entered: $!");
    children($path, $gid, $resume, $dev, $depth + 1);
    chdir($pfh) or fail("the folder holding '$path' could not be entered again: $!");
}

# Every entry of the working directory, sorted, from where $resume says on.
sub children {
    my ($path, $gid, $resume, $dev, $depth) = @_;
    opendir(my $dh, '.') or fail("'$path' could not be listed: $!");
    my @names = sort grep { $_ ne '.' && $_ ne '..' } readdir $dh;
    closedir $dh;
    sysopen(my $here, '.', O_RDONLY | O_DIRECTORY) or fail("'$path' could not be held: $!");
    my $from = $resume && @$resume ? $resume->[0] : undef;
    for my $name (@names) {
        last if $stopped;
        my $sub;
        if (defined $from) {
            next if $name lt $from;
            $sub = [ @{$resume}[1 .. $#$resume] ] if $name eq $from;
        }
        my $g = $gid;
        if ($depth == 0) {
            next if length $top && $name ne $top;
            if ($joined) {
                my @st = lstat($name);
                next unless @st;
                if (S_ISDIR($st[2])) {
                    if (exists $top_gid{$name}) { $g = $top_gid{$name}; }
                    elsif (exists $foreign{$name}) { next; }
                    elsif ($in{ $st[5] }) { $g = $tops{$name} = $top_gid{$name} = $st[5]; }
                    else { $foreign{$name} = $st[5]; next; }
                }
            }
        }
        entry($here, $name, length $path ? "$path/$name" : $name, $g, $sub, $dev, $depth);
    }
}

# The place $path, entered part by part from / without following a link; undef where it is not there.
sub open_root {
    my ($path) = @_;
    sysopen(my $fh, '/', O_RDONLY | O_DIRECTORY) or fail("/ could not be opened: $!");
    chdir($fh) or fail("/ could not be entered: $!");
    for my $part (grep { length } split m{/}, $path) {
        my $next;
        if (!sysopen($next, $part, O_RDONLY | O_DIRECTORY | O_NOFOLLOW)) {
            return undef if $!{ENOENT};
            fail("'$path' could not be entered at '$part': $!");
        }
        chdir($next) or fail("'$path' could not be entered at '$part': $!");
        $fh = $next;
    }
    return $fh;
}

if (!$found_top) {
    report();
    exit 0;
}
if ($joined) {
    opendir(my $vh, $view) or fail("'$view' could not be listed: $!");
    for my $name (sort grep { $_ ne '.' && $_ ne '..' } readdir $vh) {
        next if length $top && $name ne $top;
        my @st = lstat("$view/$name");
        next unless @st && S_ISDIR($st[2]);
        if ($in{ $st[5] }) { $tops{$name} = $top_gid{$name} = $st[5]; } else { $foreign{$name} = $st[5]; }
    }
    closedir $vh;
}
my @places = sort { $a->[0] cmp $b->[0] } map { [ split /=/, $_, 2 ] } @roots;

# The folders a program is asked about in the working directory: itself, its top folders and those directly in them,
# each as [top folder, path]; none that changed from $since on, which the next keeping puts right first.
sub asked_of {
    my ($home) = @_;
    my @asked = (['', '.']);
    my $folders = sub {
        opendir(my $dh, '.') or fail("a folder could not be listed: $!");
        my @names = sort grep { $_ ne '.' && $_ ne '..' } readdir $dh;
        closedir $dh;
        return grep { my @st = lstat($_); @st && S_ISDIR($st[2]) && !(length $since && $st[10] >= $since) } @names;
    };
    my @tops = grep { !exists $foreign{$_} } $folders->();
    push @asked, map { [$_, $_] } @tops;
    for my $name (@tops) {
        last if @asked >= $most;
        sysopen(my $in, $name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW) or next;
        chdir($in) or fail("'$name' could not be entered: $!");
        push @asked, map { [$name, "$name/$_"] } $folders->();
        chdir($home) or fail("the folder holding '$name' could not be entered again: $!");
    }
    splice(@asked, $most) if @asked > $most;
    return @asked;
}

if ($mode eq 'reach') {
    $| = 1;
    my @programs = map { [ split /:/, $_, -1 ] } split /;/, $users;
    my $asked = 0;
    for my $place (@places, $joined ? ['join', $view] : ()) {
        my ($key, $path) = @$place;
        my $home = open_root($path) or fail("the folder is not on the drive $key");
        my @asked = asked_of($home);
        $asked += @asked;
        for my $i (0 .. $#programs) {
            my ($uid, $gid, $also) = @{ $programs[$i] };
            defined(my $pid = fork) or fail("no process could be started: $!");
            if (!$pid) {
                # The groups first, while root may still set them; with every user id another's, no capability is left.
                $( = $gid;
                $) = join(' ', $gid, $gid, split(/,/, $also));
                POSIX::_exit(3) unless POSIX::setuid($uid) && $< == $uid && $> == $uid && (split / /, $()[0] == $gid;
                my %said;
                for my $folder (@asked) {
                    my ($top_of, $at) = @$folder;
                    next if $said{$top_of};
                    next if POSIX::access($at, &POSIX::R_OK | &POSIX::W_OK | &POSIX::X_OK) || $!{ENOENT};
                    $said{$top_of} = 1;
                    print "\@\@refused $i $key ", $!{EROFS} ? 'readonly' : 'denied', ' ', length $top_of ? hex_of($top_of)
                        : '-', ' ', $at eq '.' ? '-' : hex_of($at), "\n";
                }
                POSIX::_exit(0);
            }
            waitpid($pid, 0);
            fail("the kernel could not be asked as user $uid") if $?;
        }
    }
    print "\@\@asked $asked\n\@\@done\n";
    exit 0;
}
my $first = @resume ? shift @resume : undef;
for my $root (@places) {
    last if $stopped;
    my ($key, $path) = @$root;
    my $resume;
    if (defined $first) {
        next if $key lt $first;
        $resume = [@resume] if $key eq $first;
    }
    $rootkey = $key;
    my $rfh = open_root($path);
    # Every place walked holds the folder (each drive of a pool got it when the pool was made): one that does not, a
    # drive gone while the walk ran, ends it in words, never as done.
    $rfh or fail("the folder is not on the drive $key");
    my @st = stat($rfh);
    if (!defined $resume) {
        last if over();
        fix_dir($rfh, \@st, $own, '') unless unchanged(\@st);
        $n{walked}++;
        $last = $key;
    }
    children('', $own, $resume, $st[0], 0);
}
flush();
report();
ACCESSWALK
}

# Sets joined and places, the places access_walk goes through, for the shared folder asked for as $1, at $2 and $3 below
# its area: each mounted drive of a pool, never its join, or the folder itself.
access_places() {
    local pool branches part parts point uuid
    joined=0
    places=()
    if on_join; then
        joined=1
        pool="${VOLUME_ROOT#"$POOL_MOUNTS"/}"
        pool_name "$pool"
        branches="$(getfattr --only-values -n user.mergerfs.branches -- "$VOLUME_ROOT/.mergerfs" 2>/dev/null)" \
            || refuse "the drives of pool $pool cannot be read, so nothing was done"
        IFS=: read -r -a parts <<< "$branches"
        for part in "${parts[@]}"; do
            point="${part%%=*}"
            case "$point" in
                "$POOL_MOUNTS/.$pool/"*) ;;
                *) refuse "'$point' is no drive of pool $pool" ;;
            esac
            uuid="${point#"$POOL_MOUNTS/.$pool/"}"
            join_uuid "$uuid"
            mountpoint -q -- "$point" || refuse "the drive $uuid of pool $pool is not mounted, so nothing was done"
            places+=("$uuid=$point/$3")
        done
    else
        places=("-=$2")
    fi
}

# Reads the shared folder asked for as $1: rel (below its area), folder, and its groups (files_groups).
access_folder() {
    volume "$1"
    rel="$BELOW"
    case "$rel" in
        shared/*) ;;
        *) refuse "'$1' is not a shared folder" ;;
    esac
    folder="$VOLUME_ROOT/$rel"
    enter "$VOLUME_ROOT" "$rel"
    cd / || refuse "cannot leave '$1'"
    command -v perl >/dev/null 2>&1 || refuse "perl is missing, so no folder can be read; nothing was changed"
}

# Lets the machine's root map group $1 straight into an unprivileged guest: "root:<group>:1" in $SUBGID, only where
# root delegates a range there (Incus). Written by shadow's own usermod, which takes shadow's lock on the file and adds
# nothing a second time (shadow 4.20 on Daystrom, 2026-12-06: a second add of a held range leaves the file as it was).
subgid_add() {
    [ -f "$SUBGID" ] && [ ! -L "$SUBGID" ] && grep -q '^root:' "$SUBGID" || return 0
    command -v usermod >/dev/null 2>&1 || refuse "usermod is missing (package passwd); nothing was changed"
    usermod ${SHADOW_PREFIX:+--prefix "$SHADOW_PREFIX"} --add-subgids "$1-$1" root \
        || refuse "group $1 could not be added to root's subordinate groups in $SUBGID"
}

# The pattern of a line of $SUBGID mapping group $1 to root alone, "root:<group>:1": the number exact as written
# (never root:80010:1 for 8001, never root:08001:1), trailing blanks or a carriage return allowed.
subgid_line() {
    SUBGID_LINE="^root:$1:1[[:blank:]"$'\r'"]*\$"
}

# Prints, one per line, each group of the shared window $SUBGID maps to root alone; nothing where it is no plain file.
subgid_window() {
    local entry="" number plain="^root:([1-9][0-9]{0,4}):1[[:blank:]"$'\r'"]*\$"
    [ -f "$SUBGID" ] && [ ! -L "$SUBGID" ] || return 0
    while IFS= read -r entry || [ -n "$entry" ]; do
        if [[ "$entry" =~ $plain ]]; then
            number="${BASH_REMATCH[1]}"
            if [ "$number" -ge "$SHARED_GROUP_FIRST" ] && [ "$number" -le "$SHARED_GROUP_LAST" ]; then
                printf '%s\n' "$number"
            fi
        fi
        entry=""
    done < "$SUBGID"
}

# Takes every "root:<group $1>:1" line (subgid_line) out of $SUBGID, every other line kept as it is, under shadow's own
# lock on the file: <file>.lock made by a hard link of <file>.<pid> naming this process, as shadow's commonio takes it,
# so a usermod waits for it and this waits for a usermod. shadow's usermod cannot do it: it refuses to take a range
# from root while root runs any process ("user root is currently used by process 1", daystrom 2026-12-08), which is
# always. A lock a live process holds is waited for five seconds, then refused with nothing changed. One whose process
# no longer runs is taken over as shadow's own tools take it over (its pid read, kill -0 failing, the file unlinked
# while it still names that pid, ours linked, then checked to be ours by inode): measured on daystrom 2026-12-08,
# shadow 4.20 in a copied prefix, a usermod waits on "<file>.lock" holding a live pid and then refuses ("lock
# .../subgid.lock already used by PID n"), and takes over one holding a dead pid. Two helpers never race for it, as
# every caller holds the ledger's lock (shared_ledger). Once held, what earlier runs left of this protocol goes:
# <file>.<pid> of a process that no longer runs, and a new file of this helper's (<file>.hohenheim-XXXXXX) older than
# a minute; nothing else. Our lock goes on every exit (subgid_unlock, a trap). The new file is written beside it and
# only renamed over it once it holds exactly the old lines but the dropped ones, with the old file's mode, owner and
# security context. A missing file maps nothing; a symlink or anything else that is no plain file, and a read that
# fails, refuse with nothing changed, so the caller keeps its ledger line. Every step is checked by hand: a caller may
# run it where errexit is off (subgid_heal).
subgid_drop() {
    local lock="$SUBGID.lock" tries=0 taken=0 holder="" inode="" found=0 lines=0 dropped=0 kept=0 context=""
    [ -e "$SUBGID" ] || [ -L "$SUBGID" ] || return 0
    [ -f "$SUBGID" ] && [ ! -L "$SUBGID" ] \
        || refuse "'$SUBGID' is not a plain file; group $1 is still mapped and nothing was changed"
    subgid_line "$1"
    grep -qE -- "$SUBGID_LINE" "$SUBGID" || found=$?
    [ "$found" -le 1 ] || refuse "'$SUBGID' could not be read; group $1 is still mapped and nothing was changed"
    [ "$found" -eq 0 ] || return 0
    SUBGID_OWN="$SUBGID.$$"
    trap subgid_unlock EXIT
    trap 'exit 129' HUP
    trap 'exit 130' INT
    trap 'exit 143' TERM
    printf '%s' "$$" > "$SUBGID_OWN" || refuse "'$SUBGID' could not be locked; group $1 is still mapped"
    until ln -- "$SUBGID_OWN" "$lock" 2>/dev/null; do
        inode="$(stat -c %i -- "$lock" 2>/dev/null || true)"
        holder="$(cat -- "$lock" 2>/dev/null || true)"
        if [[ "$holder" =~ ^[1-9][0-9]{0,9}$ ]] && ! kill -0 "$holder" 2>/dev/null; then
            # Left by a process that no longer runs: unlinked only while it is still that file naming that process.
            taken=$((taken + 1))
            [ "$taken" -le 3 ] || refuse "'$lock' keeps being left by processes that no longer run; group $1 is still mapped"
            if [ -n "$inode" ] && [ "$(stat -c %i -- "$lock" 2>/dev/null || true)" = "$inode" ] \
                    && [ "$(cat -- "$lock" 2>/dev/null || true)" = "$holder" ]; then
                rm -f -- "$lock" || refuse "'$lock' of process $holder, which no longer runs, could not be taken over; group $1 is still mapped"
            fi
            continue
        fi
        tries=$((tries + 1))
        [ "$tries" -lt 50 ] || refuse "'$SUBGID' is locked by process ${holder:-unknown}; group $1 is still mapped"
        sleep 0.1
    done
    [ "$SUBGID_OWN" -ef "$lock" ] || refuse "'$lock' is not this helper's after it was taken; group $1 is still mapped"
    subgid_leftovers
    lines="$(grep -c '' -- "$SUBGID")" || [ $? -eq 1 ] || refuse "'$SUBGID' could not be read; it is as it was"
    dropped="$(grep -cE -- "$SUBGID_LINE" "$SUBGID")" || [ $? -eq 1 ] || refuse "'$SUBGID' could not be read; it is as it was"
    SUBGID_FRESH="$(mktemp -- "$SUBGID.hohenheim-XXXXXX")" || refuse "'$SUBGID' cannot be rewritten; it is as it was"
    grep -vE -- "$SUBGID_LINE" "$SUBGID" > "$SUBGID_FRESH" || [ $? -eq 1 ] \
        || refuse "'$SUBGID' could not be read; it is as it was"
    kept="$(grep -c '' -- "$SUBGID_FRESH")" || [ $? -eq 1 ] || refuse "'$SUBGID' could not be rewritten; it is as it was"
    if [ "$kept" -ne $((lines - dropped)) ] || grep -qE -- "$SUBGID_LINE" "$SUBGID_FRESH" \
            || { [ "$kept" -gt 0 ] && ! grep -vE -- "$SUBGID_LINE" "$SUBGID" | cmp -s -- - "$SUBGID_FRESH"; }; then
        refuse "the new '$SUBGID' would not hold exactly its other lines; it is as it was"
    fi
    chmod --reference="$SUBGID" -- "$SUBGID_FRESH" && chown --reference="$SUBGID" -- "$SUBGID_FRESH" \
        || refuse "the new '$SUBGID' could not take its mode and owner; it is as it was"
    context="$(stat -c %C -- "$SUBGID" 2>/dev/null)" || context=""
    if [ -n "$context" ] && [ "$context" != "?" ]; then
        chcon --reference="$SUBGID" -- "$SUBGID_FRESH" \
            || refuse "the new '$SUBGID' could not take its security context; it is as it was"
    fi
    [ "$(stat -c '%a %u %g' -- "$SUBGID_FRESH")" = "$(stat -c '%a %u %g' -- "$SUBGID")" ] \
        || refuse "the new '$SUBGID' does not have its mode and owner; it is as it was"
    sync -- "$SUBGID_FRESH" && mv -f -- "$SUBGID_FRESH" "$SUBGID" \
        || refuse "'$SUBGID' could not be rewritten; it is as it was"
    SUBGID_FRESH=""
    subgid_unlock
    trap - EXIT HUP INT TERM
}

# Removes, while this helper holds shadow's lock on $SUBGID (subgid_drop), what earlier runs left of that protocol
# beside it: <file>.<pid> of a process that no longer runs, and <file>.hohenheim-XXXXXX (its mktemp's) older
# than a minute. Nothing else, and never the lock or this process's own file.
subgid_leftovers() {
    local path rest base="${SUBGID##*/}"
    while IFS= read -r path; do
        [ -n "$path" ] && [ "$path" != "$SUBGID_OWN" ] || continue
        rest="${path##*/}"
        rest="${rest#"$base".}"
        if [[ "$rest" =~ ^[1-9][0-9]{0,9}$ ]]; then
            kill -0 "$rest" 2>/dev/null || rm -f -- "$path" || true
        elif [[ "$rest" =~ ^hohenheim-[A-Za-z0-9]{6}$ ]] && [ -n "$(find "$path" -maxdepth 0 -mmin +1 2>/dev/null || true)" ]; then
            rm -f -- "$path" || true
        fi
    done <<< "$(find "${SUBGID%/*}" -mindepth 1 -maxdepth 1 -type f -name "$base.*" 2>/dev/null || true)"
}

# Drops, under the ledger's lock, every mapping of the shared window $SUBGID holds that no folder holds: neither a
# ledger line nor a folder on disk carrying its group (an older helper's release dropped the line and kept this), nor
# one of the groups $1 names (" <group> ..."), which the caller is about to hand out. Sets UNHEALED to the groups whose
# mapping stays (" <group> ..."), never handed out; once one drop is refused the rest are not tried.
subgid_heal() {
    local held="$1" number healed=" " blocked=""
    UNHEALED=" "
    while read -r number; do
        [ -n "$number" ] || continue
        case "$held$healed$UNHEALED" in *" $number "*) continue ;; esac
        if [ -z "$blocked" ] && ( subgid_drop "$number" ) >/dev/null 2>&1; then
            healed+="$number "
        else
            blocked=yes
            UNHEALED+="$number "
        fi
    done <<< "$(subgid_window)"
}

# Removes what subgid_drop left of its work: its new file when it was not renamed, its file naming this process, and
# shadow's lock only while that is still the same file as ours, so a lock another process holds is never removed.
subgid_unlock() {
    [ -z "${SUBGID_FRESH:-}" ] || rm -f -- "$SUBGID_FRESH"
    if [ -n "${SUBGID_OWN:-}" ]; then
        if [ "$SUBGID_OWN" -ef "$SUBGID.lock" ]; then
            rm -f -- "$SUBGID.lock"
        fi
        rm -f -- "$SUBGID_OWN"
        SUBGID_OWN=""
    fi
}

# Refuses a pool name that is not Hohenheim's own: a lowercase letter, then up to 15 lowercase letters or digits.
pool_name() {
    local plain='^[a-z][a-z0-9]{0,15}$'
    [[ "$1" =~ $plain ]] || refuse "'$1' is not a pool name"
}

# Refuses a part number outside 1..128.
pool_number() {
    local plain='^[1-9][0-9]{0,2}$'
    if ! [[ "$1" =~ $plain ]] || [ "$1" -gt 128 ]; then
        refuse "'$1' is not a part number"
    fi
}

# Sets DISK and DISK_NAME to the one whole disk with serial $1, its serial read back, refusing a disk root did not
# allow a pool at install nor an operator since (POOL_ADMITTED). With a second argument "absent-ok", a serial no disk
# has sets both empty instead; with "any" the allowance is not asked (a read that touches nothing, an admission).
pool_disk() {
    local serial="$1" plain='^[A-Za-z0-9._-]{1,128}$' allowed="" n s c link
    [[ "$serial" =~ $plain ]] || refuse "'$serial' is not a plain serial"
    DISK=""
    DISK_NAME=""
    n="$(lsblk -dnr -o NAME,SERIAL,TYPE | awk -v s="$serial" '$2 == s && $3 == "disk" { k++; d = $1 } END { if (k == 1) print d }')"
    if [ -z "$n" ] && [ "${2:-}" = absent-ok ]; then
        return 0
    fi
    if [ -z "$n" ] || [ "$(lsblk -dnr -o SERIAL "/dev/$n")" != "$serial" ]; then
        refuse "not exactly one whole disk has serial $serial"
    fi
    for s in ${POOL_DRIVES[@]+"${POOL_DRIVES[@]}"}; do
        [ "$s" != "$serial" ] || allowed=yes
    done
    if [ -f "$POOL_ADMITTED" ] && grep -qxF -- "$serial" "$POOL_ADMITTED"; then
        allowed=yes
    fi
    for c in ${POOL_CONTROLLERS[@]+"${POOL_CONTROLLERS[@]}"}; do
        while read -r link; do
            case "$link" in
                ''|*-part*) continue ;;
            esac
            if [ "$(readlink -f "$link")" = "/dev/$n" ]; then
                allowed=yes
            fi
        done <<< "$(set +f; for l in /dev/disk/by-path/pci-"$c"-*; do if [ -L "$l" ]; then printf '%s\n' "$l"; fi; done)"
    done
    [ "$allowed" = yes ] || [ "${2:-}" = any ] \
        || refuse "the disk with serial $serial was not allowed a pool at install (--pool-drive) nor since"
    DISK="/dev/$n"
    DISK_NAME="$n"
}

# Prints "<number> <label> <start> <size>" for every partition of DISK_NAME, sectors of 512 bytes, by number.
pool_layout() {
    (set +f; for p in /sys/block/"$DISK_NAME"/*/partition; do
        if [ -f "$p" ]; then
            d="${p%/partition}"
            l="$(lsblk -dnr -o PARTLABEL "/dev/${d##*/}")"
            printf '%s %s %s %s\n' "$(cat "$p")" "${l:--}" "$(cat "$d/start")" "$(cat "$d/size")"
        fi
    done) | sort -n
}

# Prints the kernel name of partition $1 of DISK_NAME, nothing when it has none.
pool_partition_name() {
    (set +f; for p in /sys/block/"$DISK_NAME"/*/partition; do
        if [ -f "$p" ] && [ "$(cat "$p")" = "$1" ]; then
            d="${p%/partition}"
            printf '%s\n' "${d##*/}"
        fi
    done)
}

# Whether anything holds block device $1 open as its base: an array, a volume, a mapping.
pool_held() {
    local name
    name="$(basename "$(readlink -f "$1")")"
    [ -n "$(set +f; ls -A "/sys/class/block/$name/holders" 2>/dev/null)" ]
}

# Refuses an array UUID that is not mdadm's spelling: four groups of eight lowercase hex digits.
pool_uuid() {
    local plain='^[0-9a-f]{8}(:[0-9a-f]{8}){3}$'
    [[ "$1" =~ $plain ]] || refuse "'$1' is not an array UUID"
}

# Sets SPEC_PART and SPEC_UUID from <part>:<uuid> $1, refusing anything else; a global, as below() sets BELOW.
pool_spec() {
    SPEC_PART="${1%%:*}"
    SPEC_UUID="${1#*:}"
    pool_number "$SPEC_PART"
    pool_uuid "$SPEC_UUID"
}

# Prints the UUID of the array whose superblock block device $1 carries, nothing when it carries none.
pool_superblock() {
    mdadm --examine --export "$1" 2>/dev/null | sed -n 's/^MD_UUID=//p' || true
}

# Whether block device $1 carries the superblock of the array with UUID $2: the pool's records name each of its
# arrays by the UUID they gave it, so a cloned or foreign disk with an array of the same name is never taken for ours.
pool_member_of() {
    [ "$(pool_superblock "$1")" = "$2" ]
}

# Takes pool $1's lock for the rest of this arm: one writing arm at a time per pool on this machine, whoever called
# it, released by the kernel when the arm ends or dies (a lease that ran out in Hohenheim never lets a second one in).
pool_lock() {
    exec 9>"/run/hohenheim-pool-$1.lock" || refuse "the lock of pool $1 cannot be opened"
    flock -n 9 || refuse "another pool arm works on pool $1 now"
    # Every LVM command of the arm inherits the lock's descriptor and would complain of it on each call.
    export LVM_SUPPRESS_FD_WARNINGS=1
}

# Lets array $1 (a kernel name) go of a stripe a mend's write held still: the write's trap does it, and so does any
# arm that holds the pool's lock afterwards, since only that write suspends and only under the lock; a write killed
# before its trap ran (SIGKILL, the kernel's out-of-memory killer) would otherwise hold that stripe's writers forever.
pool_resume() {
    local sys="/sys/block/$1/md"
    if [ "$(cat "$sys/suspend_hi" 2>/dev/null || echo 0)" != 0 ]; then
        echo 9223372036854775807 > "$sys/suspend_lo"
        echo 0 > "$sys/suspend_hi"
        echo 0 > "$sys/suspend_lo"
    fi
}

# Prints how many bytes of its device the Btrfs filesystem mounted at $1 uses: the device's size less its slack.
pool_fs_size() {
    btrfs device usage -b "$1" | awk '/Device size:/ && size == "" { size = $3 } /Device slack:/ && slack == "" { slack = $3 }
        END { print size - slack }'
}

# Prints "<part> <device> <uuid>" for every array the kernel holds whose members' superblocks name it hoh-$1-p<part>,
# active or not, whatever /dev/md link the boot made for it: one the early boot assembled may carry no link of that
# name. Its UUID says whether it is the pool's own; a caller never acts on one by its name alone.
pool_arrays() {
    local md slave name k exported
    (set +f; for md in /sys/block/md*; do
        if [ ! -d "$md/md" ]; then continue; fi
        for slave in "$md"/slaves/*; do
            if [ ! -e "$slave" ]; then continue; fi
            exported="$(mdadm --examine --export "/dev/${slave##*/}" 2>/dev/null || true)"
            name="$(printf '%s\n' "$exported" | sed -n 's/^MD_NAME=//p')"
            name="${name##*:}"
            k="${name#"hoh-$1-p"}"
            if [ "$k" != "$name" ] && [[ "$k" =~ ^[1-9][0-9]{0,2}$ ]]; then
                printf '%s /dev/%s %s\n' "$k" "${md##*/}" "$(printf '%s\n' "$exported" | sed -n 's/^MD_UUID=//p')"
            fi
            break
        done
    done)
}

# Prints the device of pool $1's part $2 whose array has UUID $3 (pool_arrays), nothing when the kernel holds none.
# AIDEV-NOTE: awk reads every line and never exits early: an early exit would end pool_arrays by SIGPIPE, which
# pipefail and set -e turn into the helper's death.
pool_array() {
    pool_arrays "$1" | awk -v k="$2" -v u="$3" '$1 == k && $3 == u && !found { print $2; found = 1 }'
}

# Prints md's state of array device $1: clean, active, read-auto, inactive.
pool_array_state() {
    cat "/sys/block/${1##*/}/md/array_state" 2>/dev/null || true
}

# Whether partition $2 (a kernel name) is a member of array device $1 now, rebuilding, spare or faulty included.
pool_in_array() {
    [ -n "$2" ] && [ -e "/sys/block/${1##*/}/md/dev-$2" ]
}

# Whether block device $1 carries LVM's physical volume label, read from the device itself.
pool_is_pv() {
    [ "$(blkid -p -o value -s TYPE "$1" 2>/dev/null || true)" = LVM2_member ]
}

# Erases what lies on each partition of DISK_NAME named <part>:<uuid> in $2... that does not carry the superblock of
# pool $1's own array of that part and that nothing holds: what a disk carried before its claim, never what the pool
# built on it.
pool_wipe_foreign() {
    local spec k u p
    shift
    for spec in "$@"; do
        k="${spec%%:*}"
        u="${spec#*:}"
        p="$(pool_partition_name "$k")"
        [ -n "$p" ] || refuse "$DISK has no partition $k"
        if ! pool_member_of "/dev/$p" "$u" && ! pool_held "/dev/$p"; then
            wipefs --all --quiet "/dev/$p"
        fi
    done
}

# Prints "SLOT_<slot>=<node>" and "PAGE_<slot>=<base64>" for each in-sync member of array $1 (a kernel name): the 4 KiB
# at member offset $2 of its data, read past every cache. A member being rebuilt, faulty or missing prints nothing.
pool_pages() {
    local n="$1" off="$2"
    (set +f; for d in /sys/block/"$n"/md/dev-*; do
        if [ ! -d "$d" ]; then continue; fi
        slot="$(cat "$d/slot" 2>/dev/null || echo none)"
        case "$slot" in ''|*[!0-9]*) continue ;; esac
        case ",$(cat "$d/state" 2>/dev/null || true)," in *,in_sync,*) ;; *) continue ;; esac
        node="${d##*/dev-}"
        printf 'SLOT_%s=%s\n' "$slot" "$node"
        printf 'PAGE_%s=%s\n' "$slot" "$(dd if="/dev/$node" bs=4096 count=1 iflag=direct status=none \
            skip=$(( ($(cat "$d/offset") * 512 + off) / 4096 )) | base64 -w0)"
    done)
}

# Sets PART to the kernel name of partition $1 of DISK_NAME, refusing one that is missing or not labelled $2.
pool_partition() {
    PART="$(pool_partition_name "$1")"
    [ -n "$PART" ] || refuse "$DISK has no partition $1"
    [ "$(lsblk -dnr -o PARTLABEL "/dev/$PART")" = "$2" ] || refuse "partition $1 of $DISK is not $2"
}

# --- pools of drives as they are (pool-join) ---

# Refuses a filesystem UUID that is not the plain lowercase form Btrfs gives.
join_uuid() {
    local plain='^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    [[ "$1" =~ $plain ]] || refuse "'$1' is not a filesystem UUID"
}

# Sets UNIT to the name of the mount unit of the absolute path $1, as systemd-escape spells it for the paths of a pool
# (letters, digits, dots and dashes): a dash is \x2d, a slash a dash.
join_unit() {
    local path="${1#/}"
    path="${path//-/\\x2d}"
    UNIT="${path//\//-}.mount"
}

# Sets MEMBER to the block device of the Btrfs filesystem with UUID $1 and MEMBER_SERIAL to its disk's serial, refusing
# one that is not Btrfs, not a whole disk or its first partition, or on a disk root did not allow a pool at install;
# both are empty while no device holds it (a member away).
join_member() {
    local dev parent number
    MEMBER=""
    MEMBER_SERIAL=""
    [ -L "/dev/disk/by-uuid/$1" ] || return 0
    dev="$(readlink -f "/dev/disk/by-uuid/$1")"
    [ -b "$dev" ] || return 0
    [ "$(blkid -p -o value -s TYPE "$dev" 2>/dev/null || true)" = btrfs ] || refuse "$dev holds no Btrfs filesystem"
    parent="$(lsblk -dnr -o PKNAME "$dev")"
    if [ -z "$parent" ]; then
        MEMBER_SERIAL="$(lsblk -dnr -o SERIAL "$dev")"
    else
        number="$(cat "/sys/class/block/${dev##*/}/partition" 2>/dev/null || true)"
        [ "$number" = 1 ] || refuse "$dev is not the first partition of its disk"
        MEMBER_SERIAL="$(lsblk -dnr -o SERIAL "/dev/$parent")"
    fi
    pool_disk "$MEMBER_SERIAL"
    MEMBER="$dev"
}

# Makes $1 an empty directory, immutable, to mount on: nothing written there while nothing is mounted lands on the
# system disk (D1 E7). A mount point in use is left as it is; one that holds anything is refused.
join_point() {
    local point="$1"
    if mountpoint -q -- "$point" 2>/dev/null; then
        return 0
    fi
    [ -d "$point" ] || mkdir -p -- "$point" || refuse "$point cannot be made"
    [ -z "$(ls -A -- "$point" 2>/dev/null)" ] || refuse "$point is not empty, so nothing is mounted over it"
    chattr +i -- "$point" 2>/dev/null || refuse "$point cannot be made immutable"
}

# Sets JOIN_FILES to pool $1's unit files over the members with UUIDs $2..., in that order, each path followed by its
# text, and JOIN_UNIT: a mount unit per member, the join's mount unit requiring and ordered after every one of them (a
# member away fails it, so the pool stays closed, D1 E7), and the pool's target, wanting the join at boot; never
# local-fs.target, which held the boot for a member away. A member's device is waited for 15 s at most, so a member away
# does not hold the boot's end. A member leaving while the join is in use: udev runs this helper's lost arm for it at
# once (D1 E7: 0.007 s), so nothing new is written to the pool from then on, long before the next look closes it.
join_unit_files() {
    local pool="$1" uuid where branches="" requires="" rules=""
    shift
    JOIN_FILES=()
    for uuid in "$@"; do
        where="$POOL_MOUNTS/.$pool/$uuid"
        join_unit "/dev/disk/by-uuid/$uuid"
        JOIN_FILES+=("/etc/systemd/system/${UNIT%.mount}.device.d/hohenheim-pool.conf" "[Unit]
JobRunningTimeoutSec=15s
")
        join_unit "$where"
        JOIN_FILES+=("/etc/systemd/system/$UNIT" "[Unit]
Description=Hohenheim pool $pool, member $uuid

[Mount]
What=/dev/disk/by-uuid/$uuid
Where=$where
Type=btrfs
Options=noatime
TimeoutSec=$JOIN_MOUNT_TIMEOUT
")
        branches="${branches:+$branches:}$where"
        requires="${requires:+$requires }$UNIT"
        rules="${rules}ACTION==\"remove\", SUBSYSTEM==\"block\", ENV{ID_FS_UUID}==\"$uuid\", RUN+=\"$(readlink -f -- "$0") pool-join $pool lost $uuid\"
"
    done
    join_unit "$POOL_MOUNTS/$pool"
    JOIN_UNIT="$UNIT"
    JOIN_FILES+=("/etc/systemd/system/$JOIN_UNIT" "[Unit]
Description=Hohenheim pool $pool
Requires=$requires
After=$requires

[Mount]
What=$branches
Where=$POOL_MOUNTS/$pool
Type=fuse.mergerfs
Options=$JOIN_OPTIONS,fsname=hoh-$pool
TimeoutSec=$JOIN_MOUNT_TIMEOUT
")
    JOIN_FILES+=("/etc/systemd/system/hohenheim-pool-$pool.target" "[Unit]
Description=Hohenheim pool $pool
Wants=$JOIN_UNIT
After=$JOIN_UNIT

[Install]
WantedBy=multi-user.target
")
    JOIN_FILES+=("/etc/udev/rules.d/90-hohenheim-pool-$pool.rules" "$rules")
}

# Whether every unit file of pool $1 over the members $2... holds the text join_units writes; sets what
# join_unit_files sets.
join_units_current() {
    local at
    join_unit_files "$@"
    for ((at = 0; at < ${#JOIN_FILES[@]}; at += 2)); do
        [ -f "${JOIN_FILES[$at]}" ] && [ "$(cat -- "${JOIN_FILES[$at]}")" = "$(printf '%s' "${JOIN_FILES[$at + 1]}")" ] \
            || return 1
    done
}

# Writes pool $1's units over the members with UUIDs $2..., in that order (join_unit_files), and sets JOIN_UNIT; units
# that hold their text already are not written again, nor read again by systemd and udev. Touches no mount: a mounted
# unit keeps its mount, and takes its new limits from systemd's next reading.
join_units() {
    join_unit_files "$@"
    units_write "$1"
}

# Writes the unit files JOIN_FILES holds (a path, then its text) where they differ, has systemd and udev read them
# again when one was written, and enables pool $1's target.
units_write() {
    local pool="$1" at path written=""
    for ((at = 0; at < ${#JOIN_FILES[@]}; at += 2)); do
        path="${JOIN_FILES[$at]}"
        if [ -f "$path" ] && [ "$(cat -- "$path")" = "$(printf '%s' "${JOIN_FILES[$at + 1]}")" ]; then
            continue
        fi
        mkdir -p -- "${path%/*}" || refuse "${path%/*} cannot be made"
        replace_file "$path" "${JOIN_FILES[$at + 1]}" 0644
        written=yes
    done
    if [ -n "$written" ]; then
        systemctl daemon-reload || refuse "systemd did not read the units of pool $pool"
        udevadm control --reload || refuse "udev did not read the rules of pool $pool"
    fi
    systemctl enable "hohenheim-pool-$pool.target" >/dev/null 2>&1 \
        || refuse "the target of pool $pool could not be enabled"
}

# Whether a member of pool $1 left while the pool was in use (a mark of the lost arm is there).
join_lost() {
    [ -n "$(ls -A -- "$POOL_LOST/$1" 2>/dev/null || true)" ]
}

# Sets WATCHED to what pool $pool's join and its members $@ are now, read without touching any of them (findmnt reads
# the mount table, a device link is a name): "mounted|closed" and per member ",<uuid>:present|away", ":lost" after
# one whose udev mark is there.
join_watched() {
    local uuid
    if findmnt -rn --mountpoint "$join" >/dev/null 2>&1; then
        WATCHED=mounted
    else
        WATCHED=closed
    fi
    for uuid in "$@"; do
        if [ -b "/dev/disk/by-uuid/$uuid" ]; then
            WATCHED="$WATCHED,$uuid:present"
        else
            WATCHED="$WATCHED,$uuid:away"
        fi
        if [ -f "$POOL_LOST/$pool/$uuid" ]; then
            WATCHED="$WATCHED:lost"
        fi
    done
}

# Moves every top folder of the member mounted at $1 into shared/$2/ there: a rename on the drive itself, no copy, so
# owner, group, mode and hard links stay; shared/$2 is made with group $3, mode 2775 and (since 49) the default ACL
# volume-share gives a folder where it is missing. What is no folder, or a hidden one, stays where it lies. A move
# repeated after a cut finds its folders moved already.
join_adopt() {
    local point="$1" folder="$2" group="$3"
    if [ -e "$point/shared" ] && { [ ! -d "$point/shared" ] || [ -L "$point/shared" ]; }; then
        refuse "$point/shared is no folder"
    fi
    mkdir -p -- "$point/shared" || refuse "$point/shared cannot be made"
    if [ ! -d "$point/shared/$folder" ]; then
        { mkdir -- "$point/shared/$folder" && { [ "$group" = - ] || chgrp -- "$group" "$point/shared/$folder"; } \
            && chmod 2775 -- "$point/shared/$folder" \
            && { [ "$group" = - ] || setfacl -m "d:g:$group:rwx,d:o::rx" -- "$point/shared/$folder"; }; } \
            || refuse "$point/shared/$folder cannot be made"
    fi
    (set +f
    for entry in "$point"/*; do
        name="${entry##*/}"
        [ -d "$entry" ] && [ ! -L "$entry" ] && [ "$name" != shared ] || continue
        [ ! -e "$point/shared/$folder/$name" ] || refuse "$name lies both at the root of $point and in shared/$folder"
        mv -T -- "$entry" "$point/shared/$folder/$name" || refuse "$name could not be moved into shared/$folder"
    done) || exit 77
    # The moves are renames in the drive's running transaction: written out now, so a drive lost within Btrfs's commit
    # interval does not come back with its top folders at its root again (S3b's live run).
    sync -f -- "$point" || refuse "the folders moved on $point could not be written to the drive"
}

# Prints what drive $1 (a serial) holds, as a pool of drives as they are judges it, touching nothing: "@@drive <serial>
# <partition> <type|-> <size>"; for Btrfs "@@fs <serial> <uuid> <label>", "@@space <serial> <size> <used>", each
# subvolume ("@@subvolume <serial> snapshot|subvolume <path>"), each top folder ("@@top <serial> <uid> <gid> <mode>
# <name>"), what lies beside them ("@@loosefile <serial> <name>", the first 100, and "@@loose <serial> <count>"). A
# filesystem not mounted is mounted read only with its log never replayed (rescue=nologreplay), so nothing is written,
# and join_read_done unmounts it; READ_POINTS gathers where each is read and READ_IDS its serial, for join_conflicts.
join_read() {
    local serial="$1" dev part=0 type uuid label point line
    pool_disk "$serial"
    dev="$DISK"
    type="$(blkid -p -o value -s TYPE "$dev" 2>/dev/null || true)"
    if [ -z "$type" ] && [ -n "$(pool_partition_name 1)" ]; then
        dev="/dev/$(pool_partition_name 1)"
        part=1
        type="$(blkid -p -o value -s TYPE "$dev" 2>/dev/null || true)"
    fi
    printf '@@drive %s %s %s %s\n' "$serial" "$part" "${type:--}" "$(lsblk -bdnr -o SIZE "$DISK")"
    [ "$type" = btrfs ] || return 0
    uuid="$(blkid -p -o value -s UUID "$dev")"
    join_uuid "$uuid"
    label="$(blkid -p -o value -s LABEL "$dev" 2>/dev/null || true)"
    printf '@@fs %s %s %s\n' "$serial" "$uuid" "$label"
    point="$(findmnt -rn -S "UUID=$uuid" -o TARGET,FSROOT 2>/dev/null | awk '$2 == "/" { print $1; exit }' || true)"
    if [ -z "$point" ]; then
        point="/run/hohenheim-pool-read/$uuid"
        mkdir -p -- "$point" || refuse "$point cannot be made"
        READ_TEMPS+=("$point")
        mount -t btrfs -o ro,rescue=nologreplay -- "$dev" "$point" \
            || refuse "the Btrfs filesystem on $serial cannot be read"
    fi
    READ_POINTS+=("$point")
    READ_IDS+=("$serial")
    line="$(df -B1 --output=size,used -- "$point" | tail -n 1 | tr -s ' ' | sed 's/^ //' || true)"
    printf '@@space %s %s\n' "$serial" "$line"
    btrfs subvolume list -s -- "$point" 2>/dev/null | sed -n 's/^.* path //p' \
        | while IFS= read -r line; do printf '@@subvolume %s snapshot %s\n' "$serial" "$line"; done
    btrfs subvolume list -- "$point" 2>/dev/null | sed -n 's/^.* path //p' \
        | while IFS= read -r line; do printf '@@subvolume %s subvolume %s\n' "$serial" "$line"; done
    (set +f
    count=0
    for entry in "$point"/* "$point"/.[!.]* "$point"/..?*; do
        [ -e "$entry" ] || [ -L "$entry" ] || continue
        name="${entry##*/}"
        if [ -d "$entry" ] && [ ! -L "$entry" ] && [ "${name#.}" = "$name" ]; then
            printf '@@top %s %s %s\n' "$serial" "$(stat -c '%u %g %a' -- "$entry")" "$name"
        else
            count=$((count + 1))
            [ "$count" -gt 100 ] || printf '@@loosefile %s %s\n' "$serial" "$name"
        fi
    done
    printf '@@loose %s %s\n' "$serial" "$count")
}

# Unmounts and removes what join_read mounted read only.
join_read_done() {
    local point
    for point in ${READ_TEMPS[@]+"${READ_TEMPS[@]}"}; do
        umount -- "$point" 2>/dev/null || true
        rmdir -- "$point" 2>/dev/null || true
    done
}

# Prints "@@conflicts <count>": how many paths are files on two or more of the mounted filesystems with another size or
# time of change, rsync's quick check (no file is read); the join shows the copy of the member listed first. $1 is
# "sizes" or "count", then pairs of an id (a serial or a UUID) and the point it is mounted at. With "sizes" the walk,
# the same one pass, also prints "@@topsize <id> <bytes> <name>": the bytes of the files under each top folder of
# each, as du -sb counts them (a directory as nothing, a file of several names in one top folder once), and
# "@@overlap <count> <id>=<class>,...": how many conflicting paths lie on exactly those members, the members of one
# class holding the same copy, so the paths on two drives of any of them are counted without walking again. With
# "count" a single member is not walked.
join_conflicts() {
    local mode="$1" ids="" at=0 i
    shift
    if [ "$mode" != sizes ] && [ $# -lt 4 ]; then
        printf '@@conflicts 0\n'
        return 0
    fi
    for ((i = 1; i < $#; i += 2)); do
        ids="$ids ${!i}"
    done
    while [ $# -ge 2 ]; do
        # The places folder is no folder of the pool: two drives may hold alike paths in theirs.
        find "$2" -mindepth 1 -path "$2/$PLACES_FOLDER" -prune -o -printf "$at\t%y\t%s\t%i\t%n\t%T@\t%P\n" 2>/dev/null || true
        at=$((at + 1))
        shift 2
    done | awk -F '\t' -v ids="$ids" -v mode="$mode" '
        BEGIN { split(substr(ids, 2), id, " ") }
        {
            path = $7
            for (k = 8; k <= NF; k++) path = path "\t" $k
            if (mode == "sizes") {
                slash = index(path, "/")
                top = slash ? substr(path, 1, slash - 1) : path
                if (substr(top, 1, 1) != "." && (slash || $2 == "d")) {
                    key = $1 SUBSEP top SUBSEP $4
                    if ($2 == "d") bytes[$1 SUBSEP top] += 0
                    else if ($5 < 2 || !(key in named)) {
                        if ($5 > 1) named[key] = 1
                        bytes[$1 SUBSEP top] += $3
                    }
                }
            }
            if ($2 != "f") next
            if (path in seen) { seen[path] = seen[path] "|" $1 ":" $3 ":" $6; several[path] = 1 }
            else seen[path] = $1 ":" $3 ":" $6
        }
        END {
            n = 0
            for (path in several) {
                m = split(seen[path], copy, "|")
                classes = 0
                pattern = ""
                split("", class)
                for (j = 1; j <= m; j++) {
                    c = index(copy[j], ":")
                    member = substr(copy[j], 1, c - 1)
                    sig = substr(copy[j], c + 1)
                    if (!(sig in class)) class[sig] = classes++
                    pattern = pattern (j > 1 ? "," : "") id[member + 1] "=" class[sig]
                }
                if (classes > 1) {
                    n++
                    overlap[pattern]++
                }
            }
            printf "@@conflicts %.0f\n", n
            if (mode == "sizes") {
                for (pattern in overlap) printf "@@overlap %.0f %s\n", overlap[pattern], pattern
                for (key in bytes) {
                    split(key, part, SUBSEP)
                    printf "@@topsize %s %.0f %s\n", id[part[1] + 1], bytes[key], part[2]
                }
            }
        }'
}

# --- a pool of one drive (pool-one) ---

# Prints what the whole disk with serial $1 holds, touching nothing and whether or not a pool may use it: "@@disk
# <serial> <bytes> <rotational 0|1>", its partition table's type "@@table <type|>", each partition "@@part <number>
# <bytes> <label|-> <type name>", each signature libblkid finds on the disk (0) or a partition "@@sig <number> <type>
# <label>", where anything above it is mounted
# "@@mount <mount point>", what holds it open "@@held <holder>", and for a disk with no partition and no signature
# whether its first and last MiB read as zeros ("@@blank yes|no"). Every number is in bytes.
one_read() {
    local serial="$1" p k dev found=""
    pool_disk "$serial" any
    printf '@@disk %s %s %s\n' "$serial" "$(lsblk -bdnr -o SIZE "$DISK")" "$(lsblk -dnr -o ROTA "$DISK" | tr -d ' ')"
    printf '@@table %s\n' "$(blkid -p -o value -s PTTYPE "$DISK" 2>/dev/null || true)"
    while read -r k label start size; do
        [ -n "$k" ] || continue
        p="$(pool_partition_name "$k")"
        printf '@@part %s %s %s %s\n' "$k" "$((size * 512))" "$label" \
            "$(lsblk -dnr -o PARTTYPENAME "/dev/$p" 2>/dev/null | sed 's/\\x20/ /g' || true)"
        found=yes
    done <<< "$(pool_layout)"
    for k in 0 $(pool_layout | cut -d ' ' -f 1); do
        p="$DISK"
        [ "$k" = 0 ] || p="/dev/$(pool_partition_name "$k")"
        while read -r type label; do
            [ -n "$type" ] || continue
            printf '@@sig %s %s %s\n' "$k" "$type" "$label"
            found=yes
        done <<< "$(wipefs --no-act --noheadings --output TYPE,LABEL -- "$p" 2>/dev/null || true)"
        if pool_held "$p"; then
            dev="$(readlink -f "$p")"
            printf '@@held %s\n' "$(set +f; ls -A "/sys/class/block/${dev##*/}/holders" | tr '\n' ' ')"
        fi
    done
    lsblk -nr -o MOUNTPOINTS "$DISK" 2>/dev/null | sed 's/\\x0a/\n/g' | while read -r p; do
        [ -z "$p" ] || printf '@@mount %s\n' "$p"
    done
    if [ -z "$found" ]; then
        if [ "$(one_zeros 0)" = 0 ] && [ "$(one_zeros $(($(lsblk -bdnr -o SIZE "$DISK") / 1048576 - 1)))" = 0 ]; then
            echo '@@blank yes'
        else
            echo '@@blank no'
        fi
    fi
}

# Prints how many bytes of the MiB at MiB $1 of DISK are not zero, read past every cache (0 or 1: it stops at one).
one_zeros() {
    dd if="$DISK" bs=1M count=1 skip="$1" iflag=direct status=none | tr -d '\000' | head -c 1 | wc -c
}

# Refuses DISK while anything holds it or one of its partitions: a mount, an array, a volume, a mapping.
one_free() {
    local k mounts
    mounts="$(lsblk -nr -o MOUNTPOINTS "$DISK")" || refuse "what is mounted from $DISK could not be read"
    [ -z "$(printf '%s' "$mounts" | tr -d '[:space:]')" ] || refuse "$DISK is mounted"
    ! pool_held "$DISK" || refuse "$DISK is in use"
    for k in $(pool_layout | cut -d ' ' -f 1); do
        ! pool_held "/dev/$(pool_partition_name "$k")" || refuse "partition $k of $DISK is in use"
    done
}

# Refuses DISK while a volume group or a ZFS pool this system knows names it or one of its partitions, whether or not
# it is active now: a disk only an old, foreign pool's labels name is not refused here (the controller names those).
one_unowned() {
    local k names pv vg dev rest listed
    names=" $(readlink -f "$DISK") "
    for k in $(pool_layout | cut -d ' ' -f 1); do
        names+="$(readlink -f "/dev/$(pool_partition_name "$k")") "
    done
    if command -v pvs >/dev/null 2>&1; then
        listed="$(pvs --noheadings -o pv_name,vg_name 2>/dev/null)" || refuse "the volume groups could not be read"
        while read -r pv vg; do
            if [ -n "$vg" ] && [[ "$names" == *" $(readlink -f "$pv") "* ]]; then
                refuse "$pv is in the volume group $vg"
            fi
        done <<< "$listed"
    fi
    # Without /dev/zfs the ZFS module is not loaded, so no pool is imported.
    if command -v zpool >/dev/null 2>&1 && [ -e /dev/zfs ]; then
        listed="$(zpool list -vHPL 2>/dev/null)" || refuse "the ZFS pools could not be read"
        while read -r dev rest; do
            if [ -b "$dev" ] && [[ "$names" == *" $(readlink -f "$dev") "* ]]; then
                refuse "$dev is in a ZFS pool of this system"
            fi
        done <<< "$listed"
    fi
}

# Sets JOIN_FILES to pool $1's unit files over its XFS filesystem with UUID $2: the device waited for 15 s at most, the
# mount at the pool's place with project quotas (its folders' size limits), and the pool's target wanting it at boot,
# never local-fs.target (a drive away does not hold the boot). A drive gone can leave its mount behind, every stat of
# it an I/O error (seen live): close lets go of it (one_source).
one_unit_files() {
    local pool="$1" uuid="$2"
    JOIN_FILES=()
    join_unit "/dev/disk/by-uuid/$uuid"
    JOIN_FILES+=("/etc/systemd/system/${UNIT%.mount}.device.d/hohenheim-pool.conf" "[Unit]
JobRunningTimeoutSec=15s
")
    join_unit "$POOL_MOUNTS/$pool"
    JOIN_UNIT="$UNIT"
    JOIN_FILES+=("/etc/systemd/system/$JOIN_UNIT" "[Unit]
Description=Hohenheim pool $pool

[Mount]
What=/dev/disk/by-uuid/$uuid
Where=$POOL_MOUNTS/$pool
Type=xfs
Options=noatime,prjquota
TimeoutSec=$JOIN_MOUNT_TIMEOUT
")
    JOIN_FILES+=("/etc/systemd/system/hohenheim-pool-$pool.target" "[Unit]
Description=Hohenheim pool $pool
Wants=$JOIN_UNIT
After=$JOIN_UNIT

[Install]
WantedBy=multi-user.target
")
}

# Sets MEMBER to the partition holding pool $1's XFS filesystem with UUID $2, refusing one that is not XFS, not the
# first partition labelled hoh-<pool>-one, or on a disk no pool may use; empty while no device holds it (the drive
# away).
one_member() {
    local dev parent
    MEMBER=""
    [ -L "/dev/disk/by-uuid/$2" ] || return 0
    dev="$(readlink -f "/dev/disk/by-uuid/$2")"
    [ -b "$dev" ] || return 0
    [ "$(blkid -p -o value -s TYPE "$dev" 2>/dev/null || true)" = xfs ] || refuse "$dev holds no XFS filesystem"
    [ "$(lsblk -dnr -o PARTLABEL "$dev")" = "hoh-$1-one" ] || refuse "$dev is not the partition of pool $1"
    parent="$(lsblk -dnr -o PKNAME "$dev")"
    [ -n "$parent" ] || refuse "$dev is no partition"
    pool_disk "$(lsblk -dnr -o SERIAL "/dev/$parent")"
    MEMBER="$dev"
}

# Sets SOURCE to what is mounted at place $1 as the mount table says, empty for nothing. Never a stat of the place: a
# filesystem whose drive is gone answers every stat with an I/O error, so mountpoint would call it no mount.
one_source() {
    SOURCE="$(findmnt -rn -o SOURCE,TARGET | awk -v t="$1" '$2 == t { print $1 }' | tail -n 1)" \
        || refuse "the mount table could not be read"
}

# Mounts pool $1's filesystem with UUID $2 at its place through its unit, written first where it differs.
one_open() {
    one_unit_files "$1" "$2"
    units_write "$1"
    join_point "$POOL_MOUNTS/$1"
    systemctl reset-failed "$JOIN_UNIT" >/dev/null 2>&1 || true
    systemctl start "$JOIN_UNIT" || refuse "the filesystem of pool $1 could not be mounted"
    mountpoint -q -- "$POOL_MOUNTS/$1" || refuse "the filesystem of pool $1 is not mounted at $POOL_MOUNTS/$1"
}

# The controller's wait (the watch actions): returns once what pool $pool's place and its filesystems $3... are
# (join_watched) differs from $2, as this printed it last ("-" for never), or once $1 seconds passed, printing
# "@@watch <what they are>". Touches nothing and takes no lock.
join_wait() {
    local seconds known end uuid
    [[ "$1" =~ ^[1-9][0-9]{0,2}$ ]] || refuse "'$1' is no number of seconds from 1 to 999"
    seconds="$1"
    known="$2"
    shift 2
    for uuid in "$@"; do
        join_uuid "$uuid"
    done
    end=$((SECONDS + seconds))
    while :; do
        join_watched "$@"
        if [ "$WATCHED" != "$known" ] || [ "$SECONDS" -ge "$end" ]; then
            break
        fi
        sleep 1
    done
    printf '@@watch %s\n' "$WATCHED"
}

# Fetches the release of mergerfs pinned above (MERGERFS_VERSION) into MERGERFS_FILE, its SHA-256 checked against
# MERGERFS_SHA256; returns 1 with MERGERFS_SAID set when it cannot, leaving no file. Built for Debian 13 on amd64 only.
mergerfs_release() {
    local codename
    MERGERFS_SAID=""
    MERGERFS_FILE="/var/cache/hohenheim/mergerfs_${MERGERFS_VERSION}.debian-trixie_amd64.deb"
    codename="$(sed -n 's/^VERSION_CODENAME=//p' /etc/os-release 2>/dev/null || true)"
    if [ "$(uname -m)" != x86_64 ] || [ "$codename" != trixie ]; then
        MERGERFS_SAID="the pinned mergerfs $MERGERFS_VERSION is built for Debian 13 (trixie) on amd64, not ${codename:-this release} on $(uname -m)"
        return 1
    fi
    mkdir -p -m 0755 -- /var/cache/hohenheim
    if ! timeout 300 curl -fsSL -o "$MERGERFS_FILE" \
            "https://github.com/trapexit/mergerfs/releases/download/$MERGERFS_VERSION/mergerfs_${MERGERFS_VERSION}.debian-trixie_amd64.deb" \
            </dev/null >/dev/null 2>&1; then
        rm -f -- "$MERGERFS_FILE"
        MERGERFS_SAID="mergerfs $MERGERFS_VERSION could not be fetched from its releases"
        return 1
    fi
    if [ "$(sha256sum -- "$MERGERFS_FILE" | cut -d ' ' -f 1)" != "$MERGERFS_SHA256" ]; then
        rm -f -- "$MERGERFS_FILE"
        MERGERFS_SAID="the fetched mergerfs $MERGERFS_VERSION is not the file pinned by its SHA-256"
        return 1
    fi
}

# Whether the area's root is the join of a pool of drives as they are: its folders are plain folders, never removed.
on_join() {
    [ "$(findmnt -n -o FSTYPE --mountpoint "$VOLUME_ROOT" 2>/dev/null || true)" = fuse.mergerfs ]
}

# Whether the area's root is XFS with project quota: its folders are then plain folders with a project id each.
on_xfs() {
    [ "$(stat -f -c %T "$VOLUME_ROOT" 2>/dev/null || true)" = xfs ]
}

# Sets PROJ to the XFS project id of DIR, empty when it has none.
xfs_project_of() {
    PROJ="$(xfs_io -c lsproj "$1" 2>/dev/null | sed -n 's/^projid = \([0-9]*\)$/\1/p')"
}

# Gives DIR (absolute, verified) the project id in PROJ, or the next free one above every id the root's quota report
# or folders hold, under a lock on the root so two creates never share one (XfsVolumeOperations does the same).
# The helper runs with globbing off (set -f): the pipeline's own subshell alone turns it on to walk the folders.
xfs_assign() {
    local dir="$1" f
    exec 9>"$VOLUME_ROOT/.hohenheim-projects.lock"
    flock 9
    if [ -z "$PROJ" ] || [ "$PROJ" = 0 ]; then
        PROJ="$({ xfs_quota -x -c 'report -p -n -N' "$VOLUME_ROOT" 2>/dev/null | awk '{sub(/^#/, "", $1); print $1}'
            set +f
            for f in "$VOLUME_ROOT"/*/*; do
                if [ -d "$f" ]; then
                    xfs_io -c lsproj "$f" 2>/dev/null | sed -n 's/^projid = \([0-9]*\)$/\1/p' || true
                fi
            done; } | awk -v m="$FIRST_PROJECT_ID" '$1 ~ /^[0-9]+$/ && $1 + 0 > m { m = $1 + 0 } END { print m + 1 }')" \
            || refuse "the project ids of $VOLUME_ROOT could not be read; nothing was changed"
    fi
    xfs_quota -x -c "project -s -p $dir $PROJ" "$VOLUME_ROOT" >/dev/null
}

# The suffix of the record beside an XFS folder that the walk giving its files the folder's project finished:
# ".<folder>$XFS_WALKED", holding "<project id> <inode>" (XfsVolumeOperations.WALKED_RECORD).
XFS_WALKED=.xfs-walked

# Whether the walk of LEAF (in the current directory) finished, by its record: it names the project id in PROJ and the
# folder's inode now. A folder put back from a copy is another inode, so no record outlives what it recorded.
xfs_walked() {
    local record="./.$1$XFS_WALKED" ino
    { [ -n "$PROJ" ] && [ "$PROJ" != 0 ] && [ -f "$record" ] && [ ! -L "$record" ]; } || return 1
    ino="$(stat -c %i -- "./$1")" || return 1
    [ "$(cat -- "$record" 2>/dev/null || true)" = "$PROJ $ino" ]
}

# Gives LEAF (in the current directory) and everything in it the project in PROJ, or the next free one (xfs_assign),
# then records that the walk finished. The record goes first, so a walk cut off leaves none.
xfs_walk() {
    local leaf="$1" record="./.$1$XFS_WALKED" dir ino
    rm -f -- "$record"
    dir="$(cd -P -- "./$leaf" && pwd -P)" || refuse "cannot enter '$leaf'"
    [ "$dir" = "$(pwd -P)/$leaf" ] || refuse "'$leaf' moved while it was being entered"
    xfs_assign "$dir"
    ino="$(stat -c %i -- "./$leaf")"
    printf '%s %s\n' "$PROJ" "$ino" >"$record"
}

# Whether the volume root is ZFS: its volumes are then datasets below the dataset mounted there.
on_zfs() {
    [ "$(stat -f -c %T "$VOLUME_ROOT" 2>/dev/null || true)" = zfs ]
}

# Refuses a name ZFS would not take as a dataset or snapshot component.
zfs_name() {
    case "$1" in
        ''|.|..|-*|*[!A-Za-z0-9_.:-]*) refuse "'$1' is not a ZFS name" ;;
    esac
}

# Sets DS to the dataset of REL (an <instance> folder or an <instance>/<name> volume) below the
# dataset mounted exactly at the volume root; a root that is a plain folder inside some dataset is
# refused, since a dataset made below it would mount elsewhere and its quota would cap nothing the
# workload writes.
zfs_dataset() {
    local root rel="$1" part
    root="$(zfs list -H -o name "$VOLUME_ROOT")" || refuse "$VOLUME_ROOT is not a ZFS dataset"
    [ "$(zfs get -H -o value mountpoint "$root")" = "$VOLUME_ROOT" ] \
        || refuse "$VOLUME_ROOT is not the mountpoint of a ZFS dataset"
    local IFS=/
    for part in $rel; do
        zfs_name "$part"
    done
    DS="$root/$rel"
}

# Splits a snapshot path <volume>/.zfs/snapshot/<name> into SNAP_VOLUME and SNAP_NAME.
zfs_snapshot_path() {
    case "$1" in
        */.zfs/snapshot/*) ;;
        *) refuse "'$1' is not a ZFS snapshot path" ;;
    esac
    SNAP_VOLUME="${1%/.zfs/snapshot/*}"
    SNAP_NAME="${1##*/.zfs/snapshot/}"
    zfs_name "$SNAP_NAME"
}

# Sets PACKAGE to the package of program $1 in PROGRAM_PACKAGES; refuses a name that is no plain program name or no
# program of that table. A global, never a command substitution (BELOW's note says why).
program_package() {
    local entry plain='^[a-z0-9][a-z0-9_.+-]{0,63}$'
    [[ "$1" =~ $plain ]] || refuse "'$1' is not a plain program name"
    for entry in $PROGRAM_PACKAGES; do
        if [ "${entry##*:}" = "$1" ]; then
            PACKAGE="${entry#*:}"
            PACKAGE="${PACKAGE%:*}"
            PACKAGE_STEP="${entry%%:*}"
            return 0
        fi
    done
    refuse "'$1' is no program Hohenheim installs"
}

# Adds NetBird's own repository, which the vpn step's client comes from, trusting only the pinned key (netbird_key).
# Returns 1 with NETBIRD_SAID set when it cannot, having added nothing. A global, never a command substitution (BELOW's
# note says why).
netbird_source() {
    local key
    NETBIRD_SAID=""
    key="$(mktemp)"
    if ! timeout 60 curl -fsSL "$NETBIRD_REPOSITORY/public.key" -o "$key" </dev/null >/dev/null 2>&1; then
        rm -f "$key"
        NETBIRD_SAID="NetBird's key could not be fetched from $NETBIRD_REPOSITORY/public.key"
        return 1
    fi
    if ! netbird_key "$key" "$NETBIRD_KEYRING"; then
        rm -f "$key"
        return 1
    fi
    rm -f "$key"
    printf '%s\n' 'Types: deb' "URIs: $NETBIRD_REPOSITORY" 'Suites: stable' 'Components: main' \
        "Signed-By: $NETBIRD_KEYRING" > "$NETBIRD_SOURCES"
    chmod 0644 "$NETBIRD_SOURCES"
}

# Writes to the keyring $2 the key of the file $1 only when the file holds exactly one primary key and its fingerprint
# is NETBIRD_FINGERPRINT, exported alone from a keyring of its own that is thrown away; a file with a second key, or
# another, is refused with NETBIRD_SAID set and nothing written (VpnRouteConfinementTest runs it).
netbird_key() {
    local home listed primaries found
    home="$(mktemp -d)"
    if ! gpg --homedir "$home" --batch --quiet --import "$1" </dev/null >/dev/null 2>&1; then
        rm -rf "$home"
        NETBIRD_SAID="the key served as NetBird's could not be read"
        return 1
    fi
    listed="$(gpg --homedir "$home" --batch --with-colons --list-keys 2>/dev/null)" || listed=""
    primaries="$(printf '%s\n' "$listed" | awk -F: '$1 == "pub" { n++ } END { print n + 0 }')"
    found="$(printf '%s\n' "$listed" | awk -F: '$1 == "pub" { primary = 1; next } primary && $1 == "fpr" { print $10; exit }')"
    if [ "$primaries" != 1 ] || [ "$found" != "$NETBIRD_FINGERPRINT" ]; then
        rm -rf "$home"
        NETBIRD_SAID="the key served as NetBird's is not NetBird's pinned key alone ($primaries primary keys, the first ${found:-unreadable}, pinned $NETBIRD_FINGERPRINT)"
        return 1
    fi
    install -d -m 0755 "$(dirname "$2")"
    if ! gpg --homedir "$home" --batch --armor --export "$NETBIRD_FINGERPRINT" > "$2.new" 2>/dev/null \
            || [ ! -s "$2.new" ]; then
        rm -f "$2.new"
        rm -rf "$home"
        NETBIRD_SAID="NetBird's key could not be exported"
        return 1
    fi
    rm -rf "$home"
    chmod 0644 "$2.new"
    mv -f "$2.new" "$2"
}

# Refuses $1 unless it is a comma-separated list of IPv4 blocks of /8 to /32, and sets VPN_ROUTE_SET to them. A global,
# never a command substitution (BELOW's note says why).
vpn_route_ranges() {
    local block part blocks
    local block_shape='^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})/([0-9]{1,2})$'
    VPN_ROUTE_SET=""
    [ -n "$1" ] && [ "${#1}" -le 1000 ] || refuse "'$1' is not a list of IPv4 blocks"
    IFS=, read -r -a blocks <<< "$1"
    for block in "${blocks[@]}"; do
        [[ "$block" =~ $block_shape ]] || refuse "'$block' is not an IPv4 block"
        for part in 1 2 3 4; do
            (( 10#${BASH_REMATCH[part]} <= 255 )) || refuse "'$block' is not an IPv4 block"
        done
        (( 10#${BASH_REMATCH[5]} >= 8 && 10#${BASH_REMATCH[5]} <= 32 )) || refuse "'$block' is not an IPv4 block of /8 to /32"
        VPN_ROUTE_SET="${VPN_ROUTE_SET:+$VPN_ROUTE_SET, }$block"
    done
}

# Scopes the forwarding vpn-route turns on, and keeps it so across a restart: an ip table of Hohenheim's own whose
# prerouting chain (after conntrack, before routing) passes what arrives on VPN_ROUTE_INTERFACE only for NetBird's own
# range (this machine's VPN address) and VPN_ROUTE_SET, and, where forwarding was off before vpn-route turned it on, a
# forward chain that forwards nothing else but replies. Then the boot unit, which loads it before the client starts
# and turns forwarding on only once it is loaded. Returns 1 having changed nothing loaded when nft refuses it.
# AIDEV-NOTE: the scope lives at prerouting, never on the forward hook alone: the NetBird client inserts "iifname wt0
# accept" at the top of every other table's filter chain on the forward and input hooks (acceptExternalChainsRules,
# client 0.84.1, seen in this very table on Daystrom 2026-12-06), which would undo it there; it leaves prerouting
# alone, and the accepts it adds to the strict forward chain pass only what prerouting let through.
vpn_route_scope() {
    local lines
    lines=("table ip $VPN_ROUTE_TABLE" "delete table ip $VPN_ROUTE_TABLE" "table ip $VPN_ROUTE_TABLE {"
        "    chain prerouting {" "        type filter hook prerouting priority -150; policy accept;"
        "        iifname \"$VPN_ROUTE_INTERFACE\" ip daddr { $NETBIRD_RANGE, $VPN_ROUTE_SET } accept"
        "        iifname \"$VPN_ROUTE_INTERFACE\" drop" "    }")
    if [ "$(cat "$VPN_ROUTE_DIR/forwarding" 2>/dev/null)" != 1 ]; then
        lines+=("    chain forward {" "        type filter hook forward priority -5; policy drop;"
            "        ct state established,related accept" "        iifname \"$VPN_ROUTE_INTERFACE\" accept" "    }")
    fi
    lines+=("}")
    printf '%s\n' '# Written by hohenheim-helper vpn-route; removed by vpn-route down.' "${lines[@]}" \
        > "$VPN_ROUTE_DIR/forward.nft.new"
    if ! nft -f "$VPN_ROUTE_DIR/forward.nft.new" </dev/null >/dev/null 2>&1; then
        rm -f "$VPN_ROUTE_DIR/forward.nft.new"
        return 1
    fi
    mv -f "$VPN_ROUTE_DIR/forward.nft.new" "$VPN_ROUTE_DIR/forward.nft"
    printf '%s\n' '# Written by hohenheim-helper vpn-route; removed by vpn-route down.' '[Unit]' \
        'Description=Hohenheim VPN route: forwarding scoped to its ranges' 'DefaultDependencies=no' \
        'After=local-fs.target nftables.service' 'Before=network-pre.target netbird.service' \
        'Wants=network-pre.target' '' '[Service]' 'Type=oneshot' 'RemainAfterExit=yes' \
        "ExecStart=$(command -v nft) -f $VPN_ROUTE_DIR/forward.nft" \
        "ExecStart=/bin/sh -c 'echo 1 > /proc/sys/net/ipv4/ip_forward'" '' '[Install]' \
        'WantedBy=multi-user.target' > "$VPN_ROUTE_UNIT"
    chmod 0644 "$VPN_ROUTE_UNIT"
    systemctl daemon-reload </dev/null >/dev/null 2>&1 || true
    systemctl enable --quiet "$(basename "$VPN_ROUTE_UNIT")" </dev/null >/dev/null 2>&1 || return 1
}

# Puts forwarding back as vpn-route found it, then takes the scoping table and the boot unit away; first the
# forwarding, so no moment forwards unscoped. Leaves nothing of vpn_route_scope, whatever is left of the client.
vpn_route_unscope() {
    local found
    if [ -f "$VPN_ROUTE_DIR/forwarding" ]; then
        found="$(cat "$VPN_ROUTE_DIR/forwarding")"
        case "$found" in
            0|1) printf '%s\n' "$found" > /proc/sys/net/ipv4/ip_forward ;;
        esac
        rm -f "$VPN_ROUTE_DIR/forwarding"
    fi
    nft delete table ip "$VPN_ROUTE_TABLE" </dev/null >/dev/null 2>&1 || true
    if [ -f "$VPN_ROUTE_UNIT" ]; then
        systemctl disable --quiet "$(basename "$VPN_ROUTE_UNIT")" </dev/null >/dev/null 2>&1 || true
        rm -f "$VPN_ROUTE_UNIT"
        systemctl daemon-reload </dev/null >/dev/null 2>&1 || true
    fi
    rm -f "$VPN_ROUTE_DIR/forward.nft" "$VPN_ROUTE_DIR/forward.nft.new"
}

# Refuses $1 unless it is a PCI address, domain:bus:slot.function as the kernel writes it.
pci_address() {
    local plain='^[0-9a-f]{4}:[0-9a-f]{2}:[0-9a-f]{2}\.[0-7]$'
    [[ "$1" =~ $plain ]] || refuse "'$1' is not a PCI address"
}

# Refuses a card this machine needs for itself, by its own reading and never its caller's: the card its default route
# leaves by, a card a disk of a mounted filesystem is behind, or a card in the IOMMU group of one of those.
card_not_needed() {
    local address="$1" group="" iface source disk path endpoint
    local needed=()
    if [ -e "/sys/bus/pci/devices/$address/iommu_group" ]; then
        group="$(readlink -f "/sys/bus/pci/devices/$address/iommu_group")"
    fi
    for iface in $(awk '$2 == "00000000" { print $1 }' /proc/net/route || true); do
        if [ -e "/sys/class/net/$iface/device" ]; then
            needed+=("$(readlink -f "/sys/class/net/$iface/device")")
        fi
    done
    # Every disk a mounted filesystem of this machine lies on (its root, a pool, an area), by findmnt without the
    # btrfs subvolume suffix: the controller it is behind stays the machine's.
    for source in $(findmnt -rnvo SOURCE 2>/dev/null | grep '^/dev/' | sort -u || true); do
        for disk in $(lsblk -nrso NAME,TYPE "$source" 2>/dev/null | awk '$2 == "disk" { print $1 }' || true); do
            needed+=("$(readlink -f "/sys/class/block/$disk")")
        done
    done
    for path in ${needed[@]+"${needed[@]}"}; do
        case "$path/" in
            */"$address"/*) refuse "$address is a card this machine needs for itself (its network or a disk it has mounted); nothing was done" ;;
        esac
        endpoint="$(printf '%s\n' "$path" | tr '/' '\n' \
            | grep -E '^[0-9a-f]{4}:[0-9a-f]{2}:[0-9a-f]{2}\.[0-7]$' | tail -n 1 || true)"
        if [ -n "$group" ] && [ -n "$endpoint" ] && [ -e "/sys/bus/pci/devices/$endpoint/iommu_group" ] \
                && [ "$(readlink -f "/sys/bus/pci/devices/$endpoint/iommu_group")" = "$group" ]; then
            refuse "$address shares its IOMMU group with $endpoint, which this machine needs for itself; nothing was done"
        fi
    done
}

# Writes $3 and a newline to the root-owned file $1 with mode $2, through a temp file beside it; one that already
# holds it is left as it is.
devices_file() {
    local path="$1" mode="$2" body="$3" tmp
    if [ -f "$path" ] && [ "$(cat "$path")" = "$body" ]; then
        return 0
    fi
    mkdir -p "$(dirname "$path")"
    tmp="$(mktemp "$(dirname "$path")/.hohenheim.XXXXXX")"
    printf '%s\n' "$body" > "$tmp"
    chmod "$mode" "$tmp"
    mv -f "$tmp" "$path"
}

# The initramfs hook device-aside writes: it carries the list of cards set aside, and vfio-pci, into every initramfs.
devices_hook() {
    printf '%s\n' '#!/bin/sh' \
        '# Written by hohenheim-helper device-aside; do not edit: it carries the cards this machine leaves alone, and' \
        '# vfio-pci, into the initramfs.' \
        'PREREQ=""' \
        'prereqs() { echo "$PREREQ"; }' \
        'case "$1" in prereqs) prereqs; exit 0 ;; esac' \
        '. /usr/share/initramfs-tools/hook-functions' \
        "[ -s $DEVICES_ASIDE ] || exit 0" \
        "mkdir -p \"\${DESTDIR}$(dirname "$DEVICES_ASIDE")\"" \
        "cp $DEVICES_ASIDE \"\${DESTDIR}$DEVICES_ASIDE\"" \
        'manual_add_modules vfio-pci'
}

# The initramfs script device-aside writes: in init-top, before udev starts (by name) and so before any driver of a
# card loads, each listed card whose maker and model still match is set to be taken by vfio-pci alone.
devices_script() {
    printf '%s\n' '#!/bin/sh' \
        '# Written by hohenheim-helper device-aside; do not edit: before any driver loads, every card of the list whose' \
        '# maker and model still match is left to vfio-pci alone.' \
        'PREREQ=""' \
        'prereqs() { echo "$PREREQ"; }' \
        'case "$1" in prereqs) prereqs; exit 0 ;; esac' \
        "[ -r $DEVICES_ASIDE ] || exit 0" \
        'aside=no' \
        'while read -r address ids; do' \
        '    dev="/sys/bus/pci/devices/$address"' \
        '    [ -w "$dev/driver_override" ] || continue' \
        '    [ "$(cat "$dev/vendor"):$(cat "$dev/device")" = "0x${ids%%:*}:0x${ids#*:}" ] || continue' \
        '    echo vfio-pci > "$dev/driver_override"' \
        '    aside=yes' \
        "done < $DEVICES_ASIDE" \
        '[ "$aside" = no ] || modprobe vfio-pci' \
        'exit 0'
}

# Writes $4 and a newline to the file $1 with mode $2, owned by $3 (user:group), through a temp file beside it.
screen_file() {
    devices_file "$1" "$2" "$4"
    chown "$3" "$1"
}

# This machine's display connectors, one "display <connector> <status> <first mode, or ->" line each: the first mode
# is the size it draws at.
screen_displays() {
    local connector mode
    ( set +f
    for connector in /sys/class/drm/card*-*; do
        [ -r "$connector/status" ] || continue
        mode="$(head -n 1 "$connector/modes" 2>/dev/null || true)"
        printf 'display %s %s %s\n' "${connector##*/}" "$(cat "$connector/status")" "${mode:--}"
    done )
}

# What this machine's screen shows as its unit says it: console unless the unit is enabled, and whether it runs now.
screen_state() {
    local shows=console unit
    unit="$(systemctl is-active "$SCREEN_UNIT.service" 2>/dev/null || true)"
    if systemctl is-enabled --quiet "$SCREEN_UNIT.service" 2>/dev/null && [ -f "$SCREEN_HOME/shows" ]; then
        shows="$(cat "$SCREEN_HOME/shows")"
    fi
    printf 'shows %s\n' "$shows"
    printf 'unit %s\n' "${unit:-inactive}"
}

# Why this machine may draw on no display, read only: "graphics off" when its kernel was started with its graphics
# driver switched off (nomodeset on its command line), else "graphics on"; and "undriven <address>" for each graphics
# card no driver is bound to.
screen_graphics() {
    local cmdline="" card class
    read -r cmdline < /proc/cmdline || true
    case " $cmdline " in
        *" nomodeset "*) printf 'graphics off\n' ;;
        *) printf 'graphics on\n' ;;
    esac
    ( set +f
    for card in /sys/bus/pci/devices/*; do
        [ -r "$card/class" ] || continue
        read -r class < "$card/class" || continue
        case "$class" in 0x03*) ;; *) continue ;; esac
        [ -e "$card/driver" ] || printf 'undriven %s\n' "${card##*/}"
    done )
}

# The backlight of the display this machine's screen draws on, by its device name, nothing for none: one registered
# under its first connected connector (a panel's own, as i915 and amdgpu register it); else, where that display is a
# built-in panel (eDP, LVDS, DSI), the machine's first backlight of the first kind the kernel says to prefer (firmware,
# then platform, then raw: an iMac's gmux_backlight is platform); else none (an outside monitor is not dimmed from
# here).
screen_backlight_device() {
    ( set +f
    local connector="" each device kind status
    for each in /sys/class/drm/card*-*; do
        [ -r "$each/status" ] || continue
        read -r status < "$each/status" || continue
        if [ "$status" = connected ]; then
            connector="$each"
            break
        fi
    done
    [ -n "$connector" ] || exit 0
    for device in "$connector"/*/max_brightness; do
        device="${device%/max_brightness}"
        if [ -e "/sys/class/backlight/${device##*/}/brightness" ]; then
            printf '%s\n' "${device##*/}"
            exit 0
        fi
    done
    case "${connector##*/}" in
        card*-eDP-*|card*-LVDS-*|card*-DSI-*) ;;
        *) exit 0 ;;
    esac
    for kind in firmware platform raw; do
        for device in /sys/class/backlight/*; do
            [ -r "$device/type" ] || continue
            read -r each < "$device/type" || continue
            if [ "$each" = "$kind" ]; then
                printf '%s\n' "${device##*/}"
                exit 0
            fi
        done
    done )
}

# "backlight <device> <percent>" of the display this machine's screen draws on, its level now in whole percent of its
# maximum; "backlight none" where it cannot be dimmed from Linux.
screen_backlight() {
    local device max level
    device="$(screen_backlight_device)"
    if [ -z "$device" ] || ! read -r max < "/sys/class/backlight/$device/max_brightness" \
            || ! read -r level < "/sys/class/backlight/$device/brightness" || [ "${max:-0}" -le 0 ]; then
        printf 'backlight none\n'
        return 0
    fi
    printf 'backlight %s %s\n' "$device" "$(( (level * 100 + max / 2) / max ))"
}

# "boot <id>", the id of this start of the machine, and "glass <version>", the helper whose files the screen's unit
# runs with (0 for none or one older than 32).
screen_boot() {
    local boot="" glass=0
    read -r boot < /proc/sys/kernel/random/boot_id || true
    [ -n "$boot" ] && printf 'boot %s\n' "$boot"
    if [ -r "$SCREEN_HOME/glass" ]; then
        read -r glass < "$SCREEN_HOME/glass" || glass=0
    fi
    printf 'glass %s\n' "${glass:-0}"
}

# The script the screen's unit runs, its programs by the paths found now: as root before the compositor starts (the
# key that restarts the machine switched off; for a page, Hohenheim asked first and an empty profile made), inside the
# compositor as the screen's account (a page: the browser in kiosk mode on Hohenheim's page; nothing: every output
# switched off, never the backlight), and as root after it stopped. Since 32 a page asks Hohenheim again when its
# answer says (at most a minute, at least a second; the unit ended when it does not answer) and follows the answer's
# headers, read with curl -D (never curl's header variable of -w, which needs curl 7.84): X-Hohenheim-Screen dark
# switches every output off until it says otherwise, X-Hohenheim-Opens has an outside address shown over Hohenheim's
# page by a SECOND browser with an empty profile of its own (no outside page shares a browser with the page that drives
# the turns, so none can navigate it or open anything over it; popups stay blocked), started before the one it
# replaces is stopped, whose profile goes only once it has ended. A stop of the unit ends both browsers and the wait at
# once (the TERM trap), so the unit stops clean: the script starts through env --default-signal, since cage blocks TERM
# and INT for itself and every program it starts inherits that mask (a blocked TERM never reached the script, its
# sleep or a browser, and cage waits for its program: 30 s for a page, 90 s and a SIGKILL for nothing, measured on
# Daystrom 2026-12-09).
#
# AIDEV-NOTE: the stop arm runs AS THE SCREEN'S ACCOUNT, never as root: the pid it signals comes from a file that
# account owns (and a page that broke out of its browser could write), so root signalling it could end any process of
# the machine. As that account it reaches only that account's processes, and it signals the pid only while it is alive
# and runs this script's run arm; the run arm removes the file when it ends.
screen_script() {
    local curl="$1" firefox="$2" wlr="$3" chvt="$4"
    printf '%s\n' '#!/bin/sh' \
        '# Written by hohenheim-helper screen-show; do not edit: what this machine shows on its own screen.' \
        'set -u' \
        "home=$SCREEN_HOME" \
        "profile=/run/$SCREEN_UNIT/profile" \
        'shows="$(cat "$home/shows" 2>/dev/null || echo console)"' \
        'outputs() {' \
        "    for output in \$($wlr | awk '/^[^ ]/ { print \$1 }'); do $wlr --output \"\$output\" \"--\$1\"; done" \
        '}' \
        '# The last value of the header named $1 (lower case) in the answer said, nothing for none.' \
        'header() {' \
        '    printf '"'"'%s\n'"'"' "$said" | awk -v name="$1" '"'"'{ i = index($0, ":"); if (i > 0 && tolower(substr($0, 1, i - 1)) == name) { v = substr($0, i + 1); sub(/^[ \t]+/, "", v); last = v } } END { print last }'"'"'' \
        '}' \
        'case "${1:-}" in' \
        '    prepare)' \
        '        systemctl mask --runtime --quiet ctrl-alt-del.target' \
        '        [ "$shows" = page ] || exit 0' \
        "        $curl -fsS -o /dev/null --max-time 20 -K \"\$home/answer\" >/dev/null 2>&1 || exit 1" \
        "        install -d -o $SCREEN_USER -g $SCREEN_USER -m 0700 \"\$profile\"" \
        "        exec install -o $SCREEN_USER -g $SCREEN_USER -m 0600 \"\$home/user.js\" \"\$profile/user.js\"" \
        '        ;;' \
        '    run)' \
        '        # Its pid for the unit'"'"'s stop, removed when it ends: pam_systemd moves this script into the session'"'"'s' \
        '        # scope, where the stop'"'"'s TERM to the unit'"'"'s cgroup never reaches it.' \
        "        pidfile=/run/$SCREEN_UNIT/run.pid" \
        '        echo $$ > "$pidfile"' \
        '        trap '"'"'rm -f "$pidfile"'"'"' EXIT' \
        '        trap '"'"'kill ${browser:-} ${other:-} ${pause:-} 2>/dev/null; rm -f "$pidfile"; exit 0'"'"' TERM INT' \
        '        if [ "$shows" = nothing ]; then' \
        '            sleep 1' \
        '            outputs off' \
        '            sleep infinity &' \
        '            pause=$!' \
        '            wait' \
        '            exit 0' \
        '        fi' \
        '        # Firefox writes its own folder under HOME even with a profile given, and opens no page where it cannot' \
        '        # (Firefox 161, measured on Daystrom 2026-12-09); the unit'"'"'s Environment=HOME does not reach it: its PAM' \
        '        # session sets the account'"'"'s own, /nonexistent. The unit'"'"'s runtime folder, the account'"'"'s alone.' \
        "        export HOME=/run/$SCREEN_UNIT" \
        '        away=""' \
        '        turn=0' \
        "        $firefox --kiosk --no-remote --profile \"\$profile\" >/dev/null 2>&1 &" \
        '        browser=$!' \
        '        dark=no' \
        '        outside=""' \
        '        other=""' \
        '        # The first ask a second after the browser starts: the answer that let the unit start named no edge.' \
        '        wait=1' \
        '        while :; do' \
        '            sleep "$wait" &' \
        '            pause=$!' \
        '            wait $pause' \
        '            kill -0 "$browser" 2>/dev/null || exit 1' \
        "            said=\"\$($curl -fsS -o /dev/null -D - --max-time 20 -K \"\$home/answer\" 2>/dev/null)\" || { kill \"\$browser\" \$other 2>/dev/null; exit 1; }" \
        '            said="$(printf '"'"'%s\n'"'"' "$said" | tr -d '"'"'\r'"'"')"' \
        '            screen="$(header x-hohenheim-screen)"' \
        '            opens="$(header x-hohenheim-opens)"' \
        '            wait="$(header x-hohenheim-wait)"' \
        '            case "$wait" in ""|*[!0-9]*) wait=60 ;; esac' \
        '            [ "$wait" -ge 1 ] || wait=1' \
        '            [ "$wait" -le 60 ] || wait=60' \
        '            if [ "$screen" = dark ] && [ "$dark" = no ]; then' \
        '                outputs off' \
        '                dark=yes' \
        '            elif [ "$screen" != dark ] && [ "$dark" = yes ]; then' \
        '                outputs on' \
        '                dark=no' \
        '            fi' \
        '            printf '"'"'%s'"'"' "$opens" | grep -Eq '"'"'^https?://[A-Za-z0-9._~:/?#@!$&()*+,;=%-]{1,4080}$'"'"' || opens=""' \
        '            if [ "$opens" != "$outside" ]; then' \
        '                replaced="$other"' \
        '                gone="$away"' \
        '                other=""' \
        '                if [ -n "$opens" ]; then' \
        '                    # A folder of its own per outside browser: the one it replaces still runs on the last.' \
        '                    turn=$(( turn + 1 ))' \
        "                    away=/run/$SCREEN_UNIT/away-\$turn" \
        '                    rm -rf "$away"' \
        '                    mkdir -m 0700 "$away" "$away/profile"' \
        '                    { cat "$home/away.js"; printf '"'"'user_pref("browser.startup.homepage", "%s");\n'"'"' "$opens"; } > "$away/profile/user.js"' \
        "                    HOME=\"\$away\" $firefox --kiosk --no-remote --profile \"\$away/profile\" >/dev/null 2>&1 &" \
        '                    other=$!' \
        '                    # Its page painted before the one it replaces goes; those seconds come off the wait.' \
        '                    sleep 3 &' \
        '                    pause=$!' \
        '                    wait $pause' \
        '                    wait=$(( wait > 3 ? wait - 3 : 1 ))' \
        '                fi' \
        '                if [ -n "$replaced" ]; then' \
        '                    # Its profile goes only once it has ended; a stop of the unit meanwhile still ends it all.' \
        '                    kill "$replaced" 2>/dev/null' \
        '                    wait "$replaced" 2>/dev/null' \
        '                    rm -rf "$gone"' \
        '                fi' \
        '                outside="$opens"' \
        '            fi' \
        '        done' \
        '        ;;' \
        '    stop)' \
        '        # As the screen'"'"'s account, never root: only its own run arm, alive and named so in its command line.' \
        "        pid=\"\$(cat /run/$SCREEN_UNIT/run.pid 2>/dev/null || true)\"" \
        '        case "$pid" in ""|*[!0-9]*) exit 0 ;; esac' \
        '        ran="$(tr '"'"'\0'"'"' '"'"' '"'"' < "/proc/$pid/cmdline" 2>/dev/null || true)"' \
        "        case \"\$ran\" in *\" $SCREEN_SCRIPT run \") ;; *) exit 0 ;; esac" \
        '        kill -TERM "$pid" 2>/dev/null || exit 0' \
        '        for i in 1 2 3 4 5 6 7 8 9 10; do kill -0 "$pid" 2>/dev/null || exit 0; sleep 0.5; done' \
        '        ;;' \
        '    after)' \
        '        systemctl unmask --runtime --quiet ctrl-alt-del.target' \
        "        exec $chvt 1" \
        '        ;;' \
        'esac'
}

# The screen's unit: one compositor on a terminal of its own, through a login session of the screen's account (PAM),
# the getty there replaced, reading no input device, so no key or pointer reaches what it shows; started again a
# minute after it ended (Hohenheim not answering), and at every start of the machine while it is enabled. Its program
# runs with TERM and INT unblocked again (env --default-signal): cage blocks both, and a program keeps that mask. A
# stop asks the program to end first (the script's stop, as the screen's account: see screen_script): it runs in the
# login session's scope, which the unit's own TERM does not reach, and cage ends once its program has.
screen_unit() {
    local cage="$1" chvt="$2" env="$3"
    printf '%s\n' '# Written by hohenheim-helper screen-show; do not edit: what this machine shows on its own screen.' \
        '[Unit]' \
        'Description=Hohenheim: what this machine shows on its own screen' \
        'After=systemd-user-sessions.service network-online.target' \
        'Wants=network-online.target' \
        "Conflicts=getty@$SCREEN_TTY.service" \
        "After=getty@$SCREEN_TTY.service" \
        'StartLimitIntervalSec=0' \
        '' \
        '[Service]' \
        'Type=simple' \
        "User=$SCREEN_USER" \
        "PAMName=$SCREEN_UNIT" \
        "TTYPath=/dev/$SCREEN_TTY" \
        'TTYReset=yes' \
        'TTYVHangup=yes' \
        'TTYVTDisallocate=yes' \
        'StandardInput=tty-fail' \
        'StandardOutput=null' \
        'StandardError=journal' \
        "UtmpIdentifier=$SCREEN_TTY" \
        'UtmpMode=user' \
        "RuntimeDirectory=$SCREEN_UNIT" \
        'RuntimeDirectoryMode=0700' \
        'Environment=WLR_BACKENDS=drm' \
        'Environment=WLR_LIBINPUT_NO_DEVICES=1' \
        'Environment=MOZ_ENABLE_WAYLAND=1' \
        "Environment=HOME=/run/$SCREEN_UNIT" \
        "ExecStartPre=+$SCREEN_SCRIPT prepare" \
        "ExecStartPost=+$chvt ${SCREEN_TTY#tty}" \
        "ExecStart=$cage -d -- $env --default-signal=TERM,INT $SCREEN_SCRIPT run" \
        "ExecStop=$SCREEN_SCRIPT stop" \
        "ExecStopPost=+$SCREEN_SCRIPT after" \
        'Restart=always' \
        'RestartSec=60' \
        '' \
        '[Install]' \
        'WantedBy=multi-user.target'
}

# The empty profile's settings a page opens with: its address as the start page (so it is on no command line), no
# sound, nothing asked or shown at a first start, nothing restored, no updates. Popups keep Firefox's own blocking.
screen_profile() {
    printf '%s\n' '// Written by hohenheim-helper screen-show; do not edit.' \
        "user_pref(\"browser.startup.homepage\", \"$1\");" \
        'user_pref("browser.startup.page", 1);' \
        'user_pref("browser.startup.homepage_override.mstone", "ignore");' \
        'user_pref("startup.homepage_welcome_url", "");' \
        'user_pref("startup.homepage_welcome_url.additional", "");' \
        'user_pref("browser.aboutwelcome.enabled", false);' \
        'user_pref("browser.shell.checkDefaultBrowser", false);' \
        'user_pref("browser.sessionstore.resume_from_crash", false);' \
        'user_pref("datareporting.policy.dataSubmissionEnabled", false);' \
        'user_pref("toolkit.telemetry.reportingpolicy.firstRun", false);' \
        'user_pref("app.update.auto", false);' \
        'user_pref("media.volume_scale", "0.0");' \
        'user_pref("media.autoplay.default", 0);'
}

# --- a server serving its shared folders to computers (files-serve) -------------------------------------------------

# Whether $1 is "-" or a comma list of account names, each of SERVE_ACCOUNT_RULE.
serve_names() {
    local name
    [ "$1" != - ] || return 0
    case "$1" in ''|,*|*,|*,,*) return 1 ;; esac
    for name in ${1//,/ }; do
        [[ "$name" =~ $SERVE_ACCOUNT_RULE ]] || return 1
    done
}

# Whether $1 is "-" or a comma list of group numbers of the shared window.
serve_groups() {
    local group number='^[1-9][0-9]{0,4}$'
    [ "$1" != - ] || return 0
    case "$1" in ''|,*|*,|*,,*) return 1 ;; esac
    for group in ${1//,/ }; do
        [[ "$group" =~ $number ]] && [ "$group" -ge "$SHARED_GROUP_FIRST" ] && [ "$group" -le "$SHARED_GROUP_LAST" ] \
            || return 1
    done
}

# Reads the served state on stdin into SERVE_PORT, SERVE_ADDRESSES, SERVE_ACCOUNTS ("<name> <NT hash> <groups>"),
# SERVE_SHARES ("<name> <folder> <group> <readers> <writers>"), SERVE_NFS_PORT and SERVE_OPENED ("<name> <fsid> <read
# ranges> <write ranges>", a share opened by NFS, since 92), every line judged before anything changes. A line of
# another shape is refused naming its kind alone, never the line: an account's line holds its NT hash.
serve_parse() {
    local line kind hex='^[0-9a-f]{32}$' share='^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$' number='^[1-9][0-9]{0,4}$'
    local address='^([0-9]{1,3}\.){3}[0-9]{1,3}$|^[0-9a-fA-F:]{2,39}$' place='^/[A-Za-z0-9_./-]{1,4000}$'
    local fsid='^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
    local -a fields
    SERVE_PORT=""
    SERVE_ADDRESSES=()
    SERVE_ACCOUNTS=()
    SERVE_SHARES=()
    SERVE_NFS_PORT=""
    SERVE_OPENED=()
    while IFS= read -r line || [ -n "$line" ]; do
        read -r -a fields <<< "$line"
        [ ${#fields[@]} -gt 0 ] || continue
        kind="${fields[0]}"
        case "$kind" in
            port)
                [ ${#fields[@]} -eq 2 ] && [[ "${fields[1]}" =~ $number ]] && [ "${fields[1]}" -le 65535 ] \
                    || refuse "a port line of the served state is not one port; nothing was changed"
                SERVE_PORT="${fields[1]}"
                ;;
            address)
                [ ${#fields[@]} -eq 2 ] && [[ "${fields[1]}" =~ $address ]] \
                    || refuse "an address line of the served state is not one address; nothing was changed"
                SERVE_ADDRESSES+=("${fields[1]}")
                ;;
            account)
                [ ${#fields[@]} -eq 4 ] && [[ "${fields[1]}" =~ $SERVE_ACCOUNT_RULE ]] && [[ "${fields[2]}" =~ $hex ]] \
                    && serve_groups "${fields[3]}" \
                    || refuse "an account line of the served state is not <name> <NT hash> <groups>; nothing was changed"
                SERVE_ACCOUNTS+=("${fields[1]} ${fields[2]} ${fields[3]}")
                ;;
            share)
                [ ${#fields[@]} -eq 6 ] && [[ "${fields[1]}" =~ $share ]] && [[ "${fields[2]}" =~ $place ]] \
                    && serve_groups "${fields[3]}" && [ "${fields[3]}" != - ] && serve_names "${fields[4]}" \
                    && serve_names "${fields[5]}" \
                    || refuse "a share line of the served state is not <name> <folder> <group> <readers> <writers>; nothing was changed"
                SERVE_SHARES+=("${fields[1]} ${fields[2]} ${fields[3]} ${fields[4]} ${fields[5]}")
                ;;
            nfs)
                [ ${#fields[@]} -eq 2 ] && [[ "${fields[1]}" =~ $number ]] && [ "${fields[1]}" -le 65535 ] \
                    || refuse "an nfs line of the served state is not one port; nothing was changed"
                SERVE_NFS_PORT="${fields[1]}"
                ;;
            export)
                [ ${#fields[@]} -eq 5 ] && [[ "${fields[1]}" =~ $share ]] && [[ "${fields[2]}" =~ $fsid ]] \
                    && serve_ranges "${fields[3]}" && serve_ranges "${fields[4]}" \
                    && [ "${fields[3]}${fields[4]}" != -- ] \
                    || refuse "an export line of the served state is not <name> <fsid> <read ranges> <write ranges>; nothing was changed"
                SERVE_OPENED+=("${fields[1]} ${fields[2]} ${fields[3]} ${fields[4]}")
                ;;
            *) refuse "a line of the served state is of no kind it has; nothing was changed" ;;
        esac
    done
}

# Judges the parsed state whole before anything changes: names once each, every share's folder a shared folder of
# this machine carrying the share's group and named as the share, every reader and writer an account of the state, an
# account's groups those of the shares it writes, each group free or the one files-serve named, each account free or
# one files-serve made; a state serving shares names its port and an address; every folder opened by NFS a share of it,
# once. Sets SERVE_KEPT (the accounts' names) and SERVE_NEEDED (the groups an account is given), each space-separated
# between spaces, and SERVE_EXPORTS ("<name> <folder> <group> <fsid> <read ranges> <write ranges>").
serve_judge() {
    local entry name hash groups path group readers writers who listed named shares=" " writes=" " seen
    SERVE_KEPT=" "
    SERVE_NEEDED=" "
    for entry in ${SERVE_SHARES[@]+"${SERVE_SHARES[@]}"}; do
        read -r name path group readers writers <<< "$entry"
        case "$shares" in *" $name "*) refuse "two shares are named $name; nothing was changed" ;; esac
        shares="$shares$name "
        [ "${path##*/}" = "$name" ] || refuse "the share $name is not the folder '$path'; nothing was changed"
        pick_root "$path"
        volume "$path"
        [ "$BELOW" = "shared/$name" ] || refuse "'$path' is not a shared folder; nothing was changed"
        enter "$VOLUME_ROOT" "$BELOW"
        [ "$(stat -c %g .)" = "$group" ] || refuse "'$path' does not carry group $group; nothing was changed"
        cd /
        shared_group "$group"
        for who in ${readers//,/ } ${writers//,/ }; do
            [ "$who" != - ] || continue
            case " ${readers//,/ } " in
                *" $who "*) case " ${writers//,/ } " in *" $who "*) refuse "$who both reads and writes $name; nothing was changed" ;; esac ;;
            esac
        done
        [ "$writers" = - ] || for who in ${writers//,/ }; do writes="$writes$who:$group "; done
    done
    for entry in ${SERVE_ACCOUNTS[@]+"${SERVE_ACCOUNTS[@]}"}; do
        read -r name hash groups <<< "$entry"
        case "$SERVE_KEPT" in *" $name "*) refuse "two accounts are named $name; nothing was changed" ;; esac
        SERVE_KEPT="$SERVE_KEPT$name "
        [ "$groups" = - ] || for group in ${groups//,/ }; do
            case "$writes" in *" $name:$group "*) ;; *) refuse "$name is given group $group, which no share it writes carries; nothing was changed" ;; esac
            case "$SERVE_NEEDED" in *" $group "*) ;; *) SERVE_NEEDED="$SERVE_NEEDED$group " ;; esac
        done
        listed="$(getent passwd "$name" || true)"
        if [ -n "$listed" ]; then
            IFS=: read -r _ _ seen _ named _ <<< "$listed"
            [ "$named" = "$SERVE_MARK" ] && [ "$seen" -ge "$SERVE_UID_FIRST" ] && [ "$seen" -le "$SERVE_UID_LAST" ] \
                || refuse "$name is an account of this machine Hohenheim did not make; nothing was changed"
        fi
    done
    for entry in ${SERVE_SHARES[@]+"${SERVE_SHARES[@]}"}; do
        read -r name path group readers writers <<< "$entry"
        for who in ${readers//,/ } ${writers//,/ }; do
            [ "$who" != - ] || continue
            case "$SERVE_KEPT" in *" $who "*) ;; *) refuse "$who of the share $name is no account of the state; nothing was changed" ;; esac
        done
    done
    if [ ${#SERVE_SHARES[@]} -gt 0 ]; then
        [ -n "$SERVE_PORT" ] && [ ${#SERVE_ADDRESSES[@]} -gt 0 ] \
            || refuse "a state serving shares names no port or no address; nothing was changed"
    fi
    SERVE_EXPORTS=()
    shares=" "
    for entry in ${SERVE_OPENED[@]+"${SERVE_OPENED[@]}"}; do
        read -r who hash readers writers <<< "$entry"
        case "$shares" in *" $who "*) refuse "$who is opened by NFS twice; nothing was changed" ;; esac
        shares="$shares$who "
        listed=""
        for seen in ${SERVE_SHARES[@]+"${SERVE_SHARES[@]}"}; do
            read -r name path group _ <<< "$seen"
            [ "$name" != "$who" ] || listed="$name $path $group $hash $readers $writers"
        done
        [ -n "$listed" ] || refuse "$who is opened by NFS and is no share of the state; nothing was changed"
        SERVE_EXPORTS+=("$listed")
    done
    if [ -n "$SERVE_NFS_PORT" ]; then
        [ ${#SERVE_ADDRESSES[@]} -gt 0 ] || refuse "a state opening folders by NFS names no address; nothing was changed"
    elif [ ${#SERVE_EXPORTS[@]} -gt 0 ]; then
        refuse "a state opening folders by NFS names no port; nothing was changed"
    fi
}

# Prints Samba's settings of the parsed state, the file SERVE_CONF holds: nothing but its first line when it serves no
# share. Every share as design D2 measured it (EXPERIMENTS-d2): a new file rw-rw-r-- and a new folder rwxrwsr-x in its
# folder's group without inherit acls (E1) and without the archive bit's execute bit (map archive), Apple's streams as
# extended attributes (E3), no oplocks or leases so a client reads what an app on the server wrote at once (E4); SMB 3
# at least (E2), no NetBIOS, the port alone, bound to the served addresses alone. A share nobody may open is off.
serve_conf() {
    local entry name path group readers writers users
    printf '%s\n' "# Written by hohenheim-helper files-serve from Hohenheim's served state; do not edit, it is rewritten whole."
    [ ${#SERVE_SHARES[@]} -gt 0 ] || return 0
    printf '%s\n' '[global]' $'\tserver min protocol = SMB3_00' $'\tdisable netbios = yes' \
        $'\tsmb ports = '"$SERVE_PORT" $'\tinterfaces = '"${SERVE_ADDRESSES[*]}" $'\tbind interfaces only = yes' \
        $'\tmap to guest = Never' $'\trestrict anonymous = 2' $'\tload printers = no' $'\tprinting = bsd' \
        $'\tprintcap name = /dev/null' $'\tdisable spoolss = yes'
    for entry in "${SERVE_SHARES[@]}"; do
        read -r name path group readers writers <<< "$entry"
        users="$( { [ "$readers" = - ] || printf '%s\n' ${readers//,/ }; [ "$writers" = - ] || printf '%s\n' ${writers//,/ }; } | sort | tr '\n' ' ')"
        printf '%s\n' "[$name]" $'\tpath = '"$path"
        if [ -z "${users// /}" ]; then
            printf '%s\n' $'\tavailable = no'
        else
            printf '%s\n' $'\tvalid users = '"${users% }"
        fi
        printf '%s\n' $'\tread only = yes'
        [ "$writers" = - ] || printf '%s\n' $'\twrite list = '"${writers//,/ }"
        printf '%s\n' $'\tcreate mask = 0664' $'\tforce create mode = 0664' $'\tdirectory mask = 2775' \
            $'\tforce directory mode = 2775' $'\tinherit acls = no' $'\tmap archive = no' \
            $'\tvfs objects = catia fruit streams_xattr' $'\tfruit:metadata = stream' $'\tfruit:resource = stream' \
            $'\toplocks = no' $'\tlevel2 oplocks = no'
    done
}

# Makes this machine serve exactly the parsed, judged state: the shared folders' groups named, the accounts made (in
# SERVE_UID_FIRST..SERVE_UID_LAST, nologin, no home) and given their groups, their NT hashes imported by pdbedit from a
# file only root reads, removed at once; SERVE_CONF written and included by smb.conf's one line; smbd started or its
# settings reloaded (restarted when its port or addresses changed), or stopped with no share left; then every share
# whose accounts shrank, whose writers lost a writer or that went is closed, as a reload keeps a removed account's open
# session (E6), and every
# account and group files-serve made that the state no longer holds is removed. Prints "closed <share>" for each.
serve_write() {
    local entry name hash groups path group readers writers uid listed joined running=no line section="" who kept n
    local old_bind="" new_bind="" old_port="" users kept_groups program
    local -A before=()
    local -A after=()
    local -A wrote=()
    local -A writes=()
    if [ ${#SERVE_SHARES[@]} -eq 0 ] && [ ${#SERVE_ACCOUNTS[@]} -eq 0 ] && ! command -v smbd >/dev/null 2>&1; then
        return 0
    fi
    for program in smbd smbcontrol pdbedit testparm; do
        command -v "$program" >/dev/null 2>&1 \
            || refuse "$program is missing (packages samba and samba-common-bin: Install what is missing); nothing was changed"
    done
    exec 4>"$SERVE_LOCK" || refuse "the lock of serving shared folders cannot be opened; nothing was changed"
    flock -w 60 4 || refuse "another change of the served shared folders works on this machine now; nothing was changed"
    if [ -f "$SERVE_CONF" ]; then
        while IFS= read -r line; do
            case "$line" in
                \[*\]) section="${line#\[}"; section="${section%\]}"; [ "$section" = global ] || before["$section"]=" " ;;
                $'\tvalid users = '*) before["$section"]=" ${line#*= } " ;;
                $'\twrite list = '*) wrote["$section"]=" ${line#*= } " ;;
                $'\tinterfaces = '*) old_bind="${line#*= }" ;;
                $'\tsmb ports = '*) old_port="${line#*= }" ;;
            esac
        done < "$SERVE_CONF"
    fi
    new_bind="${SERVE_ADDRESSES[*]}"
    systemctl is-active --quiet smbd && running=yes
    for group in $SERVE_NEEDED; do
        getent group "$group" >/dev/null 2>&1 || groupadd -g "$group" "$SERVE_GROUP_PREFIX$group" \
            || refuse "the group $group could not be named for its accounts"
    done
    mkdir -p -m 0700 -- "$SERVE_IMPORTS" && chmod 0700 -- "$SERVE_IMPORTS" \
        || refuse "the folder of the accounts' import could not be made"
    SERVE_IMPORT="$(mktemp -- "$SERVE_IMPORTS/import.XXXXXX")" || refuse "the accounts' import could not be made"
    trap 'rm -f -- "$SERVE_IMPORT"' EXIT
    listed="$(getent passwd | awk -F: -v a="$SERVE_UID_FIRST" -v b="$SERVE_UID_LAST" '$3 >= a && $3 <= b { print $3 }' | tr '\n' ' ')"
    for entry in ${SERVE_ACCOUNTS[@]+"${SERVE_ACCOUNTS[@]}"}; do
        read -r name hash groups <<< "$entry"
        if ! getent passwd "$name" >/dev/null 2>&1; then
            uid=""
            for ((n = SERVE_UID_FIRST; n <= SERVE_UID_LAST; n++)); do
                case " $listed " in *" $n "*) continue ;; esac
                uid="$n"
                break
            done
            [ -n "$uid" ] || refuse "every number of $SERVE_UID_FIRST..$SERVE_UID_LAST is held on this machine"
            listed="$listed $uid"
            useradd --no-create-home --no-user-group --gid users --home-dir /nonexistent --shell /usr/sbin/nologin \
                --comment "$SERVE_MARK" --uid "$uid" "$name" >/dev/null 2>&1 || refuse "the account $name could not be made"
        fi
        joined=""
        [ "$groups" = - ] || for group in ${groups//,/ }; do joined="${joined:+$joined,}$SERVE_GROUP_PREFIX$group"; done
        usermod -G "$joined" "$name" >/dev/null 2>&1 || refuse "the groups of $name could not be given"
        uid="$(getent passwd "$name" | cut -d: -f3)"
        # The time of the password's last change is now: one of 0 makes Samba refuse the sign-in as a password that
        # must be changed first (NT_STATUS_PASSWORD_MUST_CHANGE, measured on Daystrom 2026-12-15).
        printf '%s:%s:XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX:%s:[U          ]:LCT-%08X:\n' "$name" "$uid" "${hash^^}" \
            "$(date +%s)" >> "$SERVE_IMPORT"
    done
    if [ -s "$SERVE_IMPORT" ]; then
        pdbedit -i "smbpasswd:$SERVE_IMPORT" >/dev/null 2>&1 \
            || { rm -f -- "$SERVE_IMPORT"; refuse "Samba did not take the accounts' passwords"; }
    fi
    rm -f -- "$SERVE_IMPORT"
    replace_file "$SERVE_CONF" "$(serve_conf)"$'\n' 0644
    # Samba's own file holds the include alone (since 46): Debian's, or one a helper before 46 appended the include to,
    # is replaced whole, the first one replaced kept beside it once, less the two lines such a helper appended, so what
    # is kept is the packaged file. smbd takes it by the reload or restart below, so a server serving on an older
    # helper is put right by its first write without a restart of its own.
    if [ "$(cat -- "$SERVE_SMB_CONF" 2>/dev/null)" != "$SERVE_SMB_TEXT" ]; then
        if [ -f "$SERVE_SMB_CONF" ] && [ ! -e "$SERVE_PACKAGED" ]; then
            replace_file "$SERVE_PACKAGED" "$(grep -vxF -e "$SERVE_INCLUDE" \
                -e "# Hohenheim's served shared folders (hohenheim-helper files-serve)" -- "$SERVE_SMB_CONF" \
                || true)"$'\n' 0644
        fi
        replace_file "$SERVE_SMB_CONF" "$SERVE_SMB_TEXT"$'\n' 0644
    fi
    for entry in ${SERVE_SHARES[@]+"${SERVE_SHARES[@]}"}; do
        read -r name path group readers writers <<< "$entry"
        after["$name"]=" ${readers//,/ } ${writers//,/ } "
        writes["$name"]=" ${writers//,/ } "
    done
    if [ ${#SERVE_SHARES[@]} -gt 0 ]; then
        systemctl disable --now --quiet nmbd >/dev/null 2>&1 || true
        # Masked by programs-install until this first write: from here smbd runs with what was just written.
        systemctl unmask --quiet smbd >/dev/null 2>&1 || refuse "smbd could not be let start"
        systemctl enable --quiet smbd >/dev/null 2>&1 || true
        if [ "$running" = yes ] && [ "$old_bind" = "$new_bind" ] && [ "$old_port" = "$SERVE_PORT" ]; then
            smbcontrol smbd reload-config >/dev/null 2>&1 || refuse "smbd did not take its new settings"
        else
            systemctl restart smbd >/dev/null 2>&1 || refuse "smbd did not start with its new settings"
        fi
    else
        systemctl disable --now --quiet smbd nmbd >/dev/null 2>&1 || true
    fi
    for name in "${!before[@]}"; do
        users="${after[$name]:-}"
        if [ -n "$users" ]; then
            kept=yes
            # A writer that only reads now is taken something too: its open session keeps writing until it ends
            # (measured on Daystrom 2026-12-15).
            for who in ${before[$name]}; do
                case "$users" in *" $who "*) ;; *) kept=no ;; esac
            done
            for who in ${wrote[$name]:-}; do
                case "${writes[$name]:-}" in *" $who "*) ;; *) kept=no ;; esac
            done
            [ "$kept" = no ] || continue
        fi
        if [ "$running" = yes ] && systemctl is-active --quiet smbd; then
            smbcontrol smbd close-share "$name" >/dev/null 2>&1 || refuse "the share $name was not closed"
        fi
        printf 'closed %s\n' "$name"
    done
    while IFS=: read -r name _ uid _ listed _; do
        [ -n "$name" ] && [ "$listed" = "$SERVE_MARK" ] && [ "$uid" -ge "$SERVE_UID_FIRST" ] \
            && [ "$uid" -le "$SERVE_UID_LAST" ] || continue
        case "$SERVE_KEPT" in *" $name "*) continue ;; esac
        pdbedit -x -u "$name" >/dev/null 2>&1 || true
        userdel "$name" >/dev/null 2>&1 || refuse "the account $name could not be removed"
    done <<< "$(getent passwd)"
    kept_groups="$SERVE_NEEDED"
    while IFS=: read -r name _ group _; do
        case "$name" in "$SERVE_GROUP_PREFIX"*) ;; *) continue ;; esac
        [ "$name" = "$SERVE_GROUP_PREFIX$group" ] || continue
        case "$kept_groups" in *" $group "*) continue ;; esac
        groupdel "$name" >/dev/null 2>&1 || refuse "the group $group could not be given back"
    done <<< "$(getent group)"
}

# Prints what is in force: whether smbd runs, every account files-serve made that Samba knows ("account <name> <uid>
# <groups>"), and while smbd runs the port, the addresses it is bound to and every share of SERVE_CONF as Samba's own
# testparm reads its settings ("share <name> <folder> <group> <readers> <writers>", a share that is off with neither).
# Whether smbd runs or not, what is in force that files-serve did not write is named (since 46): Samba's own file when
# it is not SERVE_SMB_TEXT ("foreign <file>"), and every section testparm reads that SERVE_CONF does not hold
# ("foreign [<section>]"). Never an NT hash.
serve_read() {
    local name uid listed groups line ours=" " known running=no
    if ! command -v smbd >/dev/null 2>&1; then
        printf 'smbd absent\n'
        return 0
    fi
    systemctl is-active --quiet smbd && running=yes
    if [ "$running" = yes ]; then printf 'smbd running\n'; else printf 'smbd stopped\n'; fi
    known=" $(pdbedit -L 2>/dev/null | cut -d: -f1 | tr '\n' ' ') "
    while IFS=: read -r name _ uid _ listed _; do
        [ -n "$name" ] && [ "$listed" = "$SERVE_MARK" ] && [ "$uid" -ge "$SERVE_UID_FIRST" ] \
            && [ "$uid" -le "$SERVE_UID_LAST" ] || continue
        case "$known" in *" $name "*) ;; *) continue ;; esac
        groups="$(getent group | awk -F: -v p="$SERVE_GROUP_PREFIX" -v n="$name" \
            'index($1, p) == 1 && $1 == p $3 && index("," $4 ",", "," n ",") { print $3 }' | sort -n | tr '\n' ',')"
        groups="${groups%,}"
        printf 'account %s %s %s\n' "$name" "$uid" "${groups:--}"
    done <<< "$(getent passwd)"
    [ "$(cat -- "$SERVE_SMB_CONF" 2>/dev/null)" = "$SERVE_SMB_TEXT" ] || printf 'foreign %s\n' "$SERVE_SMB_CONF"
    [ ! -f "$SERVE_CONF" ] || ours=" $(sed -n 's/^\[\(.*\)\]$/\1/p' "$SERVE_CONF" | tr '\n' ' ') "
    while IFS='|' read -r kind name path users writers available; do
        case "$kind" in
            G)
                [ "$running" = yes ] && [ -f "$SERVE_CONF" ] || continue
                printf 'port %s\n' "$name"
                [ "$users" != Yes ] || for line in $path; do printf 'address %s\n' "$line"; done
                ;;
            S)
                case "$ours" in *" $name "*) ;; *) printf 'foreign [%s]\n' "$name"; continue ;; esac
                [ "$running" = yes ] || continue
                groups="$(stat -c %g -- "$path" 2>/dev/null || printf '%s' -)"
                if [ "$available" = No ]; then
                    printf 'share %s %s %s - -\n' "$name" "$path" "$groups"
                    continue
                fi
                listed=""
                for line in $users; do
                    case " $writers " in *" $line "*) ;; *) listed="${listed:+$listed,}$line" ;; esac
                done
                writers="$(printf '%s\n' $writers | sort | tr '\n' ',')"
                writers="${writers%,}"
                listed="$(printf '%s\n' ${listed//,/ } | sort | tr '\n' ',')"
                listed="${listed%,}"
                printf 'share %s %s %s %s %s\n' "$name" "$path" "$groups" "${listed:--}" "${writers:--}"
                ;;
        esac
    done <<< "$(testparm -s 2>/dev/null | awk '
        function flush() { if (s == "global") print "G|" port "|" ifs "|" bio; else if (s != "") print "S|" s "|" p "|" v "|" w "|" a }
        /^\[.*\]$/ { flush(); s = substr($0, 2, length($0) - 2); p = ""; v = ""; w = ""; a = "Yes"; next }
        { line = $0; sub(/^[ \t]+/, "", line); k = line; sub(/ = .*/, "", k); val = line; if (!sub(/^[^=]*= /, "", val)) val = ""
          if (s == "global") { if (k == "smb ports") port = val; if (k == "interfaces") ifs = val; if (k == "bind interfaces only") bio = val }
          else { if (k == "path") p = val; if (k == "valid users") v = val; if (k == "write list") w = val; if (k == "available") a = val } }
        END { flush() }')"
}

# --- a server opening its shared folders by NFS (files-serve since 92) ----------------------------------------------
# AIDEV-NOTE: measured on Daystrom 2027-01-02 (Debian 13, kernel 6.12, nfs-utils 2.8.3): with NFS 4.2 alone a new file
# is rw-rw-r-- whatever the computer's umask, as its default ACL is applied here (NFS 4.0, 4.1 and 3 apply the umask at
# the computer, so the folder's group could not change it); every writer lands as FILES_USER in the folder's group.

# Whether $1 is "-" or a comma list of IPv4 addresses and blocks, none wider than a /8.
serve_ranges() {
    local range octet='(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])'
    [ "$1" != - ] || return 0
    case "$1" in ''|,*|*,|*,,*) return 1 ;; esac
    for range in ${1//,/ }; do
        [[ "$range" =~ ^($octet\.){3}$octet(/(8|9|[12][0-9]|3[0-2]))?$ ]] || return 1
    done
}

# Prints, one per line, what of this machine's NFS server Hohenheim did not write: a file exporting a folder, or the
# server itself while it runs without Hohenheim's settings.
nfs_foreign() {
    local file
    while IFS= read -r file; do
        [ -n "$file" ] && [ "$file" != "$NFS_EXPORTS" ] || continue
        ! grep -qsE '^[[:space:]]*[^#[:space:]]' -- "$file" || printf '%s\n' "$file"
    done <<< "$(printf '%s\n' /etc/exports; find /etc/exports.d -maxdepth 1 -name '*.exports' 2>/dev/null)"
    [ -f "$NFS_CONF" ] || ! systemctl is-active --quiet nfs-server || printf 'nfs-server\n'
}

# Keeps nfsd, which its package starts at once on every address, from running before files-serve's first write, and
# rpcbind (port 111), which NFS 4 never asks, from opening where this install is what brings it along. Returns 1 where
# that cannot be made sure.
nfs_install_closed() {
    systemctl mask --quiet nfs-server.service >/dev/null 2>&1 || return 1
    command -v mount.nfs >/dev/null 2>&1 && return 0
    mkdir -p -m 0755 -- "$PROGRAMS_INSTALLED" && : > "$PROGRAMS_INSTALLED/nfs-common" || return 1
    [ "$(rpcbind_units)" != absent ] || [ -z "$(rpcbind_close served)" ]
}

# Closes rpcbind before nfsd first starts, where nothing of this machine needs it (rpcbind_kept), and has Hohenheim's
# record say it is closed for this too, so taking the machine's Kerberos away does not open it again.
nfs_rpcbind_close() {
    remote_lock kerberos "$REMOTE_LOCK_WAIT" "this machine's Kerberos"
    if [ -f "$RPCBIND_CLOSED" ]; then
        replace_file "$RPCBIND_CLOSED" $'served\n' 0644
    elif [ -z "$(rpcbind_kept)" ]; then
        rpcbind_close served >/dev/null
    fi
    exec 8>&-
}

# Prints nfsd's settings for the parsed state: NFS 4.2 alone, on the served addresses alone. vers2 is named because
# rpc.mountd else answers the mount protocol of NFS 2 on ports of its own.
nfs_conf() {
    local address hosts=""
    for address in "${SERVE_ADDRESSES[@]}"; do hosts="${hosts:+$hosts,}$address"; done
    printf '%s\n' "# Written by hohenheim-helper files-serve; do not edit, it is rewritten whole." \
        '[nfsd]' "host=$hosts" "port=$SERVE_NFS_PORT" 'udp=n' 'vers2=n' 'vers3=n' 'vers4=y' 'vers4.0=n' 'vers4.1=n' \
        'vers4.2=y' '[mountd]' 'cache-use-ipaddr=y'
}

# Prints the exports of the parsed state: a line per folder, each range once with what it may, the narrowest block
# first, as of two blocks holding a computer nfsd takes the first.
nfs_exports() {
    local entry name path group fsid ro rw range line
    printf '%s\n' "# Written by hohenheim-helper files-serve from Hohenheim's served state; do not edit, it is rewritten whole."
    for entry in ${SERVE_EXPORTS[@]+"${SERVE_EXPORTS[@]}"}; do
        read -r name path group fsid ro rw <<< "$entry"
        line="$path"
        while read -r _ range entry; do
            [ -n "$range" ] || continue
            line="$line $range($entry,sync,no_subtree_check,all_squash,anonuid=$FILES_UID,anongid=$group,sec=sys,fsid=$fsid)"
        done <<< "$( { [ "$rw" = - ] || printf '%s rw\n' ${rw//,/ }; [ "$ro" = - ] || printf '%s ro\n' ${ro//,/ }; } \
            | awk '{ n = split($1, block, "/"); print (n > 1 ? block[2] : 32), $0 }' | sort -k1,1nr -k2,2)"
        printf '%s\n' "$line"
    done
}

# Prints nfs-server's drop-in of the name nfs-utils' own generator writes, which this one stands in for: the folders'
# mounts are waited for at boot, but one that is away keeps nfsd from nothing, and a pool that closes stops no nfsd
# (the generator's RequiresMountsFor does both).
nfs_order() {
    local entry path
    printf '%s\n' "# Written by hohenheim-helper files-serve; do not edit, it is rewritten whole." '[Unit]'
    for entry in ${SERVE_EXPORTS[@]+"${SERVE_EXPORTS[@]}"}; do
        read -r _ path _ <<< "$entry"
        printf 'WantsMountsFor=%s\n' "$path"
    done
}

# Prints each address nfsd listens on at port $1, :: for every one of IPv6, as the kernel lists its listeners.
nfs_listens() {
    local at state port
    port="$(printf '%04X' "$1")"
    while read -r _ at _ state _; do
        [ "$state" = 0A ] && [ "${at##*:}" = "$port" ] || continue
        at="${at%%:*}"
        if [ ${#at} -gt 8 ]; then
            printf '::\n'
        else
            printf '%d.%d.%d.%d\n' "0x${at:6:2}" "0x${at:4:2}" "0x${at:2:2}" "0x${at:0:2}"
        fi
    done <<< "$(cat /proc/net/tcp /proc/net/tcp6 2>/dev/null)" | sort -u
}

# Prints the versions nfsd answers that it is not to, as it says them now: every one but 4 and 4.2.
nfs_other_versions() {
    tr ' ' '\n' < "$NFSD/versions" 2>/dev/null | sed -n 's/^+//p' | grep -vxE '4|4\.2' | tr '\n' ' ' || true
}

# Whether nfsd runs exactly as nfs_conf says: its version alone, on the served addresses alone.
nfs_as_set() {
    systemctl is-active --quiet nfs-server && [ -z "$(nfs_other_versions)" ] \
        && [ "$(nfs_listens "$SERVE_NFS_PORT")" = "$(printf '%s\n' "${SERVE_ADDRESSES[@]}" | sort -u)" ]
}

# Has nfsd give up every file and lease computers hold in the file system the folder $1 lies on, so nothing of an
# opening taken away waits on a computer that may not answer any more; one still opened there opens its files again.
nfs_give_up() {
    local mount
    mount="$(findmnt -n -o TARGET --target "$1" 2>/dev/null | tail -n 1)"
    [ -z "$mount" ] || [ ! -e "$NFSD/unlock_filesystem" ] || printf '%s\n' "$mount" > "$NFSD/unlock_filesystem" || true
}

# Makes this machine open exactly the parsed, judged exports by NFS: what Hohenheim did not write is refused by name
# and left as it is; nfsd starts with the settings written here, or takes the exports as they are now while it runs so
# (it is never restarted for them: a restart has every computer wait out its grace period); what an opening gave that
# the new state does not is given up at once. A state that names the port and no folder (every opened one lies on a pool
# that is closed) keeps nfsd answering, so a computer is told its folder is not there instead of waiting for it; one
# without the port stops nfsd and its files go.
# AIDEV-NOTE: run in a subshell whose status is asked, so nothing here leans on errexit: every step says its refusal.
nfs_write() {
    local before="" text="" order changed="" path range mode gone="" said foreign failed=""
    [ -n "$SERVE_NFS_PORT" ] || [ -f "$NFS_CONF" ] || return 0
    exec 4>"$SERVE_LOCK" || refuse "the lock of serving shared folders cannot be opened; nothing was changed"
    flock -w 60 4 || refuse "another change of the served shared folders works on this machine now; nothing was changed"
    command -v exportfs >/dev/null 2>&1 \
        || refuse "exportfs is missing (package nfs-kernel-server: Install what is missing); nothing was changed"
    [ ! -f "$NFS_EXPORTS" ] || before="$(cat -- "$NFS_EXPORTS")"
    if [ -n "$SERVE_NFS_PORT" ]; then
        foreign="$(nfs_foreign | tr '\n' ' ')"
        [ -z "$foreign" ] || refuse "this machine's NFS server is not Hohenheim's (${foreign% }); nothing was changed"
        files_account
        text="$(nfs_exports)"
        order="$(nfs_order)"
        mkdir -p -- "${NFS_CONF%/*}" "${NFS_EXPORTS%/*}" "${NFS_ORDER%/*}" || refuse "the folders of nfsd's settings cannot be made"
        if [ "$(cat -- "$NFS_CONF" 2>/dev/null)" != "$(nfs_conf)" ]; then
            replace_file "$NFS_CONF" "$(nfs_conf)"$'\n' 0644
            changed=yes
        fi
        if [ "$(cat -- "$NFS_ORDER" 2>/dev/null)" != "$order" ]; then
            replace_file "$NFS_ORDER" "$order"$'\n' 0644
            systemctl daemon-reload || refuse "systemd did not read nfs-server's settings"
        fi
    fi
    [ "$before" = "$text" ] || replace_file "$NFS_EXPORTS" "${text:+$text$'\n'}" 0644
    if [ -z "$changed" ] && [ -n "$text" ] && nfs_as_set; then
        said="$(exportfs -ra 2>&1)" || failed="nfsd did not take the folders opened now: ${said##*$'\n'}"
    elif [ -n "$text" ]; then
        nfs_rpcbind_close
        systemctl unmask --quiet nfs-server.service >/dev/null 2>&1 || refuse "nfsd could not be let start"
        systemctl enable --quiet nfs-server.service >/dev/null 2>&1 || true
        systemctl restart nfs-server.service >/dev/null 2>&1 && nfs_as_set \
            || failed="nfsd did not start with its settings"
    elif systemctl is-active --quiet nfs-server; then
        exportfs -ra >/dev/null 2>&1 || true
    fi
    while read -r path range mode; do
        [ -n "$path" ] || continue
        case "$gone" in *" $path "*) continue ;; esac
        grep -qxE "$(printf '%s %s (%s|rw)' "${path//./\\.}" "${range//./\\.}" "$mode")" \
            <<< "$(nfs_exported <<< "$text")" && continue
        gone="$gone $path "
        nfs_give_up "$path"
    done <<< "$(nfs_exported <<< "$before")"
    # Said only now: a folder nfsd does not take never keeps another's computers in what was taken from them.
    [ -z "$failed" ] || refuse "$failed"
    if [ -z "$text" ]; then
        systemctl disable --now --quiet nfs-server.service >/dev/null 2>&1 || true
        ! systemctl is-active --quiet nfs-server || refuse "nfsd did not stop"
        systemctl mask --quiet nfs-server.service >/dev/null 2>&1 || true
        rm -f -- "$NFS_EXPORTS" "$NFS_CONF" "$NFS_ORDER"
        systemctl daemon-reload || true
    fi
}

# Prints "<folder> <range> ro|rw" for every range of the exports on stdin.
nfs_exported() {
    awk '!/^#/ { for (i = 2; i <= NF; i++) { split($i, client, "("); print $1, client[1], substr(client[2], 1, 2) } }'
}

# Prints what is in force of the folders opened by NFS, nothing on a machine where Hohenheim opens none: whether nfsd
# runs, its port and the addresses it listens on, every folder as rpc.mountd answers for it ("export <name> <folder>
# <group> <fsid> <read ranges> <write ranges>", a group "-" where not every writer lands in it), what is in force that
# files-serve did not write ("nfs-foreign ..."), each computer connected now ("nfs-client <address> <since> <its name>
# <folders it opened in the last half hour>"), and each folder on a join that forgets what computers hold of it
# ("forgets <name>", a join mounted before 92).
nfs_read() {
    local port running=no line path ranges group fsid info address since name opened point
    [ -f "$NFS_CONF" ] || return 0
    systemctl is-active --quiet nfs-server && running=yes
    if [ "$running" = yes ]; then printf 'nfsd running\n'; else printf 'nfsd stopped\n'; fi
    while IFS= read -r line; do [ -z "$line" ] || printf 'nfs-foreign %s\n' "$line"; done <<< "$(nfs_foreign)"
    [ "$running" = yes ] || return 0
    line="$(nfs_other_versions)"
    [ -z "$line" ] || printf 'nfs-foreign NFS %s\n' "${line% }"
    port="$(sed -n 's/^port=//p' "$NFS_CONF")"
    printf 'nfs %s\n' "$port"
    while IFS= read -r line; do [ -z "$line" ] || printf 'nfs-address %s\n' "$line"; done <<< "$(nfs_listens "$port")"
    awk -F'\t' '{
            path = $1; at = index($2, "("); range = substr($2, 1, at - 1); options = "," substr($2, at + 1); sub(/\)$/, ",", options)
            group = "-"; fsid = "-"
            if (options ~ /,all_squash,/ && match(options, /,anongid=[0-9]+,/)) group = substr(options, RSTART + 9, RLENGTH - 10)
            if (match(options, /,fsid=[0-9a-f-]+,/)) fsid = substr(options, RSTART + 6, RLENGTH - 7)
            if (!(path in groups)) { order[++count] = path; groups[path] = group; ids[path] = fsid }
            if (groups[path] != group) groups[path] = "-"
            if (options ~ /^,rw,/) writes[path] = writes[path] "," range; else reads[path] = reads[path] "," range
        }
        END { for (i = 1; i <= count; i++) { path = order[i]; name = path; sub(/.*\//, "", name)
            print "export", name, path, groups[path], ids[path], (reads[path] == "" ? "-" : substr(reads[path], 2)),
                (writes[path] == "" ? "-" : substr(writes[path], 2)) } }' "$NFS_ETAB" 2>/dev/null || true
    while IFS= read -r info; do
        [ -n "$info" ] || continue
        address="$(sed -n 's/^address: "\(.*\):[0-9]*"$/\1/p' "$info" 2>/dev/null)" || continue
        [ -n "$address" ] || continue
        since="$(stat -c %Y -- "${info%/info}" 2>/dev/null)" || continue
        name="$(sed -n 's/^name: ".* \([A-Za-z0-9][A-Za-z0-9._-]*\)"$/\1/p' "$info" 2>/dev/null)" || name=""
        opened="$(awk -v who="\$$address(" '$1 != "#" && index($2, who) == 1 && $1 ~ /\/shared\/[^\/]+$/ { sub(/.*\//, "", $1); print $1 }' \
            /proc/net/rpc/nfsd.export/content 2>/dev/null | sort -u | tr '\n' ',')"
        opened="${opened%,}"
        printf 'nfs-client %s %s %s %s\n' "$address" "$since" "${name:--}" "${opened:--}"
    done <<< "$(find "$NFSD/clients" -mindepth 2 -maxdepth 2 -name info 2>/dev/null)"
    while read -r path _; do
        [ -n "$path" ] || continue
        point="$(findmnt -n -o TARGET,FSTYPE --target "$path" 2>/dev/null | awk '$2 == "fuse.mergerfs" { print $1 }')"
        [ -n "$point" ] || continue
        [ "$(getfattr --only-values -n user.mergerfs.never-forget-nodes -- "$point/.mergerfs" 2>/dev/null)" = true ] \
            || printf 'forgets %s\n' "${path##*/}"
    done <<< "$(nfs_exported < "$NFS_EXPORTS" | sort -u -k1,1)"
}

# Whether nfsd holds anything below the mount point $1: a folder it looked up there, or a file a computer has open.
nfs_holds() {
    [ -e "$NFSD/unlock_filesystem" ] && grep -qsF -- "$1/" /proc/net/rpc/nfsd.export/content
}

# Unmounts the mount point $1 where nfsd holds something below it, once nfsd let go of that; nothing where it holds
# nothing, or where the mount stays in use all the same, which the caller's own unmount then says.
# AIDEV-NOTE: measured on Daystrom 2027-01-02: "exportfs -f" has nfsd drop what it looked up only when the second is
# another than the one of the flush before it (else at its own cleaning, up to half a minute later), and the revoked
# files of computers keep their folder until then too; so each try waits into a new second, and flushes once. A
# computer that still asks for the folder has nfsd look it up again, hence the tries.
nfs_leaves() {
    local try
    for try in 1 2 3 4; do
        nfs_holds "$1" || return 0
        sleep 1.1
        printf '%s\n' "$1" > "$NFSD/unlock_filesystem" || true
        exportfs -f >/dev/null 2>&1 || true
        ! umount -c -- "$1" 2>/dev/null || return 0
    done
}

# A storage root in a loop file (loop-direct, since 76): where the kernel says of each loop device whether it reads and
# writes its file directly, and the arm's words (LoopDirectIo, bound by PrivilegedHelperDriftTest).
LOOP_BLOCKS=/sys/block
LOOP_NONE=none
LOOP_DIRECT=direct
LOOP_SWITCHED=switched
LOOP_REFUSED=refused
LOOP_UNKNOWN=unknown
LOOP_WHY='why '

# Prints 1 while loop device $1 reads and writes its file directly, 0 while it goes through the page cache, nothing
# where the kernel does not say.
loop_dio() {
    cat -- "$LOOP_BLOCKS/${1#/dev/}/loop/dio" 2>/dev/null || true
}

# Puts the loop device under the storage root $1 on direct I/O and says "<word> <device|-> <root>": what the mount
# table names as the root's own source decides, and only a whole /dev/loop<N> is ever touched. A refusal is followed by
# LOOP_WHY and what losetup said, and leaves the device as it was.
loop_direct() {
    local root="$1" source said
    source="$(findmnt -n -v -o SOURCE --target "$root" 2>/dev/null | tail -n 1 || true)"
    if [[ ! "$source" =~ ^/dev/loop[0-9]+$ ]]; then
        if [ -z "$source" ] && [ -d "$root" ]; then
            printf '%s - %s\n' "$LOOP_UNKNOWN" "$root"
        else
            printf '%s - %s\n' "$LOOP_NONE" "$root"
        fi
        return 0
    fi
    case "$(loop_dio "$source")" in
        1) printf '%s %s %s\n' "$LOOP_DIRECT" "$source" "$root"; return 0 ;;
        0) ;;
        *) printf '%s %s %s\n' "$LOOP_UNKNOWN" "$source" "$root"; return 0 ;;
    esac
    said="$(losetup --direct-io=on "$source" 2>&1)" || true
    case "$(loop_dio "$source")" in
        1) printf '%s %s %s\n' "$LOOP_SWITCHED" "$source" "$root" ;;
        0)
            printf '%s %s %s\n' "$LOOP_REFUSED" "$source" "$root"
            said="${said##*$'\n'}"
            printf '%s%s\n' "$LOOP_WHY" "${said#losetup: }"
            ;;
        *) printf '%s %s %s\n' "$LOOP_UNKNOWN" "$source" "$root" ;;
    esac
}

# A graphics card's speed (card-speed, since 62). Where the kernel lists the machine's PCI devices, the file a card's
# driver takes its performance level in, the drivers whose file Hohenheim writes and the only levels it writes
# (CardSpeed.PCI, LEVEL_FILE, DRIVERS and LEVELS, bound by PrivilegedHelperDriftTest).
CARD_PCI=/sys/bus/pci/devices
CARD_LEVEL_FILE=power_dpm_force_performance_level
CARD_DRIVERS='amdgpu'
CARD_LEVELS='auto low'

# A virtual machine's firmware variables (machine-firmware, since 64): where Incus mounts its pools, each holding its
# machines' folders below virtual-machines/, and the words the arm prints (PrivilegedHelper.INCUS_POOLS,
# MachineFirmware.SAID and NONE, bound by PrivilegedHelperDriftTest).
MACHINE_POOLS=/var/lib/incus/storage-pools
MACHINE_SAID='firmware '
MACHINE_NONE=none

# An in-place restore's swap of a machine's images (guest-swap, since 66): the instance names of a controller
# (ControllerScope), the stand-in's suffix (NativeSnapshotSupport.STAND_IN_SUFFIX), the Incus project that names a
# custom volume's folder (IncusStores.PROJECT), the files a machine's archive carries (NativeSnapshotSupport: its image,
# the link to its firmware variables and the names that file has (MachineFirmware), each TPM's state and the device
# names its folder takes), the part's suffix and the words (GuestSwap), all bound by PrivilegedHelperDriftTest.
SWAP_GUEST='^hohenheim-[a-z0-9]{8}-instance-[0-9]+$'
SWAP_STAND_IN=-restoring
SWAP_PROJECT=default
SWAP_IMAGE=root.img
SWAP_VARIABLES=qemu.nvram
SWAP_VARIABLES_FILE='^OVMF_VARS[A-Za-z0-9._-]*\.fd$'
SWAP_TPM_STATE=tpm2-00.permall
SWAP_PART=.hohenheim-part
SWAP_SAID='swap '
SWAP_REFLINK=reflink
SWAP_REFRESH=refresh
SWAP_WRITTEN=written
SWAP_SUBVOLUME=subvolume
SWAP_DROPPED=dropped
SWAP_TPM_DEVICE='[A-Za-z0-9][A-Za-z0-9_-]{0,62}'
SWAP_ROOM=room
SWAP_RETURNED=returned
SWAP_HELD=held

verb="${1:-}"
[ -n "$verb" ] || usage
shift
case "$verb" in
    volume-*) [ $# -eq 0 ] || pick_root "$1" ;;
    # Its functions judge each outcome themselves, and read /proc by a glob.
    updates-*) set +e +f +o pipefail ;;
esac

case "$verb" in
    volume-create)
        [ $# -eq 1 ] || usage
        volume "$1"
        rel="$BELOW"
        if on_zfs; then
            zfs_dataset "$rel"
            zfs list -H -o name "$DS" >/dev/null 2>&1 || zfs create -p "$DS"
            exit 0
        fi
        enter "$VOLUME_ROOT" ""
        ensure_dir "${rel%/*}"
        enter "$VOLUME_ROOT" "${rel%/*}"
        leaf="${rel##*/}"
        [ ! -L "$leaf" ] || refuse "'$leaf' is a symlink"
        if on_join; then
            ensure_dir "$leaf"
            exit 0
        fi
        if on_xfs; then
            # A folder whose walk finished is not walked again (since 63): what is made in it gets its project by itself.
            ensure_dir "$leaf"
            xfs_project_of "./$leaf"
            if xfs_walked "$leaf"; then
                exit 0
            fi
            xfs_walk "$leaf"
            exit 0
        fi
        btrfs subvolume show "./$leaf" >/dev/null 2>&1 || btrfs subvolume create "./$leaf"
        ;;
    volume-quota)
        [ $# -eq 2 ] || usage
        volume "$1"
        rel="$BELOW"
        case "$2" in
            none) ;;
            ''|*[!0-9]*) refuse "'$2' is not a byte count or none" ;;
        esac
        # Quotas switched on there would count every file the drive came with first.
        [ -z "$PLACES_ROOT" ] || refuse "a folder on one drive of a pool takes no size limit"
        if on_zfs; then
            zfs_dataset "$rel"
            zfs set refquota="$2" "$DS"
            exit 0
        fi
        if on_xfs; then
            enter "$VOLUME_ROOT" "$rel"
            xfs_project_of .
            { [ -n "$PROJ" ] && [ "$PROJ" != 0 ]; } || refuse "'$1' has no project id"
            limit="$2"
            [ "$limit" != none ] || limit=0
            xfs_quota -x -c "limit -p bhard=$limit $PROJ" "$VOLUME_ROOT"
            exit 0
        fi
        btrfs quota enable "$VOLUME_ROOT" >/dev/null 2>&1 || true
        enter "$VOLUME_ROOT" "${rel%/*}"
        leaf="${rel##*/}"
        [ ! -L "$leaf" ] || refuse "'$leaf' is a symlink"
        btrfs subvolume show "./$leaf" >/dev/null 2>&1 || refuse "'$1' is not a subvolume"
        # The limit goes to the subvolume's quota group by its id on the volume root, never by its path: btrfs
        # charges a change by path to the subvolume itself, so a folder over its limit could never be given a higher
        # one, nor none (BtrfsVolumeOperations.setQuota runs the same commands).
        qgroup="$(btrfs inspect-internal rootid "./$leaf")"
        case "$qgroup" in
            ''|*[!0-9]*) refuse "'$1' has no quota group id" ;;
        esac
        btrfs qgroup limit "$2" "0/$qgroup" "$VOLUME_ROOT"
        ;;
    volume-in-place)
        # The no-copy-on-write attribute on the subvolume's directory, which every file made in it inherits: a
        # directory carrying it is left as it is (a deploy asks again after a crash between making and marking it),
        # an empty one is marked, and one holding files without it is refused, as btrfs leaves files already there
        # copy-on-write. ZFS copies every write.
        [ $# -eq 1 ] || usage
        volume "$1"
        rel="$BELOW"
        if on_zfs; then
            refuse "ZFS copies every write; '$1' cannot be overwritten in place"
        fi
        if on_xfs; then
            # XFS never copies on write: every folder is overwritten in place, with no mark to set.
            exit 0
        fi
        enter "$VOLUME_ROOT" "$rel"
        if lsattr -d . | cut -d' ' -f1 | grep -q C; then
            exit 0
        fi
        [ -z "$(ls -A .)" ] || refuse "'$1' already holds files"
        chattr +C .
        ;;
    volume-usage)
        [ $# -eq 1 ] || usage
        volume "$1"
        rel="$BELOW"
        if on_zfs; then
            zfs_dataset "$rel"
            zfs get -Hp -o value referenced "$DS"
            exit 0
        fi
        if on_xfs; then
            enter "$VOLUME_ROOT" "$rel"
            xfs_project_of .
            printf 'projid=%s\n' "$PROJ"
            xfs_quota -x -c 'report -p -b -N -n' "$VOLUME_ROOT"
            exit 0
        fi
        enter "$VOLUME_ROOT" "${rel%/*}"
        leaf="${rel##*/}"
        [ ! -L "$leaf" ] || refuse "'$leaf' is a symlink"
        btrfs qgroup show --raw -f "./$leaf"
        ;;
    volume-snapshot)
        [ $# -eq 2 ] || usage
        volume "$1"
        rel="$BELOW"
        if on_zfs; then
            zfs_snapshot_path "$2"
            [ "$SNAP_VOLUME" = "$1" ] || refuse "'$2' is not a snapshot of '$1'"
            zfs_dataset "$rel"
            zfs snapshot "$DS@$SNAP_NAME"
            exit 0
        fi
        below "$VOLUME_ROOT/.snapshots" "$2" 2 2
        target="$BELOW"
        enter "$VOLUME_ROOT" ""
        ensure_dir ".snapshots"
        enter "$VOLUME_ROOT" ".snapshots"
        ensure_dir "${target%/*}"
        enter "$VOLUME_ROOT" ".snapshots/${target%/*}"
        target_dir="$(pwd -P)"
        [ ! -e "${target##*/}" ] && [ ! -L "${target##*/}" ] || refuse "'$2' already exists"
        enter "$VOLUME_ROOT" "${rel%/*}"
        leaf="${rel##*/}"
        [ ! -L "$leaf" ] || refuse "'$leaf' is a symlink"
        if on_xfs; then
            # A consistent copy: the controller asks it only while the folder's app stands stopped.
            cp -a --reflink=auto "./$leaf" "$target_dir/${target##*/}"
            exit 0
        fi
        btrfs subvolume snapshot -r "./$leaf" "$target_dir/${target##*/}"
        ;;
    volume-revert)
        # The volume made again as one of its snapshots holds it: a writable copy of the snapshot where the volume
        # stood, the volume's own contents gone. Refused before anything goes when the snapshot is not there.
        [ $# -eq 2 ] || usage
        volume "$1"
        rel="$BELOW"
        if on_zfs; then
            zfs_snapshot_path "$2"
            [ "$SNAP_VOLUME" = "$1" ] || refuse "'$2' is not a snapshot of '$1'"
            zfs_dataset "$rel"
            zfs list -H -t snapshot -o name "$DS@$SNAP_NAME" >/dev/null 2>&1 || refuse "'$2' is gone"
            zfs rollback -r "$DS@$SNAP_NAME"
            exit 0
        fi
        below "$VOLUME_ROOT/.snapshots" "$2" 2 2
        from=".snapshots/$BELOW"
        enter "$VOLUME_ROOT" "${from%/*}"
        from_dir="$(pwd -P)"
        [ ! -L "${from##*/}" ] || refuse "'$2' is a symlink"
        if on_xfs; then
            [ -d "./${from##*/}" ] || refuse "'$2' is gone"
        else
            btrfs subvolume show "./${from##*/}" >/dev/null 2>&1 || refuse "'$2' is gone"
        fi
        enter "$VOLUME_ROOT" ""
        ensure_dir "${rel%/*}"
        enter "$VOLUME_ROOT" "${rel%/*}"
        leaf="${rel##*/}"
        if [ -L "$leaf" ]; then
            refuse "'$leaf' is a symlink"
        fi
        if on_xfs; then
            # The folder keeps the project id it had, so its limit and its report stay its own. The copy is made
            # beside it and swapped in by two renames: a failed copy leaves the folder as it was, never a partial one.
            # An old folder an earlier put-back left beside a missing folder is put back first; one beside a folder is
            # refused, never removed blindly.
            work=".$leaf.revert"
            old=".$leaf.old"
            if [ -e "$old" ]; then
                [ ! -e "$leaf" ] || refuse "'$1' has an earlier put-back's old folder beside it; nothing was changed"
                mv -- "./$old" "./$leaf"
            fi
            PROJ=""
            [ ! -e "$leaf" ] || xfs_project_of "./$leaf"
            rm -f -- "./.$leaf$XFS_WALKED"
            rm -rf -- "./$work"
            if ! cp -a --reflink=auto "$from_dir/${from##*/}" "./$work"; then
                rm -rf -- "./$work"
                refuse "the copy of '$2' failed; '$1' is as it was"
            fi
            if [ -e "$leaf" ] && ! mv -- "./$leaf" "./$old"; then
                rm -rf -- "./$work"
                refuse "'$1' could not be set aside for the copy; it is as it was"
            fi
            if ! mv -- "./$work" "./$leaf"; then
                [ ! -e "$old" ] || mv -- "./$old" "./$leaf"
                rm -rf -- "./$work"
                refuse "'$1' could not take the copy's place; it is as it was"
            fi
            xfs_walk "$leaf"
            rm -rf -- "./$old" || true
            exit 0
        fi
        if btrfs subvolume show "./$leaf" >/dev/null 2>&1; then
            btrfs subvolume delete "./$leaf"
        elif [ -e "$leaf" ]; then
            rm -rf -- "./$leaf"
        fi
        btrfs subvolume snapshot "$from_dir/${from##*/}" "./$leaf"
        ;;
    volume-destroy)
        [ $# -eq 1 ] || usage
        if on_zfs; then
            case "$1" in
                */.zfs/snapshot/*)
                    zfs_snapshot_path "$1"
                    volume "$SNAP_VOLUME"
                    zfs_dataset "$BELOW"
                    if zfs list -H -t snapshot -o name "$DS@$SNAP_NAME" >/dev/null 2>&1; then
                        zfs destroy "$DS@$SNAP_NAME"
                    fi
                    exit 0
                    ;;
            esac
            volume "$1"
            zfs_dataset "$BELOW"
            if zfs list -H -o name "$DS" >/dev/null 2>&1; then
                zfs destroy -r "$DS"
                exit 0
            fi
            [ ! -e "$1" ] || ! mountpoint -q "$1" || refuse "'$1' is still mounted"
        fi
        case "$1" in
            "$VOLUME_ROOT/.snapshots"/*)
                below "$VOLUME_ROOT/.snapshots" "$1" 2 2
                rel=".snapshots/$BELOW"
                ;;
            *)
                volume "$1"
                rel="$BELOW"
                ;;
        esac
        # A folder of a pool of drives as they are holds the files its drives came with: Hohenheim never deletes it.
        if on_join; then
            refuse "'$1' lies on a pool of drives as they are, whose folders Hohenheim never deletes"
        fi
        # Nothing to destroy under an absent parent: the legacy rm -rf succeeded there too.
        [ -d "$VOLUME_ROOT/${rel%/*}" ] || exit 0
        enter "$VOLUME_ROOT" "${rel%/*}"
        leaf="${rel##*/}"
        if [ -L "$leaf" ]; then
            rm -f -- "./$leaf"
        elif on_xfs; then
            # The folder's project keeps no limit once it is gone.
            PROJ=""
            [ ! -e "$leaf" ] || xfs_project_of "./$leaf"
            rm -rf -- "./$leaf"
            rm -f -- "./.$leaf$XFS_WALKED"
            if [ -n "$PROJ" ] && [ "$PROJ" != 0 ]; then
                xfs_quota -x -c "limit -p bhard=0 $PROJ" "$VOLUME_ROOT" >/dev/null
            fi
        elif btrfs subvolume show "./$leaf" >/dev/null 2>&1; then
            btrfs subvolume delete "./$leaf"
        else
            rm -rf -- "./$leaf"
        fi
        ;;
    volume-prune)
        # An instance's folder, and its snapshot-tree mirror, go once they hold nothing:
        # rmdir never removes a folder with anything left in it.
        [ $# -eq 1 ] || usage
        below "$VOLUME_ROOT" "$1" 1 1
        owner="$BELOW"
        case "$owner" in
            *[!0-9]*) refuse "'$1' is not an instance folder" ;;
        esac
        if on_zfs; then
            zfs_dataset "$owner"
            if zfs list -H -o name "$DS" >/dev/null 2>&1; then
                if [ "$(zfs list -H -r -d 1 -o name "$DS" | wc -l)" -eq 1 ]; then
                    zfs destroy "$DS"
                fi
                exit 0
            fi
        fi
        enter "$VOLUME_ROOT" ""
        if [ -d "./$owner" ] && [ ! -L "./$owner" ]; then
            rmdir --ignore-fail-on-non-empty -- "./$owner"
        fi
        if [ -d ./.snapshots ] && [ ! -L ./.snapshots ]; then
            enter "$VOLUME_ROOT" ".snapshots"
            if [ -d "./$owner" ] && [ ! -L "./$owner" ]; then
                rmdir --ignore-fail-on-non-empty -- "./$owner"
            fi
        fi
        ;;
    volume-own)
        [ $# -eq 2 ] || [ $# -eq 3 ] || usage
        volume "$1"
        rel="$BELOW"
        if [ $# -eq 3 ]; then
            # (since 41) The owner an operator declared on an app's folder, as the app's image runs its program (a
            # linuxserver.io image's PUID and PGID): below the uid floor, as such images run, but never root, nor a
            # number the machine's own accounts or groups hold (a served folder's group, which files-serve names,
            # aside): a folder given to one of them would be a path into that account's files. The folder itself only,
            # mode 0770, never what it holds.
            for number in "$2" "$3"; do
                [[ "$number" =~ ^[1-9][0-9]{0,9}$ ]] && [ "$number" -le "$MAX_OWNER_UID" ] \
                    || refuse "'$number' is not a plain number above 0"
            done
            [ -z "$(getent passwd "$2" 2>/dev/null || true)" ] || refuse "uid $2 is one of this machine's own accounts"
            ! machine_group "$3" || refuse "group $3 is one of this machine's own groups"
            enter "$VOLUME_ROOT" "$rel"
            chown "$2:$3" .
            chmod 0770 .
            exit 0
        fi
        case "$2" in
            ''|*[!0-9]*) refuse "'$2' is not a numeric uid" ;;
        esac
        if [ "${#2}" -gt 10 ] || [ "$2" -lt "$MIN_OWNER_UID" ] || [ "$2" -gt "$MAX_OWNER_UID" ]; then
            refuse "uid $2 is outside $MIN_OWNER_UID..$MAX_OWNER_UID"
        fi
        enter "$VOLUME_ROOT" "$rel"
        chown "$2:$2" .
        chmod 0700 .
        ;;
    volume-read)
        # A copy's content with each entry's owner, mode and POSIX ACL (access and default, since 61).
        [ $# -eq 1 ] || usage
        if on_zfs; then
            zfs_snapshot_path "$1"
            volume "$SNAP_VOLUME"
            enter "$VOLUME_ROOT" "$BELOW"
            cd -P -- ".zfs/snapshot/$SNAP_NAME" || refuse "no snapshot '$SNAP_NAME'"
            tar --numeric-owner --acls -cf - .
            exit 0
        fi
        below "$VOLUME_ROOT/.snapshots" "$1" 2 2
        enter "$VOLUME_ROOT" ".snapshots/$BELOW"
        tar --numeric-owner --acls -cf - .
        ;;
    volume-fixed)
        # (since 87) A volume whose files never change once written, read and added to while its app runs. tar walks the
        # folder itself and follows no link in it; what is added is unpacked as the user owning the folder, without a
        # capability, so a link the app puts there leads only where that user may write.
        [ $# -ge 2 ] || usage
        volume "$1"
        enter "$VOLUME_ROOT" "$BELOW"
        case "$2" in
            list)
                [ $# -eq 2 ] || [ $# -eq 3 ] || usage
                if [ $# -eq 3 ]; then
                    rel="$BELOW"
                    below "$VOLUME_ROOT/$rel" "$VOLUME_ROOT/$rel/$3" 1 16
                    enter "$VOLUME_ROOT" "$rel/$BELOW"
                fi
                find . -xdev -ignore_readdir_race -printf '%y\t%s\t%T@\t%C@\t%U:%G:%m\t%p\0'
                ;;
            read)
                [ $# -eq 3 ] || usage
                [[ "$3" =~ ^[0-9]{1,12}$ ]] || refuse "'$3' is not a time in seconds"
                # 1: a file changed or went while it was read, which the caller judges by its listing.
                # A file of two names is read under both, never as a link to the other.
                tar --numeric-owner --one-file-system --hard-dereference --newer="@$3" -cf - . || [ $? -eq 1 ]
                ;;
            add)
                [ $# -eq 2 ] || usage
                owner="$(stat -c %u .)"
                group="$(stat -c %g .)"
                [ "$owner" -gt 0 ] || refuse "'$1' belongs to root: its files are put back only into a new folder"
                link="$(find . -xdev -type l -print -quit)"
                [ -z "$link" ] || refuse "'$1' holds a link, $link: nothing was changed"
                command -v setpriv >/dev/null 2>&1 || refuse "setpriv is missing (package util-linux); nothing was changed"
                setpriv --reuid="$owner" --regid="$group" --clear-groups -- tar --no-same-owner -xpf -
                ;;
            *) usage ;;
        esac
        ;;
    volume-split)
        # (since 87) A folder inside a volume becomes a volume of its own beside it or on another area: <volume> <below>
        # <target> and what to do. probe: whether the storage shares a file's data between both. fill <copy>: from a held
        # copy of the volume, which no app writes, so nothing can lead the copying elsewhere. take [mirror], back and
        # clear touch what the app writes: the first two run while it is stopped. On one area never a second copy of the
        # data: a storage that cannot share fails the copy. A copy cut off at any point is repaired by the same step
        # asked again (split_mirror, and back's links, which appear whole or not at all).
        [ $# -ge 4 ] || usage
        volume "$1"
        split_volume="$BELOW"
        split_root="$VOLUME_ROOT"
        pick_root "$3"
        split_to_root="$VOLUME_ROOT"
        volume "$3"
        split_target="$BELOW"
        VOLUME_ROOT="$split_root"
        [ "$split_root/$split_volume" != "$split_to_root/$split_target" ] \
            && [ "${split_volume%%/*}" = "${split_target%%/*}" ] \
            || refuse "'$3' is no other volume of the app of '$1'"
        split_link=always
        if [ "$split_root" != "$split_to_root" ]; then
            split_link=auto
            [ "$split_to_root" = "$VOLUME_ROOT_FIRST" ] || mountpoint -q -- "$split_to_root" \
                || refuse "$split_to_root is not mounted: its drive is away"
        fi
        below "$VOLUME_ROOT/$split_volume" "$VOLUME_ROOT/$split_volume/$2" 1 16
        split_below="$BELOW"
        enter "$split_to_root" "$split_target"
        split_to="$(pwd -P)"
        case "$4" in
            probe)
                [ $# -eq 4 ] || usage
                [ -z "$(ls -A .)" ] || refuse "'$3' is not empty"
                enter "$VOLUME_ROOT" "$split_volume/$split_below"
                split_file="$(find . -xdev -type f -size +0 -print -quit)"
                if [ -z "$split_file" ] || cp -P --reflink=always -- "$split_file" "$split_to/.hohenheim-split" 2>/dev/null
                then echo shared; else echo unshared; fi
                rm -f -- "$split_to/.hohenheim-split"
                ;;
            fill)
                [ $# -eq 5 ] || usage
                below "$VOLUME_ROOT/.snapshots" "$5" 2 2
                enter "$VOLUME_ROOT" ".snapshots/$BELOW/$split_below"
                split_mirror "$split_to_root" "$split_target"
                cp -a -u --reflink="$split_link" -- . "$split_to/"
                ;;
            take)
                [ $# -eq 4 ] || { [ $# -eq 5 ] && [ "$5" = mirror ]; } || usage
                enter "$VOLUME_ROOT" "$split_volume/$split_below"
                [ $# -eq 4 ] || split_mirror "$split_to_root" "$split_target"
                cp -a -u --reflink="$split_link" -- . "$split_to/"
                ;;
            back)
                [ $# -eq 4 ] || usage
                enter "$VOLUME_ROOT" "$split_volume/$split_below"
                split_from="$(pwd -P)"
                # Copied beside the folder first and linked into it whole, never over a file that stands there.
                enter "$VOLUME_ROOT" "$split_volume"
                split_aside="$(pwd -P)/.hohenheim-split"
                rm -rf -- "$split_aside"
                mkdir -m 0700 -- "$split_aside"
                enter "$split_to_root" "$split_target"
                find . -xdev -mindepth 1 -type f -print0 | while IFS= read -r -d '' split_file; do
                    if [ ! -e "$split_from/$split_file" ] && [ ! -L "$split_from/$split_file" ]; then
                        printf '%s\0' "$split_file"
                    fi
                done | xargs -0 -r cp -a --parents --reflink="$split_link" -t "$split_aside" --
                enter "$VOLUME_ROOT" "$split_volume/.hohenheim-split"
                chown --reference="$split_from" .
                chmod --reference="$split_from" .
                cp -a -n -l -- . "$split_from/"
                enter "$VOLUME_ROOT" "$split_volume"
                rm -rf -- .hohenheim-split
                ;;
            clear)
                [ $# -eq 4 ] || usage
                sync -f -- "$split_to"
                enter "$VOLUME_ROOT" "$split_volume/$split_below"
                if [ "$split_link" = auto ]; then
                    # The volume's files are a copy on another disk: every byte is read before the first ones go. What
                    # only one side holds is the caller's to judge, by its listing.
                    split_said="$(diff -rq --no-dereference -- . "$split_to" 2>&1)" || [ $? -eq 1 ] \
                        || refuse "both sides could not be read whole: ${split_said##*$'\n'}; nothing was removed"
                    case $'\n'"$split_said" in
                        *$'\nFile'*)
                            split_said="$(grep -m 1 '^File' <<< "$split_said")"
                            refuse "the volume holds another content: $split_said; nothing was removed" ;;
                    esac
                fi
                find . -xdev -mindepth 1 -delete
                ;;
            *) usage ;;
        esac
        ;;
    volume-write)
        # A volume's or a shared folder's content put back from its archive: only into an empty folder, as GNU tar
        # writes through a directory link it finds standing there, and a listing that fails is no empty folder. A
        # shared folder's content, which its tenant wrote, is put back confined (since 29): with no device node, as tar
        # runs without CAP_MKNOD and one in the archive fails the write in tar's words, and no file keeps a set-user or
        # set-group bit, a directory keeping its set-group bit (how a shared folder's group carries); the links the
        # archive itself carries tar makes only once every member is out, so a member through one fails. A declared
        # volume's content keeps its device nodes, set-id bits and POSIX ACLs (since 61), as the volume it was read
        # from held them.
        [ $# -eq 2 ] || { [ $# -eq 3 ] && [ "$3" = confined ]; } || usage
        volume "$1"
        rel="$BELOW"
        case "$2" in
            keep) ;;
            ''|*[!0-9]*) refuse "'$2' is not a numeric uid or keep" ;;
            *)
                if [ "${#2}" -gt 10 ] || [ "$2" -lt "$MIN_OWNER_UID" ] || [ "$2" -gt "$MAX_OWNER_UID" ]; then
                    refuse "uid $2 is outside $MIN_OWNER_UID..$MAX_OWNER_UID"
                fi
                ;;
        esac
        enter "$VOLUME_ROOT" "$rel"
        listed="$(ls -A .)" || refuse "'$1' could not be listed; nothing was changed"
        [ -z "$listed" ] || refuse "'$1' is not empty: content is put back only into an empty folder"
        if [ $# -eq 3 ]; then
            # bash's command -v also names a file it cannot run, which is as missing here.
            setpriv_path="$(command -v setpriv 2>/dev/null || true)"
            [ -n "$setpriv_path" ] && [ -x "$setpriv_path" ] \
                || refuse "setpriv is missing (package util-linux); nothing was changed"
            status=0
            setpriv --bounding-set=-mknod -- tar --numeric-owner -xf - || status=$?
            # What an unpack that failed part way left keeps no such bit either; its failure is said after.
            find . -xdev ! -type d ! -type l -perm /6000 -exec chmod ug-s -- {} +
            [ "$status" -eq 0 ] || exit "$status"
        else
            tar --numeric-owner --acls -xf -
        fi
        [ "$2" = keep ] || chown -R -h "$2:$2" .
        ;;
    volume-renumber)
        # (since 77) A folder put back from the archive of an app that ran as its own user, given to the app it was put
        # back into: the number owning the folder itself, as the archive laid it, is that user, and what it owned in
        # the folder becomes <uid>'s, its group and the ACL entries naming either alike. Root's, a shared folder's
        # group and every other number stay as archived. A folder owned below the uid floor was no such app's, so
        # nothing in it changes.
        [ $# -eq 2 ] || usage
        volume "$1"
        rel="$BELOW"
        case "$2" in
            ''|*[!0-9]*) refuse "'$2' is not a numeric uid" ;;
        esac
        if [ "${#2}" -gt 10 ] || [ "$2" -lt "$MIN_OWNER_UID" ] || [ "$2" -gt "$MAX_OWNER_UID" ]; then
            refuse "uid $2 is outside $MIN_OWNER_UID..$MAX_OWNER_UID"
        fi
        for program in getfacl setfacl; do
            command -v "$program" >/dev/null 2>&1 || refuse "$program is missing (package acl); nothing was changed"
        done
        enter "$VOLUME_ROOT" "$rel"
        from="$(stat -c %u .)"
        if [ "$from" -lt "$MIN_OWNER_UID" ] || [ "$from" = "$2" ]; then
            exit 0
        fi
        # A chown takes the set-user and set-group bits off a file: each such file is given its mode again after.
        mapfile -d '' -t special < <(find . -xdev -type f -perm /6000 -printf '%m %p\0')
        wait "$!" || refuse "'$1' could not be read; nothing was changed"
        chown -R -h --from="$from" "$2" .
        chown -R -h --from=":$from" ":$2" .
        for file in "${special[@]}"; do
            chmod "${file%% *}" -- "${file#* }"
        done
        getfacl -R -P -n -p -s . | sed -E "s/^((default:)?(user|group)):$from:/\\1:$2:/" | setfacl --restore=-
        ;;
    nft-apply)
        # One command per line, refused WHOLE before nft reads any of it: add, flush or
        # delete of a table, chain, set, rule or element in an inet or bridge hohenheim_*
        # table. No quote, comment, include, define or variable fits the character set, and
        # a ';' is allowed only inside braces, so no line carries a second command. The
        # bridge family takes only what WorkloadNetworkPolicy writes there: its table bare,
        # base chains filtering the forward hook at priority -10 with policy accept, and
        # rules of PortReach.listedRules' grammar alone, so no chain of it can reroute,
        # copy or jump a frame, or filter earlier, elsewhere or by default
        # (NftHelperConfinementTest binds the three).
        bridge_chain='{ type filter hook forward priority -10 ; policy accept ; }'
        bridge_rule='^ether daddr ([0-9a-f]{2}:){5}[0-9a-f]{2} (ct state established,related accept|udp sport 67 udp dport 68 accept|((ip saddr [0-9./]+|ip6 saddr [0-9A-Fa-f:./]+) )?(tcp|udp) dport [0-9]{1,5}(-[0-9]{1,5})? accept|ct state new drop)$'
        [ $# -eq 0 ] || refuse "nft-apply reads its ruleset from stdin only"
        ruleset="$(head -c 1048577)"
        [ "${#ruleset}" -le 1048576 ] || refuse "the ruleset is larger than 1 MiB"
        charset='^[-A-Za-z0-9 _.,:/@{};]*$'
        count=0
        while IFS= read -r line; do
            [ -n "${line// /}" ] || continue
            [[ "$line" =~ $charset ]] || refuse "a ruleset line carries a character outside [-A-Za-z0-9 _.,:/@{};]"
            read -r command object family table _ <<< "$line"
            case "$command $object" in
                "add table"|"add chain"|"add set"|"add rule"|"add element") ;;
                "flush table"|"flush chain"|"flush set") ;;
                "delete table"|"delete chain"|"delete set"|"delete element") ;;
                *) refuse "'$command $object' is not a command the helper applies" ;;
            esac
            [ "$family" = inet ] || [ "$family" = bridge ] || refuse "'$family' is not the inet or bridge family"
            if [ "$family" = bridge ]; then
                read -r _ _ _ _ chain spec <<< "$line"
                case "$command $object" in
                    "add table"|"delete table")
                        [ -z "$chain" ] || refuse "a bridge table line names nothing after the table" ;;
                    "add chain")
                        [[ "$chain" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || refuse "'$chain' is not a plain chain name"
                        [ "$spec" = "$bridge_chain" ] || refuse "a bridge chain is '$bridge_chain' and nothing else" ;;
                    "flush chain"|"delete chain")
                        [[ "$chain" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || refuse "'$chain' is not a plain chain name" ;;
                    "add rule")
                        [[ "$chain" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || refuse "'$chain' is not a plain chain name"
                        [[ "$spec" =~ $bridge_rule ]] || refuse "'$spec' is not a rule of an app's listed chain" ;;
                    *) refuse "'$command $object' is not a command the helper applies to a bridge table" ;;
                esac
            fi
            nft_table "$table"
            depth=0
            for ((i = 0; i < ${#line}; i++)); do
                case "${line:i:1}" in
                    '{') depth=$((depth + 1)) ;;
                    '}')
                        depth=$((depth - 1))
                        [ "$depth" -ge 0 ] || refuse "unbalanced braces"
                        ;;
                    ';') [ "$depth" -gt 0 ] || refuse "a ';' outside braces starts a second command" ;;
                esac
            done
            [ "$depth" -eq 0 ] || refuse "unbalanced braces"
            count=$((count + 1))
        done <<< "$ruleset"
        [ "$count" -gt 0 ] || refuse "an empty ruleset"
        printf '%s\n' "$ruleset" | nft -f -
        ;;
    nft-list)
        chain_name='^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$'
        case "$#:${1:-}:${2:-}" in
            3:table:inet|3:table:bridge) [ "$2" = bridge ] && [ "$3" = incus ] || nft_table "$3" ;;
            4:chain:inet|4:chain:bridge)
                nft_table "$3"
                [[ "$4" =~ $chain_name ]] || refuse "'$4' is not a plain chain name"
                ;;
            *) usage ;;
        esac
        nft list "$@"
        ;;
    helper-version)
        [ $# -eq 0 ] || usage
        printf '%s\n' "$HELPER_VERSION"
        ;;
    helper-roots)
        [ $# -eq 0 ] || usage
        printf '%s\n' "$VOLUME_ROOT_FIRST" ${AREA_ROOTS[@]+"${AREA_ROOTS[@]}"}
        pool_roots
        ;;
    smart-health)
        # Read only: the SMART verdict of every whole disk, which smartctl gives root alone; a drive asleep is not
        # woken, and smartctl's exit status follows each answer. An NVMe drive is asked for its health log and its
        # capabilities as JSON too, and every other drive for its attributes, self-test log and temperature limits, each
        # after an @@parts line. A drive whose serial is given (one taken out of use) is never asked: its section says
        # @@left alone. The line below is PrivilegedHelper.SMART_HEALTH_LINES, the very text a root controller runs
        # itself (PrivilegedHelperDriftTest binds the two).
        for k in "$@"; do case "$k" in ''|*[!A-Za-z0-9._-]*) usage ;; esac; done
        if command -v smartctl >/dev/null 2>&1; then lsblk -dn -o NAME,TYPE,SERIAL | while read -r n t i; do [ "$t" = disk ] || continue; case "$n" in ''|*[!A-Za-z0-9_-]*) continue ;; esac; echo "== $n"; o=; for k in "$@"; do if [ "$k" = "$i" ]; then o=1; fi; done; if [ -n "$o" ]; then echo '@@left'; continue; fi; s=0; a='-i -A -l selftest -l scttemp -l devstat,5 -j'; case "$n" in nvme*) a='-A -c -j' ;; esac; echo '@@parts'; smartctl -n standby -H $a "/dev/$n" 2>&1 || s=$?; echo "@@exit $s"; done; else echo 'missing smartctl'; fi
        ;;
    pool-drives)
        # Read only: every whole disk with what is on it, the drive inventory of the storage sweep. The line below is
        # PrivilegedHelper.POOL_DRIVES_LINES, the very text a root controller runs itself (PrivilegedHelperDriftTest).
        [ $# -eq 0 ] || usage
        echo '@@lsblk'; lsblk -J -b -o NAME,TYPE,SIZE,SERIAL,WWN,MODEL,ROTA,PHY-SEC,LOG-SEC,FSTYPE,LABEL,MOUNTPOINT; echo '@@paths'; ( set +f; for l in /dev/disk/by-path/*; do if [ -L "$l" ]; then printf '%s %s\n' "${l##*/}" "$(readlink -f "$l")"; fi; done ); echo '@@slots'; ( set +f; for d in /sys/class/enclosure/*/*/device/block/*; do if [ -e "$d" ]; then printf '%s\t%s\n' "${d##*/}" "$(basename "$(dirname "$(dirname "$(dirname "$d")")")")"; fi; done ); echo '@@md'; ( set +f; for l in /dev/md/*; do if [ -L "$l" ]; then printf '%s %s\n' "${l##*/}" "$(readlink -f "$l")"; fi; done ); echo '@@pvs'; if command -v pvs >/dev/null 2>&1; then pvs --noheadings -o pv_name,vg_name 2>/dev/null || true; fi; echo '@@allowed'; grep -E '^POOL_(DRIVES|CONTROLLERS|FAST)=' /usr/local/libexec/hohenheim/hohenheim-helper 2>/dev/null || true; if [ -f /etc/hohenheim/pool-admitted ]; then printf 'POOL_ADMITTED=(%s)\n' "$(sed "s/.*/'&'/" /etc/hohenheim/pool-admitted | tr '\n' ' ')"; fi
        ;;
    pool-health)
        # Starts the short or long SMART self-test of the one whole disk with that serial, read back first; a
        # self-test never writes the drive's data. The line after the arguments is PrivilegedHelper.POOL_HEALTH_LINES.
        [ $# -eq 2 ] || usage
        serial="$1"
        kind="$2"
        case "$kind" in short|long) ;; *) echo 'hohenheim-helper: refused: a self-test is short or long' >&2; exit 77 ;; esac; case "$serial" in ''|*[!A-Za-z0-9._-]*) echo 'hohenheim-helper: refused: not a plain serial' >&2; exit 77 ;; esac; d=$(lsblk -dnr -o NAME,SERIAL,TYPE | awk -v s="$serial" '$2 == s && $3 == "disk" { n++; d = $1 } END { if (n == 1) print d }'); if [ -z "$d" ] || [ "$(lsblk -dnr -o SERIAL "/dev/$d")" != "$serial" ]; then echo 'hohenheim-helper: refused: not exactly one whole disk has that serial' >&2; exit 77; fi; smartctl -t "$kind" "/dev/$d"
        ;;
    pool-claim)
        # Wipes a disk root allowed a pool and cuts it into the pool's partitions hoh-<pool>-p<part>, one sgdisk call
        # for all of them; a disk already cut so is left as it is, what it carried before cleared (all but the
        # superblock of each part's own array, known by its UUID), so a claim repeated after a restart never erases
        # what the pool built. "release" gives such a disk back empty.
        [ $# -ge 3 ] || usage
        pool_name "$1"
        pool="$1"
        serial="$2"
        pool_lock "$pool"
        pool_disk "$serial"
        shift 2
        if [ "$1" = release ] && [ $# -eq 1 ]; then
            # A disk the pool never cut keeps what it holds: only the pool's own partitions are given back.
            if [ "$(pool_layout | grep -c " hoh-$pool-p[0-9]* " || true)" = 0 ]; then
                printf 'untouched %s\n' "$serial"
                exit 0
            fi
            [ -z "$(lsblk -nr -o MOUNTPOINT "$DISK" | tr -d '[:space:]')" ] || refuse "$DISK is mounted"
            while read -r k label start size; do
                [ -n "$k" ] || continue
                case "$label" in
                    "hoh-$pool-p$k") ;;
                    *) refuse "partition $k of $DISK is not one of pool $pool's ($label)" ;;
                esac
                ! pool_held "/dev/$(pool_partition_name "$k")" || refuse "partition $k of $DISK is in use"
            done <<< "$(pool_layout)"
            (set +f; for p in /sys/block/"$DISK_NAME"/*/partition; do
                if [ -f "$p" ]; then d="${p%/partition}"; wipefs --all --quiet "/dev/${d##*/}"; fi
            done)
            wipefs --all --quiet "$DISK"
            sgdisk --zap-all "$DISK" >/dev/null
            udevadm settle
            printf 'released %s\n' "$serial"
            exit 0
        fi
        # The layout as sysfs reports it (sectors of 512 bytes) to compare with, and the sgdisk arguments in the
        # disk's own logical sectors to cut it with.
        wanted=""
        numbers=()
        cut=()
        per_mib=$(( 1048576 / $(cat "/sys/block/$DISK_NAME/queue/logical_block_size") ))
        spec_plain='^([1-9][0-9]{0,2}):([0-9]{1,9}):([1-9][0-9]{0,9}):([0-9a-f:]{35})$'
        for spec in "$@"; do
            [[ "$spec" =~ $spec_plain ]] || refuse "'$spec' is not <part>:<start MiB>:<size MiB>:<uuid>"
            k="${BASH_REMATCH[1]}"
            start="${BASH_REMATCH[2]}"
            size="${BASH_REMATCH[3]}"
            u="${BASH_REMATCH[4]}"
            pool_number "$k"
            pool_uuid "$u"
            numbers+=("$k:$u")
            wanted="$wanted$k hoh-$pool-p$k $(( (start + 1) * 2048 )) $(( size * 2048 ))"$'\n'
            cut+=("--new=$k:$(( (start + 1) * per_mib )):$(( (start + 1 + size) * per_mib - 1 ))"
                "--typecode=$k:fd00" "--change-name=$k:hoh-$pool-p$k")
        done
        wanted="$(printf '%s' "$wanted" | sort -n)"
        current="$(pool_layout)"
        if [ "$current" = "$wanted" ]; then
            pool_wipe_foreign "$pool" "${numbers[@]}"
            printf 'already %s\n' "$serial"
        elif [ -n "$current" ] && [ -z "$(printf '%s\n' "$current" | grep -vxF -f <(printf '%s\n' "$wanted") || true)" ]
        then
            # A disk the pool uses already, cut for the parts a growing pool gives it: only the partitions it lacks
            # are added, online, each made known to the kernel alone (the table cannot be re-read while in use).
            missing=()
            fresh=()
            for spec in "$@"; do
                [[ "$spec" =~ $spec_plain ]]
                k="${BASH_REMATCH[1]}"
                start="${BASH_REMATCH[2]}"
                size="${BASH_REMATCH[3]}"
                if ! printf '%s\n' "$current" | grep -q "^$k "; then
                    missing+=("--new=$k:$(( (start + 1) * per_mib )):$(( (start + 1 + size) * per_mib - 1 ))"
                        "--typecode=$k:fd00" "--change-name=$k:hoh-$pool-p$k")
                    fresh+=("$k")
                fi
            done
            sgdisk "${missing[@]}" "$DISK" >/dev/null 2>&1 || true
            for k in "${fresh[@]}"; do
                partx -a --nr "$k" "$DISK" 2>/dev/null || true
            done
            udevadm settle
            [ "$(pool_layout)" = "$wanted" ] || refuse "$DISK was not cut as asked"
            pool_wipe_foreign "$pool" "${numbers[@]}"
            printf 'extended %s\n' "$serial"
        else
            # A disk the kernel holds open (a mount, swap, an array or a volume over it) is never erased, nor one
            # carrying another pool's partitions.
            [ -z "$(lsblk -nr -o MOUNTPOINT "$DISK" | tr -d '[:space:]')" ] || refuse "$DISK is mounted"
            ! pool_held "$DISK" || refuse "$DISK is in use"
            while read -r k label start size; do
                [ -n "$k" ] || continue
                case "$label" in
                    hoh-*) [ "${label%-p*}" = "hoh-$pool" ] || refuse "$DISK carries a part of another pool ($label)" ;;
                esac
                ! pool_held "/dev/$(pool_partition_name "$k")" || refuse "partition $k of $DISK is in use"
                # Nor one carrying an array of this pool, assembled or not: what the pool built is never cut anew.
                u="$(pool_superblock "/dev/$(pool_partition_name "$k")")"
                for spec in "${numbers[@]}"; do
                    [ -z "$u" ] || [ "$u" != "${spec#*:}" ] \
                        || refuse "partition $k of $DISK carries part ${spec%%:*} of pool $pool and is never cut anew"
                done
            done <<< "$(pool_layout)"
            (set +f; for p in /sys/block/"$DISK_NAME"/*/partition; do
                if [ -f "$p" ]; then d="${p%/partition}"; wipefs --all --quiet "/dev/${d##*/}"; fi
            done)
            wipefs --all --quiet "$DISK"
            sgdisk --zap-all "$DISK" >/dev/null
            [ "${#cut[@]}" -gt 0 ] || refuse "no part was named"
            sgdisk "${cut[@]}" "$DISK" >/dev/null
            udevadm settle
            [ "$(pool_layout)" = "$wanted" ] || refuse "$DISK was not cut as asked"
            pool_wipe_foreign "$pool" "${numbers[@]}"
            printf 'claimed %s\n' "$serial"
        fi
        # The drive gives up on a bad sector after 7 s; one that cannot is waited for 180 s (design 2.3 A3).
        smartctl -l scterc,70,70 "$DISK" >/dev/null 2>&1 || echo 180 > "/sys/block/$DISK_NAME/device/timeout" \
            2>/dev/null || true
        ;;
    pool-journal)
        # The write journal of one part on the fast volume group, hoh-<pool>-j<part>: made and its start zeroed, or
        # left alone once an array uses it; removed only while no array holds it.
        [ $# -ge 3 ] || usage
        pool_name "$1"
        pool_number "$3"
        [ -n "$POOL_FAST" ] || refuse "no fast volume group was named at install (--pool-fast)"
        pool_lock "$1"
        lv="hoh-$1-j$3"
        dev="/dev/$POOL_FAST/$lv"
        case "$2" in
            make)
                [ $# -eq 4 ] || usage
                [[ "$4" =~ ^[1-9][0-9]{0,6}$ ]] || refuse "'$4' is not a size in MiB"
                if lvs "$POOL_FAST/$lv" >/dev/null 2>&1; then
                    if mdadm --examine "$dev" >/dev/null 2>&1 || pool_held "$dev"; then
                        printf 'already %s\n' "$lv"
                        exit 0
                    fi
                else
                    lvcreate --yes --wipesignatures y --name "$lv" --size "${4}m" "$POOL_FAST" >/dev/null
                fi
                dd if=/dev/zero of="$dev" bs=1M count=1 oflag=direct status=none
                printf 'made %s\n' "$lv"
                ;;
            remove)
                [ $# -eq 3 ] || usage
                if lvs "$POOL_FAST/$lv" >/dev/null 2>&1; then
                    ! pool_held "$dev" || refuse "$lv is in use"
                    lvremove --yes "$POOL_FAST/$lv" >/dev/null
                    printf 'removed %s\n' "$lv"
                else
                    printf 'absent %s\n' "$lv"
                fi
                ;;
            *) usage ;;
        esac
        ;;
    pool-part)
        # One part as RAID 6 over partition <part> of each named disk, with its write journal and no bitmap, known by
        # the UUID the pool's records gave it before it was made: made, assembled where its members carry that UUID,
        # or left running; "remove" stops it and clears its superblocks (a member whose disk is gone is passed over);
        # "fail" takes a drive's member out (one whose disk is gone as md's "detached"); "add" puts a drive's partition
        # in to be rebuilt; "swap" copies a working member onto a new drive's partition while it stays in service.
        [ $# -ge 4 ] || usage
        pool_name "$1"
        pool_number "$3"
        pool_uuid "$4"
        pool="$1"
        action="$2"
        k="$3"
        uuid="$4"
        shift 4
        pool_lock "$pool"
        name="hoh-$pool-p$k"
        journal="/dev/$POOL_FAST/hoh-$pool-j$k"
        array="$(pool_array "$pool" "$k" "$uuid")"
        members=()
        case "$action" in
            make|remove)
                for serial in "$@"; do
                    pool_disk "$serial" absent-ok
                    if [ -z "$DISK" ]; then
                        [ "$action" = remove ] || refuse "no disk has serial $serial"
                        continue
                    fi
                    pool_partition "$k" "$name"
                    members+=("/dev/$PART")
                done
                ;;
        esac
        case "$action" in
            make)
                [ -n "$POOL_FAST" ] || refuse "no fast volume group was named at install (--pool-fast)"
                [ "${#members[@]}" -ge 4 ] || refuse "a part needs at least four members"
                if [ -n "$array" ] && [ "$(pool_array_state "$array")" != inactive ]; then
                    printf 'already %s\n' "$name"
                elif pool_member_of "${members[0]}" "$uuid"; then
                    # One the boot assembled only in part (its journal volume came after its members) is stopped and
                    # assembled whole; its data is not touched.
                    if [ -n "$array" ]; then
                        mdadm --stop "$array" >/dev/null 2>&1 || refuse "$array ($name) is in use"
                    fi
                    mdadm --assemble "/dev/md/$name" --uuid="$uuid" "${members[@]}" "$journal" </dev/null \
                        >/dev/null 2>&1 || refuse "mdadm could not assemble $name"
                    udevadm settle
                    printf 'assembled %s\n' "$name"
                else
                    for m in "${members[@]}" "$journal"; do
                        u="$(pool_superblock "$m")"
                        [ -z "$u" ] || refuse "$m carries the superblock of another array ($u)"
                    done
                    mdadm --create "/dev/md/$name" --name="$name" --uuid="$uuid" --level=6 \
                        --raid-devices="${#members[@]}" --metadata=1.2 --write-journal "$journal" --run \
                        "${members[@]}" </dev/null >/dev/null 2>&1 || refuse "mdadm could not make $name"
                    udevadm settle
                    printf 'made %s\n' "$name"
                fi
                ;;
            remove)
                if [ -n "$array" ]; then
                    # Never a part LVM still uses: its data is moved out first, and its label taken off.
                    ! pool_is_pv "$array" || refuse "$name is still a physical volume of LVM"
                    mdadm --stop "$array" >/dev/null 2>&1 || refuse "$name is in use"
                    udevadm settle
                fi
                for m in ${members[@]+"${members[@]}"} "$journal"; do
                    if [ -e "$m" ] && pool_member_of "$m" "$uuid"; then
                        mdadm --zero-superblock "$m"
                    fi
                done
                printf 'removed %s\n' "$name"
                ;;
            fail)
                [ $# -eq 1 ] || usage
                [ -n "$array" ] || refuse "$name is not assembled"
                md="${array##*/}"
                pool_disk "$1" absent-ok
                PART=""
                if [ -n "$DISK" ]; then
                    PART="$(pool_partition_name "$k")"
                fi
                if pool_in_array "$array" "$PART"; then
                    if ! grep -q faulty "/sys/block/$md/md/dev-$PART/state"; then
                        # A member taken out where two are missing already would stop the part.
                        [ "$(cat "/sys/block/$md/md/degraded")" -lt 2 ] \
                            || refuse "$name misses two members already: taking out $1 would stop it"
                        mdadm "$array" --fail "/dev/$PART" >/dev/null 2>&1 || refuse "md refused to fail $1 in $name"
                    fi
                    mdadm "$array" --remove "/dev/$PART" >/dev/null 2>&1 || refuse "$1 could not leave $name"
                    printf 'failed %s\n' "$1"
                else
                    # A drive that is gone: md takes out what is no longer connected, and what it marked faulty.
                    mdadm "$array" --fail detached >/dev/null 2>&1 || true
                    mdadm "$array" --remove detached >/dev/null 2>&1 || true
                    mdadm "$array" --remove failed >/dev/null 2>&1 || true
                    printf 'gone %s\n' "$1"
                fi
                ;;
            add)
                [ $# -eq 1 ] || usage
                [ -n "$array" ] || refuse "$name is not assembled"
                pool_disk "$1"
                pool_partition "$k" "$name"
                if pool_in_array "$array" "$PART"; then
                    printf 'already %s\n' "$1"
                else
                    ! pool_held "/dev/$PART" || refuse "/dev/$PART is in use"
                    u="$(pool_superblock "/dev/$PART")"
                    if [ -n "$u" ]; then
                        [ "$u" = "$uuid" ] || refuse "/dev/$PART carries the superblock of another array ($u)"
                        # A member that dropped out and came back: without a bitmap (the write journal excludes one)
                        # md cannot catch it up, so it rejoins as a new member and is rebuilt.
                        mdadm --zero-superblock "/dev/$PART"
                    fi
                    mdadm "$array" --add "/dev/$PART" >/dev/null 2>&1 || refuse "mdadm could not add $1 to $name"
                    printf 'added %s\n' "$1"
                fi
                ;;
            swap)
                [ $# -eq 2 ] || usage
                [ -n "$array" ] || refuse "$name is not assembled"
                md="${array##*/}"
                pool_disk "$2"
                pool_partition "$k" "$name"
                new="$PART"
                pool_disk "$1" absent-ok
                old=""
                if [ -n "$DISK" ]; then
                    old="$(pool_partition_name "$k")"
                fi
                if ! pool_in_array "$array" "$old"; then
                    pool_in_array "$array" "$new" \
                        || refuse "$1 is no member of $name: a drive that is gone is replaced by a rebuild, not a swap"
                    printf 'already %s\n' "$2"
                elif grep -q faulty "/sys/block/$md/md/dev-$old/state"; then
                    # The copy is done when the new drive serves in the old one's place; an old member md threw out
                    # before the copy ended leaves the part to a rebuild, never to a swap.
                    pool_in_array "$array" "$new" && ! grep -q faulty "/sys/block/$md/md/dev-$new/state" \
                        || refuse "$1 failed before it was copied onto $2 in $name: replace it as a failed drive"
                    # The copy is done: md marked the old member faulty, and it leaves the part.
                    mdadm "$array" --remove "/dev/$old" >/dev/null 2>&1 || refuse "$1 could not leave $name"
                    printf 'swapped %s\n' "$2"
                elif pool_in_array "$array" "$new"; then
                    if [ "$(cat "/sys/block/$md/md/sync_action")" = idle ]; then
                        mdadm "$array" --replace "/dev/$old" --with "/dev/$new" >/dev/null 2>&1 \
                            || refuse "mdadm could not start copying $1 onto $2 in $name"
                    fi
                    printf 'copying %s\n' "$2"
                else
                    ! pool_held "/dev/$new" || refuse "/dev/$new is in use"
                    u="$(pool_superblock "/dev/$new")"
                    [ -z "$u" ] || [ "$u" = "$uuid" ] || refuse "/dev/$new carries the superblock of another array ($u)"
                    if [ -n "$u" ]; then
                        mdadm --zero-superblock "/dev/$new"
                    fi
                    mdadm "$array" --add-spare "/dev/$new" >/dev/null 2>&1 || refuse "mdadm could not add $2 to $name"
                    mdadm "$array" --replace "/dev/$old" --with "/dev/$new" >/dev/null 2>&1 \
                        || refuse "mdadm could not start copying $1 onto $2 in $name"
                    printf 'copying %s\n' "$2"
                fi
                ;;
            *) usage ;;
        esac
        ;;
    pool-volume)
        # The pool's volume group hoh_<pool> over its parts, its one volume, the Btrfs filesystem on it (data single,
        # metadata dup) and its systemd mount unit at /srv/pool/<pool>; "extend" joins a part, "remove" takes them away.
        # AIDEV-NOTE: the unit and its enable link are synced to disk before the arm answers: a power cut seconds
        # after the step counted as done lost both from the page cache, and the next boot did not mount the pool.
        [ $# -ge 2 ] || usage
        pool_name "$1"
        pool="$1"
        action="$2"
        shift 2
        pool_lock "$pool"
        vg="hoh_$pool"
        lv="/dev/$vg/data"
        mnt="$POOL_MOUNTS/$pool"
        unit="/etc/systemd/system/srv-pool-$pool.mount"
        case "$action" in
            make|extend|join)
                # extend may name the most bytes the volume may hold: a pool keeping a spare reserve stays below it.
                [ $# -eq 2 ] || { [ "$action" = extend ] && [ $# -eq 3 ] && [[ "$3" =~ ^[1-9][0-9]{0,18}$ ]]; } \
                    || usage
                most="${3:-}"
                pool_number "$1"
                pool_uuid "$2"
                md="$(pool_array "$pool" "$1" "$2")"
                [ -n "$md" ] || refuse "part $1 of $pool is not assembled"
                [ "$(pool_array_state "$md")" != inactive ] || refuse "part $1 of $pool ($md) is inactive"
                pvs "$md" >/dev/null 2>&1 || pvcreate --yes "$md" >/dev/null
                ;;
        esac
        case "$action" in
            make)
                vgs "$vg" >/dev/null 2>&1 || vgcreate "$vg" "$md" >/dev/null
                lvs "$vg/data" >/dev/null 2>&1 || lvcreate --yes --name data --extents 100%FREE "$vg" >/dev/null
                fs="$(blkid -o value -s TYPE "$lv" 2>/dev/null || true)"
                case "$fs" in
                    '') mkfs.btrfs -q --label "$pool" --data single --metadata dup "$lv" >/dev/null ;;
                    btrfs) ;;
                    *) refuse "$lv holds a $fs filesystem" ;;
                esac
                body="$(printf '[Unit]\nDescription=Hohenheim disk pool %s\n\n[Mount]\nWhat=%s\nWhere=%s\nType=btrfs\nOptions=noatime\n\n[Install]\nWantedBy=multi-user.target\n' "$pool" "$lv" "$mnt")"
                if [ ! -f "$unit" ] || [ "$(cat "$unit")" != "$body" ]; then
                    printf '%s\n' "$body" > "$unit"
                    systemctl daemon-reload
                fi
                mkdir -p "$mnt"
                systemctl enable --now "srv-pool-$pool.mount" >/dev/null 2>&1
                sync -f "$unit" "$POOL_MOUNTS"
                mountpoint -q "$mnt" || refuse "$mnt could not be mounted"
                printf 'mounted %s\n' "$mnt"
                ;;
            extend)
                mountpoint -q "$mnt" || refuse "$mnt is not mounted"
                if [ "$(pvs --noheadings -o vg_name "$md" | tr -d '[:space:]')" != "$vg" ]; then
                    vgextend "$vg" "$md" >/dev/null
                fi
                if [ -n "$most" ]; then
                    extent="$(vgs --noheadings --units b --nosuffix -o vg_extent_size "$vg" | tr -d '[:space:]')"
                    have="$(lvs --noheadings --units b --nosuffix -o lv_size "$vg/data" | tr -d '[:space:]')"
                    free="$(vgs --noheadings --units b --nosuffix -o vg_free "$vg" | tr -d '[:space:]')"
                    want=$(( most / extent * extent ))
                    if [ "$want" -gt $(( have + free )) ]; then want=$(( have + free )); fi
                    if [ "$want" -gt "$have" ]; then
                        lvextend --size "${want}b" "$vg/data" >/dev/null
                    fi
                elif [ "$(vgs --noheadings -o vg_free_count "$vg" | tr -d '[:space:]')" != 0 ]; then
                    lvextend --extents +100%FREE "$vg/data" >/dev/null
                fi
                btrfs filesystem resize max "$mnt" >/dev/null
                printf 'extended %s\n' "$md"
                ;;
            join)
                # A part joins the volume group as free space: the volume grows only at the end of a growth.
                if [ "$(pvs --noheadings -o vg_name "$md" | tr -d '[:space:]')" != "$vg" ]; then
                    vgextend "$vg" "$md" >/dev/null
                fi
                printf 'joined %s\n' "$md"
                ;;
            move)
                # A part's data moved by LVM onto the group's other parts in the background (onto the named ones only,
                # where the caller names some), then the part taken out of the group; asked again it says how far the
                # move is ("moving <percent>") until "moved".
                [ $# -ge 2 ] || usage
                pool_number "$1"
                pool_uuid "$2"
                md="$(pool_array "$pool" "$1" "$2")"
                [ -n "$md" ] || refuse "part $1 of $pool is not assembled"
                onto=()
                for spec in "${@:3}"; do
                    pool_spec "$spec"
                    dest="$(pool_array "$pool" "$SPEC_PART" "$SPEC_UUID")"
                    [ -n "$dest" ] || refuse "part $SPEC_PART of $pool is not assembled"
                    [ "$dest" != "$md" ] || refuse "part $1 cannot be moved onto itself"
                    onto+=("$dest")
                done
                # Whether the part is a physical volume is read from the device itself, never from a pvs that failed.
                if pool_is_pv "$md"; then
                    group="$(pvs --noheadings -o vg_name "$md" | tr -d '[:space:]')"
                else
                    group=""
                fi
                if [ "$group" != "$vg" ]; then
                    [ -z "$group" ] || refuse "$md belongs to the volume group $group"
                    if pool_is_pv "$md"; then
                        pvremove --yes "$md" >/dev/null
                    fi
                    printf 'moved %s\n' "$md"
                    exit 0
                fi
                moving="$(lvs -a --noheadings -o lv_name,copy_percent "$vg" 2>/dev/null \
                    | awk '$1 ~ /pvmove/ && !found { print $2; found = 1 }' || true)"
                if [ -n "$moving" ]; then
                    # One cut by power or a restart goes on where it stood.
                    pvmove -b 9>&- >/dev/null 2>&1 || true
                    printf 'moving %s\n' "$moving"
                    exit 0
                fi
                if [ "$(pvs --noheadings --units b --nosuffix -o pv_used "$md" | tr -d '[:space:]')" != 0 ]; then
                    # The background move never holds the arm's lock (9>&-); LVM's own words say why it refused.
                    moved="$(pvmove -b "$md" ${onto[@]+"${onto[@]}"} 9>&- 2>&1 >/dev/null)" \
                        || refuse "LVM could not start moving part $1 of $pool: $(printf '%s' "$moved" | tail -n 1)"
                    printf 'moving 0.00\n'
                    exit 0
                fi
                vgreduce "$vg" "$md" >/dev/null
                pvremove --yes "$md" >/dev/null
                printf 'moved %s\n' "$md"
                ;;
            shrink)
                # The filesystem, then its volume, down to <bytes>: never the volume below its filesystem.
                [ $# -eq 1 ] || usage
                [[ "$1" =~ ^[1-9][0-9]{0,18}$ ]] || refuse "'$1' is not a size in bytes"
                mountpoint -q "$mnt" || refuse "$mnt is not mounted"
                target="$1"
                size="$(lvs --noheadings --units b --nosuffix -o lv_size "$vg/data" | tr -d '[:space:]')"
                [[ "$size" =~ ^[0-9]+$ ]] || refuse "the volume of $pool has no size LVM can read"
                if [ "$size" -gt "$target" ]; then
                    # AIDEV-NOTE: "Device size" is the block device's (the volume's); what the filesystem uses of it is
                    # that less "Device slack" (the drill: a shrink Btrfs did read as none until the slack was taken).
                    device="$(pool_fs_size "$mnt")"
                    if [ "$device" -gt "$target" ]; then
                        resized="$(btrfs filesystem resize "$target" "$mnt" 2>&1)" \
                            || refuse "the filesystem of $pool cannot shrink to $target bytes: $resized"
                    fi
                    device="$(pool_fs_size "$mnt")"
                    [ "$device" -le "$target" ] || refuse "the filesystem of $pool did not shrink to $target bytes: it" \
                        "holds $device (${resized:-no resize ran})"
                    lvreduce --yes --force --size "${target}b" "$vg/data" >/dev/null
                fi
                printf 'shrunk %s\n' "$target"
                ;;
            remove)
                specs=()
                for spec in "$@"; do
                    pool_spec "$spec"
                    specs+=("$spec")
                done
                # Unmounted first: a mount that stays (something holds the pool open) keeps its unit, refused in words.
                nfs_leaves "$mnt"
                if [ -f "$unit" ]; then
                    systemctl stop "srv-pool-$pool.mount" >/dev/null 2>&1 || true
                fi
                if mountpoint -q "$mnt"; then
                    umount "$mnt" 2>/dev/null || refuse "$mnt is in use and stays mounted, with its mount unit"
                fi
                if [ -f "$unit" ]; then
                    systemctl disable "srv-pool-$pool.mount" >/dev/null 2>&1 || true
                    rm -f -- "$unit"
                    systemctl daemon-reload
                    sync -f /etc/systemd/system
                fi
                [ ! -d "$mnt" ] || rmdir -- "$mnt" 2>/dev/null || true
                if vgs "$vg" >/dev/null 2>&1; then
                    vgremove --yes --force "$vg" >/dev/null
                fi
                # Only the pool's own arrays, by their UUIDs, lose their physical volume label.
                for spec in ${specs[@]+"${specs[@]}"}; do
                    md="$(pool_array "$pool" "${spec%%:*}" "${spec#*:}")"
                    if [ -n "$md" ] && pvs "$md" >/dev/null 2>&1; then
                        pvremove --yes "$md" >/dev/null
                    fi
                done
                printf 'removed %s\n' "$vg"
                ;;
            *) usage ;;
        esac
        ;;
    pool-read)
        # Read only: what the machine holds of one pool, each after its marker line: every disk, each of the pool's
        # own arrays (named <part>:<uuid> by the caller) with its members, journal, state and sync, every array or
        # partition that carries a hoh-<pool>-p name under another UUID (foreign), the fast group and the pool's
        # journals, its volume group and segments, its filesystem and where it is mounted.
        [ $# -ge 1 ] || usage
        pool_name "$1"
        pool="$1"
        shift
        declare -A want=()
        for spec in "$@"; do
            pool_spec "$spec"
            want["$SPEC_PART"]="$SPEC_UUID"
        done
        arrays="$(pool_arrays "$pool" | sort -n)"
        echo '@@disks'
        lsblk -J -b -o NAME,TYPE,SERIAL,SIZE,PARTLABEL,FSTYPE,LABEL,MOUNTPOINT
        echo '@@md'
        while read -r k l u; do
            if [ -z "$k" ] || [ "${want[$k]:-}" != "$u" ]; then continue; fi
            # The pool's lock free means no mend's write runs: a stripe still held is a dead write's, let go here, at
            # the next look of the server's heartbeat. The lock is taken only for that look and never waited for.
            (exec 9>"/run/hohenheim-pool-$pool.lock" && flock -n 9 && pool_resume "${l##*/}") 2>/dev/null || true
            n="${l##*/}"
            echo "@@array hoh-$pool-p$k"
            mdadm --detail --export "$l" 2>/dev/null || true
            printf 'ARRAY_STATE=%s\nDEGRADED=%s\nSYNC_ACTION=%s\nSYNC_COMPLETED=%s\nCONSISTENCY=%s\n' \
                "$(pool_array_state "$l")" \
                "$(cat "/sys/block/$n/md/degraded" 2>/dev/null || true)" \
                "$(cat "/sys/block/$n/md/sync_action" 2>/dev/null || true)" \
                "$(cat "/sys/block/$n/md/sync_completed" 2>/dev/null || true)" \
                "$(cat "/sys/block/$n/md/consistency_policy" 2>/dev/null || true)"
            printf 'MISMATCH=%s\n' "$(cat "/sys/block/$n/md/mismatch_cnt" 2>/dev/null || true)"
            # Each member as md holds it: its slot (a number, none, journal) and its state flags. mdadm's export says
            # neither faulty nor which member is a copy's target, and drops a member whose disk is gone.
            (set +f; for d in /sys/block/"$n"/md/dev-*; do
                if [ -d "$d" ]; then
                    printf 'MEMBER_%s=%s %s\n' "${d##*/dev-}" "$(cat "$d/slot" 2>/dev/null || echo none)" \
                        "$(tr -d ' \n' < "$d/state" 2>/dev/null || true)"
                fi
            done)
            pvs --noheadings --units b --nosuffix -o pv_size,pv_used "$l" 2>/dev/null \
                | awk 'NF == 2 { print "PV_SIZE=" $1; print "PV_USED=" $2 }' || true
        done <<< "$arrays"
        echo '@@foreign'
        while read -r k l u; do
            if [ -n "$k" ] && [ "${want[$k]:-}" != "$u" ]; then printf '%s %s %s\n' "$k" "$u" "${l##*/}"; fi
        done <<< "$arrays"
        while read -r n label; do
            case "$label" in
                "hoh-$pool-p"*)
                    k="${label#"hoh-$pool-p"}"
                    u="$(pool_superblock "/dev/$n")"
                    if [ -n "$u" ] && [ "${want[$k]:-}" != "$u" ]; then printf '%s %s %s\n' "$k" "$u" "$n"; fi
                    ;;
            esac
        done <<< "$(lsblk -nr -o NAME,PARTLABEL)"
        echo '@@fast'
        if [ -n "$POOL_FAST" ]; then
            vgs --noheadings --units b --nosuffix -o vg_name,vg_size,vg_free "$POOL_FAST" 2>/dev/null || true
        fi
        echo '@@journals'
        if [ -n "$POOL_FAST" ]; then
            lvs --noheadings --units b --nosuffix -o lv_name,lv_size "$POOL_FAST" 2>/dev/null \
                | awk -v p="hoh-$pool-j" 'index($1, p) == 1' || true
        fi
        echo '@@vg'
        vgs --noheadings --units b --nosuffix -o vg_name,vg_size,vg_free "hoh_$pool" 2>/dev/null || true
        echo '@@segments'
        lvs --noheadings --segments --units b --nosuffix -o lv_name,seg_start,seg_size,devices "hoh_$pool" \
            2>/dev/null || true
        echo '@@fs'
        blkid -o export "/dev/hoh_$pool/data" 2>/dev/null || true
        echo '@@mount'
        findmnt -n -r -o TARGET,SOURCE,FSTYPE "$POOL_MOUNTS/$pool" 2>/dev/null || true
        echo '@@fsmin'
        if mountpoint -q "$POOL_MOUNTS/$pool"; then
            btrfs inspect-internal min-dev-size "$POOL_MOUNTS/$pool" 2>/dev/null | awk 'NF { print $1 }' || true
        fi
        ;;
    pool-mend)
        # The watcher's mending (design 2.3 G1, G2): the kernel's checksum complaints about the pool's volume since a
        # journald cursor; a file's block mapped to Btrfs's logical address, that address to the volume's offset; the
        # 4 KiB pages of one stripe of one of the pool's own arrays; and ONE page rewritten under md's suspend, only
        # when the stripe is still exactly as it was read (its digest), read back after.
        [ $# -ge 2 ] || usage
        pool_name "$1"
        pool="$1"
        action="$2"
        shift 2
        mnt="$POOL_MOUNTS/$pool"
        lv="/dev/hoh_$pool/data"
        case "$action" in
            log)
                [ $# -eq 1 ] || usage
                cursor_plain='^[A-Za-z0-9=;_-]{1,250}$'
                [ "$1" = - ] || [[ "$1" =~ $cursor_plain ]] || refuse "'$1' is not a journal cursor"
                [ -e "$lv" ] || exit 0
                dm="$(basename "$(readlink -f "$lv")")"
                # A cursor the journal no longer holds (rotated away) reads this boot again: never nothing forever.
                since="--boot"
                if [ "$1" != - ] && journalctl -k -n 0 --no-pager "--after-cursor=$1" >/dev/null 2>&1; then
                    since="--after-cursor=$1"
                fi
                # From the cursor on, at most 200 complaints a look: the cursor handed back is the last entry read,
                # never one past a complaint that was not, so a flood is followed over several looks, never dropped.
                # AIDEV-NOTE: awk reads to the end without an early exit (SIGPIPE under pipefail kills the helper).
                journalctl -k --no-pager -o json "$since" 2>/dev/null \
                    | awk -v d="(device $dm)" -v most=200 '
                        { c = ""; if (match($0, /"__CURSOR":"[^"]*"/)) c = substr($0, RSTART + 12, RLENGTH - 13) }
                        done { next }
                        index($0, d) && (index($0, "csum failed") || index($0, "checksum error at logical")) {
                            if (n >= most) { done = 1; next }
                            m = ""; if (match($0, /"MESSAGE":"([^"\\]|\\.)*"/)) m = substr($0, RSTART + 11, RLENGTH - 12)
                            gsub(/\\"/, "\"", m); print m; n++ }
                        { last = c }
                        END { if (last != "") print "@@cursor " last }' || true
                ;;
            file)
                [ $# -eq 3 ] || usage
                for number in "$@"; do
                    [[ "$number" =~ ^[0-9]{1,19}$ ]] || refuse "'$number' is not a number"
                done
                mountpoint -q "$mnt" || refuse "$mnt is not mounted"
                base="$mnt"
                if [ "$1" != 5 ]; then
                    sub="$(btrfs inspect-internal subvolid-resolve "$1" "$mnt" 2>/dev/null || true)"
                    [ -n "$sub" ] || refuse "subvolume $1 of $pool is not known"
                    base="$mnt/$sub"
                fi
                path="$(btrfs inspect-internal inode-resolve "$2" "$base" 2>/dev/null | sed -n 1p || true)"
                case "$path" in
                    "$mnt"/*) ;;
                    *) refuse "inode $2 of $pool has no path" ;;
                esac
                printf 'PATH=%s\n' "${path#"$mnt"/}"
                filefrag -v -- "$path" 2>/dev/null | awk -v off="$3" '
                    /blocks of [0-9]+ bytes/ { match($0, /blocks of [0-9]+ bytes/); bs = substr($0, RSTART + 10, RLENGTH - 16) + 0
                        print "BLOCKSIZE=" bs; next }
                    /^ *[0-9]+: / && bs > 0 { line = $0; gsub(/\.\./, " ", line); gsub(/:/, " ", line); split(line, f, " ")
                        b = int(off / bs); if (!found && f[2] + 0 <= b && b <= f[3] + 0) { print "EXTENT=" f[2] " " f[4] " " f[6]; found = 1 } }' \
                    || true
                ;;
            where)
                [ $# -eq 1 ] && [[ "$1" =~ ^[0-9]{1,19}$ ]] || usage
                [ -e "$lv" ] || refuse "$lv does not exist"
                btrfs inspect-internal dump-tree -t chunk "$lv" 2>/dev/null | awk -v l="$1" '
                    /CHUNK_ITEM [0-9]+/ { match($0, /CHUNK_ITEM [0-9]+/); start = substr($0, RSTART + 11, RLENGTH - 11); len = ""; next }
                    /^[ \t]*length [0-9]+ owner/ { len = $2; type = ""; for (i = 1; i <= NF; i++) if ($i == "type") type = $(i + 1); next }
                    /^[ \t]*stripe 0 devid/ { if (!found && len != "" && start + 0 <= l + 0 && l + 0 < start + len) {
                        print "CHUNK=" start " " len " " $NF " " type; found = 1 } }' || true
                # LVM names a physical volume by whichever link it found (/dev/md/... or /dev/mdN): every device is
                # said by its kernel name here, as @@arrays says the pool's arrays.
                echo '@@pvs'
                pvs --noheadings --units b --nosuffix -o pv_name,vg_name,pe_start 2>/dev/null \
                    | awk -v g="hoh_$pool" '$2 == g { print $1, $3 }' | while read -r d s; do
                        printf '%s %s\n' "$(readlink -f "$d")" "$s"
                    done || true
                echo '@@extent'
                vgs --noheadings --units b --nosuffix -o vg_extent_size "hoh_$pool" 2>/dev/null || true
                echo '@@segments'
                lvs --noheadings --segments --units b --nosuffix -o seg_start,seg_size,seg_pe_ranges "hoh_$pool/data" \
                    2>/dev/null | while read -r a b c; do
                        case "$c" in /dev/*:*) printf '%s %s %s:%s\n' "$a" "$b" "$(readlink -f "${c%%:*}")" "${c#*:}" ;; esac
                    done || true
                echo '@@arrays'
                pool_arrays "$pool" | while read -r k d u; do
                    printf '%s %s %s %s %s %s\n' "$k" "$d" "$u" "$(cat "/sys/block/${d##*/}/md/raid_disks")" \
                        "$(cat "/sys/block/${d##*/}/md/chunk_size")" "$(cat "/sys/block/${d##*/}/md/layout")"
                done
                ;;
            read|write)
                [ $# -ge 3 ] || usage
                pool_number "$1"
                pool_uuid "$2"
                [[ "$3" =~ ^[0-9]{1,19}$ ]] && [ $(( $3 % 4096 )) -eq 0 ] || refuse "'$3' is not an offset of a page"
                # A write holds the pool's lock before it finds the array: no other arm stops or remakes it meanwhile.
                [ "$action" = read ] || pool_lock "$pool"
                md="$(pool_array "$pool" "$1" "$2")"
                [ -n "$md" ] || refuse "part $1 of $pool is not assembled"
                n="${md##*/}"
                [ "$(cat "/sys/block/$n/md/level")" = raid6 ] || refuse "$md is no RAID 6"
                raid="$(cat "/sys/block/$n/md/raid_disks")"
                chunk="$(cat "/sys/block/$n/md/chunk_size")"
                # The page lies inside every member's data: md's component size, in KiB.
                [ $(( $3 + 4096 )) -le $(( $(cat "/sys/block/$n/md/component_size") * 1024 )) ] \
                    || refuse "offset $3 is past the data of $md's members"
                if [ "$action" = read ]; then
                    [ $# -eq 3 ] || usage
                    printf 'RAID_DISKS=%s\nCHUNK=%s\nLAYOUT=%s\n' "$raid" "$chunk" "$(cat "/sys/block/$n/md/layout")"
                    pool_pages "$n" "$3"
                    exit 0
                fi
                [ $# -eq 6 ] || usage
                [[ "$4" =~ ^[0-9]{1,3}$ ]] && [ "$4" -lt "$raid" ] || refuse "'$4' is not a slot of $md"
                [[ "$5" =~ ^[0-9a-f]{64}$ ]] || refuse "'$5' is not a digest"
                [[ "$6" =~ ^[A-Za-z0-9+/]{5462}==$ ]] || refuse "the page is not 4096 bytes in base64"
                sys="/sys/block/$n/md"
                lo=$(( $3 / chunk * chunk * (raid - 2) / 512 ))
                hi=$(( lo + chunk * (raid - 2) / 512 ))
                # md holds every write to the stripe while it is suspended; released whatever ends the arm, and by the
                # next arm or look holding the lock when this one dies before its trap (pool_resume).
                trap 'pool_resume "$n"' EXIT
                echo "$lo" > "$sys/suspend_lo"
                echo "$hi" > "$sys/suspend_hi"
                pages="$(pool_pages "$n" "$3")"
                [ "$(printf '%s\n' "$pages" | grep '^PAGE_' | sort -t_ -k2,2n | sha256sum | cut -c1-64)" = "$5" ] \
                    || refuse "the stripe changed since it was read; nothing was written"
                node="$(printf '%s\n' "$pages" | sed -n "s/^SLOT_$4=//p")"
                [ -n "$node" ] || refuse "slot $4 of $md has no member in sync"
                skip=$(( ($(cat "$sys/dev-$node/offset") * 512 + $3) / 4096 ))
                printf '%s' "$6" | base64 -d | dd of="/dev/$node" bs=4096 count=1 seek="$skip" iflag=fullblock \
                    oflag=direct conv=notrunc status=none
                [ "$(dd if="/dev/$node" bs=4096 count=1 skip="$skip" iflag=direct status=none | base64 -w0)" = "$6" ] \
                    || refuse "slot $4 of $md does not read back as written"
                printf 'mended %s slot %s\n' "$md" "$4"
                ;;
            *) usage ;;
        esac
        ;;
    pool-check)
        # The standing checks (design 2.3 G2, G3): the pool's weekly scrub started in the background (its findings
        # reach the kernel's log, which pool-mend reads), or one part's array check, never on a degraded part and never
        # "repair": md only counts what does not match, and the watcher mends.
        [ $# -ge 2 ] || usage
        pool_name "$1"
        pool="$1"
        action="$2"
        shift 2
        if [ "$action" = scrub ] && [ $# -ge 1 ]; then
            # One drive of a pool of drives as they are (since 42), by its filesystem's UUID: its Btrfs scrub runs in a
            # transient unit of its own at the idle I/O class, so it outlives this call and a restart of Hohenheim (the
            # kernel's scrub ends with the process that asked it); status says the unit and btrfs's own account in
            # UTC, findings the kernel's lines naming a damaged block of that drive since an epoch second. Nothing here
            # repairs, moves or deletes a file.
            [ $# -eq 2 ] || [ $# -eq 3 ] || usage
            join_uuid "$1"
            mnt="$POOL_MOUNTS/.$pool/$1"
            unit="hohenheim-pool-check-$pool-$1"
            [ "$(findmnt -n -o FSTYPE,UUID "$mnt" 2>/dev/null | tr -s ' ' || true)" = "btrfs $1" ] \
                || refuse "the filesystem $1 of $pool is not mounted at $mnt"
            case "$2" in
                start|resume)
                    [ $# -eq 2 ] || usage
                    pool_lock "$pool"
                    if systemctl is-active -q "$unit"; then
                        echo running
                    else
                        systemctl reset-failed "$unit" >/dev/null 2>&1 || true
                        systemd-run --unit="$unit" --collect --quiet -p IOSchedulingClass=idle \
                            btrfs scrub "$2" -B -c 3 "$mnt" >/dev/null 2>&1 \
                            || refuse "the check of $1 of $pool could not start"
                        echo started
                    fi
                    ;;
                stop)
                    [ $# -eq 2 ] || usage
                    pool_lock "$pool"
                    btrfs scrub cancel "$mnt" >/dev/null 2>&1 || true
                    # Said stopped only once the scrub's unit has ended: the kernel lets go of it within seconds.
                    waited=0
                    while [ "$waited" -lt 30 ] && systemctl is-active -q "$unit"; do
                        sleep 1
                        waited=$((waited + 1))
                    done
                    ! systemctl is-active -q "$unit" || refuse "the check of $1 of $pool did not stop"
                    echo stopped
                    ;;
                status)
                    [ $# -eq 2 ] || usage
                    if systemctl is-active -q "$unit"; then echo '@@unit active'; else echo '@@unit inactive'; fi
                    LC_ALL=C TZ=UTC btrfs scrub status "$mnt" 2>/dev/null || true
                    echo '@@raw'
                    LC_ALL=C TZ=UTC btrfs scrub status -R "$mnt" 2>/dev/null || true
                    ;;
                findings)
                    [ $# -eq 3 ] && [[ "$3" =~ ^[0-9]{1,12}$ ]] || usage
                    dev="$(findmnt -n -o SOURCE "$mnt")"
                    dev="$(basename "$(readlink -f "${dev%%\[*}")")"
                    # At most 1000 lines; awk reads to the end without an early exit (SIGPIPE under pipefail).
                    journalctl -k --no-pager -o cat --since "@$3" 2>/dev/null \
                        | awk -v d="(device $dev)" -v e=" error at logical " -v p="(path: " -v most=1000 \
                            'index($0, d) && index($0, e) && index($0, p) { if (n < most) print; n++ }' || true
                    ;;
                *) usage ;;
            esac
            exit 0
        fi
        pool_lock "$pool"
        mnt="$POOL_MOUNTS/$pool"
        case "$action" in
            scrub)
                [ $# -eq 0 ] || usage
                [ "$(findmnt -n -o SOURCE "$mnt" 2>/dev/null || true)" = "/dev/mapper/hoh_$pool-data" ] \
                    || refuse "$mnt is not the pool's mounted filesystem"
                if btrfs scrub status "$mnt" 2>/dev/null | grep -q 'running'; then
                    echo running
                else
                    btrfs scrub start "$mnt" >/dev/null 2>&1 || refuse "the scrub of $pool could not start"
                    echo started
                fi
                ;;
            check)
                [ $# -eq 2 ] || usage
                pool_number "$1"
                pool_uuid "$2"
                md="$(pool_array "$pool" "$1" "$2")"
                [ -n "$md" ] || refuse "part $1 of $pool is not assembled"
                sys="/sys/block/${md##*/}/md"
                [ "$(cat "$sys/degraded")" = 0 ] || refuse "part $1 of $pool misses a member: no check now"
                action_now="$(cat "$sys/sync_action")"
                if [ "$action_now" = idle ]; then
                    echo check > "$sys/sync_action"
                    echo started
                else
                    echo "busy $action_now"
                fi
                ;;
            *) usage ;;
        esac
        ;;
    pool-join)
        # A pool of drives as they are (design D1 2A): drives holding Btrfs filesystems, each mounted by its UUID at
        # $POOL_MOUNTS/.<pool>/<uuid> and joined by mergerfs at $POOL_MOUNTS/<pool>, every mount point an empty
        # immutable directory first. read judges drives (by serial), touching nothing, and walks every file once for the
        # paths on two of them and the size of each top folder; look judges them without that walk; state reads the
        # members (by UUID) and the join; conflicts counts the paths on two mounted members; adopt writes the units,
        # mounts the members, moves every top folder of each into shared/<folder>/ there and mounts the join; open
        # joins exactly the members named, in that order (a mounted join gains a returning member last, at runtime, so
        # what apps saw stays); close
        # unmounts the join, its mount point left empty and immutable (lazily while a member is lost: what still holds a
        # file of it keeps that file, the place is empty at once), and lets go of every member whose drive is gone;
        # release takes every unit, rule and mount point away, the files on the drives untouched; lost is udev's, run
        # when a member leaves (join_units); watch is the controller's wait for a member leaving or coming back. Only a
        # filesystem on a disk root allowed a pool, whole or on its first partition, is ever mounted.
        # units writes an open pool's units again where they differ from this helper's text, never touching a mount.
        [ $# -ge 2 ] || usage
        pool_name "$1"
        pool="$1"
        action="$2"
        shift 2
        join="$POOL_MOUNTS/$pool"
        members="$POOL_MOUNTS/.$pool"
        case "$action" in
            read|look)
                [ $# -ge 1 ] || usage
                # Without btrfs no subvolume or snapshot could be listed, and a drive holding one would read as plain.
                command -v btrfs >/dev/null 2>&1 || refuse "btrfs is not installed, so no drive can be judged"
                READ_POINTS=()
                READ_IDS=()
                READ_TEMPS=()
                trap join_read_done EXIT
                for serial in "$@"; do
                    join_read "$serial"
                done
                # look is read without the walk over every file: what a making confirmed against a reading compares.
                if [ "$action" = read ]; then
                    pairs=()
                    for at in ${READ_POINTS[@]+"${!READ_POINTS[@]}"}; do
                        pairs+=("${READ_IDS[$at]}" "${READ_POINTS[$at]}")
                    done
                    join_conflicts sizes ${pairs[@]+"${pairs[@]}"}
                fi
                ;;
            state)
                for uuid in "$@"; do
                    join_uuid "$uuid"
                    there=away
                    if [ -L "/dev/disk/by-uuid/$uuid" ] && [ -b "$(readlink -f "/dev/disk/by-uuid/$uuid")" ]; then
                        there=present
                    fi
                    if mountpoint -q -- "$members/$uuid" 2>/dev/null; then
                        printf '@@member %s %s mounted\n' "$uuid" "$there"
                        line="$(df -B1 --output=size,used -- "$members/$uuid" 2>/dev/null | tail -n 1 | tr -s ' ' \
                            | sed 's/^ //' || true)"
                        [ -z "$line" ] || printf '@@space %s %s\n' "$uuid" "$line"
                        # How many folders lie at the member's root beside shared/: a top folder the adoption did not
                        # move (a drive lost before its moves were written) is in no folder of the pool, so its files
                        # do not show there.
                        outside="$(set +f; n=0; for entry in "$members/$uuid"/*; do
                            if [ -d "$entry" ] && [ ! -L "$entry" ] && [ "${entry##*/}" != shared ]; then
                                n=$((n + 1))
                            fi
                        done; echo "$n")"
                        printf '@@outside %s %s\n' "$uuid" "$outside"
                    else
                        printf '@@member %s %s unmounted\n' "$uuid" "$there"
                    fi
                    [ ! -f "$POOL_LOST/$pool/$uuid" ] || printf '@@lost %s %s\n' "$uuid" "$(cat -- "$POOL_LOST/$pool/$uuid")"
                done
                if mountpoint -q -- "$join" 2>/dev/null; then
                    printf '@@join mounted\n'
                    printf '@@branches %s\n' "$(getfattr --only-values -n user.mergerfs.branches -- \
                        "$join/.mergerfs" 2>/dev/null || true)"
                    printf '@@passthrough %s\n' "$(getfattr --only-values -n user.mergerfs.passthrough.io -- \
                        "$join/.mergerfs" 2>/dev/null || true)"
                else
                    printf '@@join closed\n'
                    case "$(lsattr -d -- "$join" 2>/dev/null | cut -d ' ' -f 1 || true)" in
                        *i*) printf '@@immutable yes\n' ;;
                        *) printf '@@immutable no\n' ;;
                    esac
                fi
                ;;
            conflicts)
                points=()
                for uuid in "$@"; do
                    join_uuid "$uuid"
                    mountpoint -q -- "$members/$uuid" || refuse "member $uuid of pool $pool is not mounted"
                    points+=("$uuid" "$members/$uuid")
                done
                join_conflicts count ${points[@]+"${points[@]}"}
                ;;
            adopt|open)
                if [ "$action" = adopt ]; then
                    [ $# -ge 3 ] || usage
                    folder="$1"
                    group="$2"
                    shift 2
                    [[ "$folder" =~ ^[a-z][a-z0-9_-]{0,62}$ ]] || refuse "'$folder' is not a shared folder's name"
                    [ "$group" = - ] || shared_group "$group"
                fi
                [ $# -ge 1 ] || usage
                pool_lock "$pool"
                for uuid in "$@"; do
                    join_uuid "$uuid"
                    join_member "$uuid"
                    [ -n "$MEMBER" ] || refuse "the filesystem $uuid of pool $pool is not there"
                done
                join_point "$join"
                mkdir -p -- "$members" || refuse "$members cannot be made"
                for uuid in "$@"; do
                    join_point "$members/$uuid"
                done
                join_units "$pool" "$@"
                branches=""
                if mountpoint -q -- "$join"; then
                    branches="$(getfattr --only-values -n user.mergerfs.branches -- "$join/.mergerfs" 2>/dev/null)" \
                        || refuse "the members of the join of $pool cannot be read"
                fi
                for uuid in "$@"; do
                    join_unit "$members/$uuid"
                    # A member whose mount failed (its time ran out at boot) while its drive is there mounts again.
                    systemctl reset-failed "$UNIT" >/dev/null 2>&1 || true
                    systemctl start "$UNIT" || refuse "the filesystem $uuid could not be mounted"
                    mountpoint -q -- "$members/$uuid" || refuse "the filesystem $uuid is not mounted at $members/$uuid"
                    if [ "$action" = adopt ]; then
                        join_adopt "$members/$uuid" "$folder" "$group"
                    fi
                    if [ -n "$branches" ]; then
                        case ":$branches:" in
                            *":$members/$uuid="*) ;;
                            *) setfattr -n user.mergerfs.branches -v "+>$members/$uuid" -- "$join/.mergerfs" \
                                || refuse "the filesystem $uuid could not join pool $pool" ;;
                        esac
                    fi
                done
                if ! mountpoint -q -- "$join"; then
                    systemctl reset-failed "$JOIN_UNIT" >/dev/null 2>&1 || true
                    systemctl start "$JOIN_UNIT" || refuse "the join of pool $pool could not be mounted"
                fi
                mountpoint -q -- "$join" || refuse "the join of pool $pool is not mounted"
                # The members joined are there again: their marks of a loss are spent.
                for uuid in "$@"; do
                    rm -f -- "$POOL_LOST/$pool/$uuid"
                done
                echo "$action"ed
                ;;
            close)
                [ $# -eq 0 ] || usage
                pool_lock "$pool"
                join_unit "$join"
                nfs_leaves "$join"
                systemctl stop "$UNIT" >/dev/null 2>&1 || true
                if mountpoint -q -- "$join"; then
                    umount -- "$join" 2>/dev/null || { join_lost "$pool" && umount -l -- "$join"; } \
                        || refuse "$join is in use, so pool $pool stays open"
                fi
                join_point "$join"
                # A member whose drive is gone holds a filesystem nothing can write any more; it is let go of lazily (its
                # join may still be held by a reader) so the drive, back, is mounted anew at an empty, immutable place.
                (set +f
                for point in "$members"/*; do
                    mountpoint -q -- "$point" 2>/dev/null || continue
                    source="$(findmnt -n -o SOURCE --mountpoint "$point" 2>/dev/null || true)"
                    [ ! -b "$source" ] || continue
                    umount -l -- "$point" || refuse "$point could not be let go of"
                    join_point "$point"
                done) || exit 77
                echo closed
                ;;
            release)
                pool_lock "$pool"
                for uuid in "$@"; do
                    join_uuid "$uuid"
                done
                # The pool's folders leave the ledger with it; read off each member while it is still mounted (also
                # when the pool is closed), the inner groups their writers mapped beside each folder's own
                # (volume-group map). Their files keep every group.
                inner="$(for uuid in "$@"; do
                    ! mountpoint -q -- "$members/$uuid" \
                        || find "$members/$uuid/shared" -mindepth 2 -maxdepth 2 -type d -printf '%G\n' 2>/dev/null \
                        || true
                done | sort -un)"
                # Nothing is forgotten before every mount let go: a mount that does not let go leaves the units and the
                # boot's target as they were, so the pool opens again at its next look or boot.
                join_unit "$join"
                nfs_leaves "$join"
                systemctl stop "$UNIT" >/dev/null 2>&1 || true
                ! mountpoint -q -- "$join" || refuse "$join is in use, so pool $pool stays"
                for uuid in "$@"; do
                    join_unit "$members/$uuid"
                    systemctl stop "$UNIT" >/dev/null 2>&1 || true
                    ! mountpoint -q -- "$members/$uuid" || refuse "$members/$uuid is in use, so pool $pool stays"
                done
                systemctl disable "hohenheim-pool-$pool.target" >/dev/null 2>&1 || true
                for uuid in "$@"; do
                    join_unit "$members/$uuid"
                    rm -f -- "/etc/systemd/system/$UNIT"
                    join_unit "/dev/disk/by-uuid/$uuid"
                    rm -f -- "/etc/systemd/system/${UNIT%.mount}.device.d/hohenheim-pool.conf"
                    rmdir -- "/etc/systemd/system/${UNIT%.mount}.device.d" 2>/dev/null || true
                    join_unit "$members/$uuid"
                    if [ -d "$members/$uuid" ]; then
                        chattr -i -- "$members/$uuid" 2>/dev/null || true
                        rmdir -- "$members/$uuid" 2>/dev/null || true
                    fi
                done
                join_unit "$join"
                rm -f -- "/etc/systemd/system/$UNIT" "/etc/systemd/system/hohenheim-pool-$pool.target"
                systemctl daemon-reload || true
                if [ -d "$join" ]; then
                    chattr -i -- "$join" 2>/dev/null || true
                    rmdir -- "$join" 2>/dev/null || true
                fi
                rmdir -- "$members" 2>/dev/null || true
                # The numbers of its folders go back (their mapping first, as volume-group release gives one back),
                # unless another folder's ledger line holds one too.
                shared_ledger ""
                kept=""
                gone="$inner"
                if [ -e "$SHARED_GROUPS" ]; then
                    while read -r group path; do
                        case "$path" in
                            "$join"/shared/*) gone="$gone $group" ;;
                            *) kept="$kept$group $path"$'\n' ;;
                        esac
                    done < "$SHARED_GROUPS"
                fi
                held=" $(printf '%s' "$kept" | cut -d ' ' -f 1 | tr '\n' ' ') "
                for group in $gone; do
                    [[ "$group" =~ ^[1-9][0-9]{0,4}$ ]] || continue
                    [ "$group" -ge "$SHARED_GROUP_FIRST" ] && [ "$group" -le "$SHARED_GROUP_LAST" ] || continue
                    case "$held" in *" $group "*) continue ;; esac
                    subgid_drop "$group"
                done
                [ ! -e "$SHARED_GROUPS" ] || replace_file "$SHARED_GROUPS" "$kept" 0644
                rm -f -- "/etc/udev/rules.d/90-hohenheim-pool-$pool.rules"
                udevadm control --reload 2>/dev/null || true
                (set +f; rm -f -- "$POOL_LOST/$pool"/*)
                rmdir -- "$POOL_LOST/$pool" 2>/dev/null || true
                echo released
                ;;
            lost)
                # udev's, the moment a member's filesystem leaves: every branch of the mounted join takes no new file
                # (an append to an open one still lands, D1 E7) and a mark says when, for the next look. No lock is
                # taken, so an arm at work on the pool does not hold this back.
                [ $# -eq 1 ] || usage
                join_uuid "$1"
                mkdir -p -m 0700 -- "$POOL_LOST/$pool" || refuse "the mark of pool $pool cannot be made"
                date +%s > "$POOL_LOST/$pool/$1" || refuse "the mark of pool $pool cannot be written"
                if mountpoint -q -- "$join"; then
                    branches="$(getfattr --absolute-names --only-values -n user.mergerfs.branches -- \
                        "$join/.mergerfs" 2>/dev/null)" || refuse "the members of the join of $pool cannot be read"
                    setfattr -n user.mergerfs.branches \
                        -v "$(printf '%s' "$branches" | sed -E 's/=[A-Z]+(,[^:]*)?(:|$)/=NC\1\2/g')" -- \
                        "$join/.mergerfs" || refuse "the join of $pool still takes new files"
                fi
                echo lost
                ;;
            watch)
                # The controller's wait for a member leaving or coming back: returns once what the join and the members
                # named are (join_watched) differs from <known>, as this arm printed it last ("-" for never), or once
                # <seconds> passed, printing "@@watch <what they are>". Touches nothing and takes no lock.
                [ $# -ge 3 ] || usage
                join_wait "$@"
                ;;
            units)
                # An open pool's units brought to this helper's text (their mount time limit) without touching a mount:
                # written only where they differ (join_units), the members named in the join's order. Prints "units
                # current" or "units written".
                [ $# -ge 1 ] || usage
                for uuid in "$@"; do
                    join_uuid "$uuid"
                done
                pool_lock "$pool"
                if join_units_current "$pool" "$@"; then
                    echo "units current"
                else
                    join_units "$pool" "$@"
                    echo "units written"
                fi
                ;;
            *) usage ;;
        esac
        ;;
    pool-admit)
        # An operator's allowance of one more whole disk for a pool, by serial: what a making that named the drive under
        # confirm asks first. The disk is read back and refused while the system, a mount, an array or a volume holds
        # it; its serial is then kept in POOL_ADMITTED, which pool_disk honours as it does the installer's --pool-drive.
        # Nothing on the disk is touched.
        [ $# -eq 1 ] || usage
        serial="$1"
        pool_disk "$serial" any
        one_free
        one_unowned
        while read -r k label start size; do
            case "$label" in
                hoh-*) refuse "partition $k of $DISK is a part of one of Hohenheim's pools ($label)" ;;
            esac
        done <<< "$(pool_layout)"
        if [ -f "$POOL_ADMITTED" ] && grep -qxF -- "$serial" "$POOL_ADMITTED"; then
            printf 'already %s\n' "$serial"
            exit 0
        fi
        exec 8>/run/hohenheim-pool-admitted.lock || refuse "the lock of the allowed disks cannot be opened"
        flock -w 30 8 || refuse "another arm writes the allowed disks now"
        mkdir -p -m 0755 -- "${POOL_ADMITTED%/*}" || refuse "${POOL_ADMITTED%/*} cannot be made"
        held=""
        [ ! -f "$POOL_ADMITTED" ] || held="$(cat -- "$POOL_ADMITTED")"
        replace_file "$POOL_ADMITTED" "${held:+$held$'\n'}$serial"$'\n' 0644
        printf 'admitted %s\n' "$serial"
        ;;
    pool-one)
        # A pool of one whole drive: erased, one partition hoh-<pool>-one over all of it, XFS on that, mounted with
        # project quotas at $POOL_MOUNTS/<pool> by the pool's own unit (one_unit_files). read says what a drive holds,
        # touching nothing and whether or not a pool may use it (one_read); make erases a drive a pool may use and
        # nothing holds, makes the filesystem and mounts it, and finds one it made already as it is ("already"); state
        # reads the filesystem (by UUID) and the place; open mounts it; close unmounts it (lazily while its drive is
        # gone), the place left empty and immutable; watch is the controller's wait for the drive leaving or coming back;
        # release takes the units and the place away and gives the drive back empty. Prints "made|already <uuid>",
        # "opened", "closed" and "released empty|away".
        [ $# -ge 2 ] || usage
        pool_name "$1"
        pool="$1"
        action="$2"
        shift 2
        join="$POOL_MOUNTS/$pool"
        case "$action" in
            read)
                [ $# -ge 1 ] || usage
                for serial in "$@"; do
                    one_read "$serial"
                done
                ;;
            make)
                [ $# -eq 1 ] || usage
                pool_lock "$pool"
                pool_disk "$1"
                part=""
                k="$(pool_layout)"
                if [ "$(printf '%s\n' "$k" | cut -d ' ' -f 1,2)" = "1 hoh-$pool-one" ]; then
                    part="/dev/$(pool_partition_name 1)"
                    [ "$(blkid -p -o value -s TYPE "$part" 2>/dev/null || true)" = xfs ] || part=""
                fi
                if [ -n "$part" ]; then
                    said=already
                else
                    one_free
                    one_unowned
                    while read -r k label start size; do
                        case "$label" in
                            hoh-*) [ "$label" = "hoh-$pool-one" ] || refuse "$DISK carries a part of another pool ($label)" ;;
                        esac
                    done <<< "$(pool_layout)"
                    (set +f; for p in /sys/block/"$DISK_NAME"/*/partition; do
                        if [ -f "$p" ]; then d="${p%/partition}"; wipefs --all --quiet "/dev/${d##*/}"; fi
                    done)
                    wipefs --all --quiet "$DISK"
                    sgdisk --zap-all "$DISK" >/dev/null
                    sgdisk --new=1:0:0 --typecode=1:8300 --change-name=1:"hoh-$pool-one" "$DISK" >/dev/null
                    udevadm settle
                    [ "$(pool_layout | cut -d ' ' -f 1,2)" = "1 hoh-$pool-one" ] || refuse "$DISK was not cut as asked"
                    part="/dev/$(pool_partition_name 1)"
                    for ((i = 0; i < 20; i++)); do [ -b "$part" ] && break; sleep 0.5; done
                    [ -b "$part" ] || refuse "$part did not appear"
                    mkfs.xfs -f -q -- "$part" >/dev/null || refuse "no XFS filesystem could be made on $part"
                    udevadm settle
                    said=made
                fi
                uuid="$(blkid -p -o value -s UUID "$part")"
                join_uuid "$uuid"
                for ((i = 0; i < 20; i++)); do [ -L "/dev/disk/by-uuid/$uuid" ] && break; sleep 0.5; done
                one_open "$pool" "$uuid"
                printf '%s %s\n' "$said" "$uuid"
                ;;
            state)
                [ $# -eq 1 ] || usage
                join_uuid "$1"
                there=away
                if [ -L "/dev/disk/by-uuid/$1" ] && [ -b "$(readlink -f "/dev/disk/by-uuid/$1")" ]; then
                    there=present
                fi
                one_source "$join"
                if [ -n "$SOURCE" ]; then
                    printf '@@member %s %s mounted\n' "$1" "$there"
                    line="$(df -B1 --output=size,used -- "$join" 2>/dev/null | tail -n 1 | tr -s ' ' | sed 's/^ //' || true)"
                    [ -z "$line" ] || printf '@@space %s %s\n' "$1" "$line"
                    printf '@@join mounted\n'
                else
                    printf '@@member %s %s unmounted\n' "$1" "$there"
                    printf '@@join closed\n'
                fi
                ;;
            open)
                [ $# -eq 1 ] || usage
                join_uuid "$1"
                pool_lock "$pool"
                one_member "$pool" "$1"
                [ -n "$MEMBER" ] || refuse "the filesystem $1 of pool $pool is not there"
                one_open "$pool" "$1"
                echo opened
                ;;
            close)
                [ $# -eq 0 ] || usage
                pool_lock "$pool"
                join_unit "$join"
                nfs_leaves "$join"
                systemctl stop "$UNIT" >/dev/null 2>&1 || true
                one_source "$join"
                if [ -n "$SOURCE" ]; then
                    # The device gone, the filesystem is let go of lazily; -c, as its place answers no stat.
                    umount -c -- "$join" 2>/dev/null || { [ ! -b "$SOURCE" ] && umount -l -c -- "$join"; } \
                        || refuse "$join is in use, so pool $pool stays open"
                fi
                join_point "$join"
                echo closed
                ;;
            watch)
                [ $# -eq 3 ] || usage
                join_wait "$@"
                ;;
            release)
                [ $# -eq 2 ] || usage
                [ "$2" = - ] || join_uuid "$2"
                pool_lock "$pool"
                # Nothing is forgotten before the mount let go: a mount that does not leaves the units as they were.
                join_unit "$join"
                nfs_leaves "$join"
                systemctl stop "$UNIT" >/dev/null 2>&1 || true
                one_source "$join"
                [ -z "$SOURCE" ] || refuse "$join is in use, so pool $pool stays"
                systemctl disable "hohenheim-pool-$pool.target" >/dev/null 2>&1 || true
                rm -f -- "/etc/systemd/system/$UNIT" "/etc/systemd/system/hohenheim-pool-$pool.target"
                if [ "$2" != - ]; then
                    join_unit "/dev/disk/by-uuid/$2"
                    rm -f -- "/etc/systemd/system/${UNIT%.mount}.device.d/hohenheim-pool.conf"
                    rmdir -- "/etc/systemd/system/${UNIT%.mount}.device.d" 2>/dev/null || true
                fi
                systemctl daemon-reload || true
                if [ -d "$join" ]; then
                    chattr -i -- "$join" 2>/dev/null || true
                    rmdir -- "$join" 2>/dev/null || true
                fi
                pool_disk "$1" absent-ok
                if [ -z "$DISK" ]; then
                    echo "released away"
                    exit 0
                fi
                one_free
                while read -r k label start size; do
                    [ -n "$k" ] || continue
                    [ "$label" = "hoh-$pool-one" ] || refuse "partition $k of $DISK is not pool $pool's ($label)"
                done <<< "$(pool_layout)"
                (set +f; for p in /sys/block/"$DISK_NAME"/*/partition; do
                    if [ -f "$p" ]; then d="${p%/partition}"; wipefs --all --quiet "/dev/${d##*/}"; fi
                done)
                wipefs --all --quiet "$DISK"
                sgdisk --zap-all "$DISK" >/dev/null
                udevadm settle
                echo "released empty"
                ;;
            *) usage ;;
        esac
        ;;
    programs-install)
        # The programs Hohenheim asks for by NAME, every one a program of PROGRAM_PACKAGES, each name checked before
        # anything is installed; then one package at a time from the distribution's archive, noninteractive and
        # bounded, and one install of programs at a time on this machine. Says per program: installed, present, or
        # failed with the package manager's last line. The package manager reads nothing: with the caller's stdin
        # open it waited after "Setting up" until its time ran out (seen in a Debian 13 container, 2026-12-05).
        [ $# -ge 1 ] || usage
        command -v apt-get >/dev/null 2>&1 || refuse "this machine has no apt-get: programs are installed on Debian only"
        for program in "$@"; do
            program_package "$program"
        done
        exec 9>/run/hohenheim-programs.lock || refuse "the lock of program installs cannot be opened"
        flock -n 9 || refuse "another install of programs works on this machine now"
        updated="no"
        brought=" "
        for program in "$@"; do
            program_package "$program"
            if command -v "$program" >/dev/null 2>&1; then
                case "$brought" in
                    *" $PACKAGE "*) echo "installed $program" ;;
                    *) echo "present $program" ;;
                esac
                continue
            fi
            # The vpn step's client comes from NetBird's own repository at its pinned version, and this helper notes
            # that it installed it: vpn-route enrolls, stops and removes no client it did not install.
            pin=""
            target="$PACKAGE"
            if [ "$PACKAGE_STEP" = vpn ]; then
                if ! netbird_source; then
                    echo "failed $program $NETBIRD_SAID"
                    continue
                fi
                pin="=$NETBIRD_VERSION"
                updated="no"
            fi
            # mergerfs comes from its own release, the one file pinned above, never from Debian's archive.
            if [ "$PACKAGE_STEP" = join ] && [ "$PACKAGE" = mergerfs ]; then
                if ! mergerfs_release; then
                    echo "failed $program $MERGERFS_SAID"
                    continue
                fi
                target="$MERGERFS_FILE"
            fi
            # Samba starts smbd as it is installed, with Debian's own smb.conf (every home, every address) and again
            # at each boot: its units are masked first, so nothing listens until files-serve's first write unmasks
            # smbd with Hohenheim's settings in force.
            if [ "$PACKAGE_STEP" = serve ] && [ "$PACKAGE" = samba ] \
                    && ! systemctl mask --quiet smbd nmbd samba-ad-dc >/dev/null 2>&1; then
                echo "failed $program its service could not be kept from starting before Hohenheim's settings"
                continue
            fi
            # nfsd starts as it is installed, as Samba does, and brings rpcbind along, which opens port 111.
            if [ "$PACKAGE_STEP" = serve ] && [ "$PACKAGE" = nfs-kernel-server ] && ! nfs_install_closed; then
                echo "failed $program its services could not be kept from starting before Hohenheim's settings"
                continue
            fi
            # auditd starts as it is installed and writes a log of its own: kept from it, as Hohenheim runs it in a unit
            # of its own (ssh-recording).
            if [ "$PACKAGE_STEP" = record ] && ! systemctl mask --quiet auditd.service audit-rules.service >/dev/null 2>&1; then
                echo "failed $program its service could not be kept from starting"
                continue
            fi
            if [ "$updated" = "no" ]; then
                timeout 300 apt-get update -q </dev/null >/dev/null 2>&1 || true
                updated="yes"
            fi
            said=""
            if said="$(DEBIAN_FRONTEND=noninteractive timeout 600 apt-get install -y -q -o DPkg::Lock::Timeout=120 \
                    -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "$target$pin" </dev/null 2>&1)" \
                    && command -v "$program" >/dev/null 2>&1; then
                brought="$brought$PACKAGE "
                mkdir -p -m 0755 -- "$PROGRAMS_INSTALLED"
                : > "$PROGRAMS_INSTALLED/$PACKAGE"
                if [ "$PACKAGE_STEP" = vpn ]; then
                    mkdir -p "$VPN_ROUTE_DIR"
                    : > "$VPN_ROUTE_DIR/installed"
                fi
                echo "installed $program"
            else
                # A client that did not install leaves no repository behind it either.
                if [ "$PACKAGE_STEP" = vpn ]; then
                    rm -f "$NETBIRD_SOURCES" "$NETBIRD_KEYRING"
                fi
                echo "failed $program $(printf '%s\n' "$said" | awk 'NF { last = $0 } END { print last }')"
            fi
        done
        ;;
    device-aside)
        # The cards this machine leaves alone from its first moment, each one a virtual machine is given whole: the
        # list, the initramfs hook and script that set driver_override=vfio-pci for every listed card whose maker and
        # model still match before any driver loads, then the distribution's own rebuild of every initramfs, each read
        # back. A card no driver holds now goes to vfio-pci at once; one a driver holds keeps it until the machine
        # restarts. A card this machine needs for itself is refused by its own reading (card_not_needed). remove takes
        # a card off the list: the machine's own driver takes it again at its next start.
        [ $# -eq 3 ] || usage
        aside_action="$1"
        address="$2"
        ids="$3"
        case "$aside_action" in add|remove) ;; *) usage ;; esac
        pci_address "$address"
        plain_ids='^[0-9a-f]{4}:[0-9a-f]{4}$'
        [[ "$ids" =~ $plain_ids ]] || refuse "'$ids' is not <vendor>:<device>"
        [ -d /etc/initramfs-tools/scripts ] \
            || refuse "this machine does not build its initramfs with initramfs-tools, so no card can be left alone from its start; nothing was done"
        command -v update-initramfs >/dev/null 2>&1 \
            || refuse "update-initramfs is not installed, so no card can be left alone from the moment this machine starts; nothing was done"
        command -v lsinitramfs >/dev/null 2>&1 \
            || refuse "lsinitramfs is not installed, so what the initramfs carries cannot be read back; nothing was done"
        dev="/sys/bus/pci/devices/$address"
        if [ "$aside_action" = add ]; then
            [ -e "$dev" ] || refuse "this machine has no PCI device at $address; nothing was done"
            [ "$(cat "$dev/vendor"):$(cat "$dev/device")" = "0x${ids%%:*}:0x${ids#*:}" ] \
                || refuse "the card at $address is no $ids; nothing was done"
            card_not_needed "$address"
        fi
        exec 8>/run/hohenheim-devices.lock || refuse "the lock of the cards set aside cannot be opened"
        flock -w 120 8 || refuse "another change of the cards set aside works on this machine now; nothing was done"
        kept=""
        if [ -f "$DEVICES_ASIDE" ]; then
            kept="$(awk -v a="$address" 'NF == 2 && $1 != a' "$DEVICES_ASIDE")"
        fi
        if [ "$aside_action" = add ]; then
            kept="$(printf '%s\n%s %s\n' "$kept" "$address" "$ids" | awk 'NF == 2' | sort -u)"
        fi
        devices_file "$DEVICES_ASIDE" 0644 "$kept"
        devices_file "$DEVICES_HOOK" 0755 "$(devices_hook)"
        devices_file "$DEVICES_SCRIPT" 0755 "$(devices_script)"
        if ! said="$(update-initramfs -u -k all 2>&1)"; then
            refuse "the list of cards set aside was written, but update-initramfs failed, so the next start does not read it yet: $(printf '%s\n' "$said" | awk 'NF { last = $0 } END { print last }')"
        fi
        [ "$(cat "$DEVICES_ASIDE")" = "$kept" ] || refuse "$DEVICES_ASIDE does not read back as written"
        images="$(set +f; ls -1 /boot/initrd.img-* 2>/dev/null || true)"
        [ -n "$images" ] || refuse "no initramfs is found under /boot after its rebuild"
        for image in $images; do
            listed="$(lsinitramfs "$image" 2>/dev/null)" \
                || refuse "the list of cards set aside was written, but $image cannot be read back with lsinitramfs"
            case "$listed" in
                *"scripts/init-top/hohenheim-devices-aside"*) ;;
                *) refuse "$image does not carry the script that leaves the cards alone" ;;
            esac
            if [ -n "$kept" ]; then
                case "$listed" in
                    *"${DEVICES_ASIDE#/}"*) ;;
                    *) refuse "$image does not carry the list of cards set aside" ;;
                esac
            fi
            printf 'image %s\n' "$image"
        done
        if [ "$aside_action" = add ]; then
            if ! printf 'vfio-pci\n' 2>/dev/null > "$dev/driver_override"; then
                printf 'unbound %s its driver override cannot be written now; it is left alone from the next start\n' \
                    "$address"
            elif [ ! -e "$dev/driver" ]; then
                if ! modprobe vfio-pci 2>/dev/null \
                        || ! printf '%s\n' "$address" 2>/dev/null > /sys/bus/pci/drivers_probe; then
                    printf 'unbound %s vfio-pci could not take it now\n' "$address"
                fi
            fi
        elif [ -e "$dev/driver_override" ]; then
            printf '\n' > "$dev/driver_override"
        fi
        driver=none
        if [ -e "$dev/driver" ]; then
            driver="$(basename "$(readlink -f "$dev/driver")")"
        fi
        printf '%s\n' "$kept" | awk 'NF == 2 { print "aside " $1 " " $2 }'
        printf 'driver %s %s\n' "$address" "$driver"
        ;;
    device-start)
        # The kernel setting an Intel processor's machine needs to keep a card apart, written as a drop-in of GRUB's
        # own defaults and read back from the configuration GRUB's own update writes; it takes effect at the machine's
        # next start. A machine that does not start through GRUB, has no Intel processor (AMD's keeps cards apart
        # unless switched off) or whose firmware offers no DMAR table is refused in words before anything is written.
        [ $# -eq 0 ] || usage
        grep -q 'BOOT_IMAGE=' /proc/cmdline && [ -f /boot/grub/grub.cfg ] \
            || refuse "this machine does not start through GRUB, so the kernel setting that keeps a card apart cannot be written; nothing was done"
        command -v update-grub >/dev/null 2>&1 \
            || refuse "update-grub is not installed, so the kernel setting that keeps a card apart cannot be written; nothing was done"
        grep -q '^vendor_id[[:space:]]*: GenuineIntel' /proc/cpuinfo \
            || refuse "this machine's processor is no Intel one, whose kernel keeps a card apart unless its firmware switches that off; nothing was done"
        [ -e /sys/firmware/acpi/tables/DMAR ] \
            || refuse "this machine's firmware offers no way to keep a card apart (it has no DMAR table): switch it on there first; nothing was done"
        devices_file "$DEVICES_START" 0644 "$(printf '%s\n' \
            '# Written by hohenheim-helper device-start; do not edit: the kernel setting that keeps a card apart.' \
            "GRUB_CMDLINE_LINUX=\"\${GRUB_CMDLINE_LINUX} $DEVICES_START_PARAMETER\"")"
        if ! said="$(update-grub 2>&1)"; then
            refuse "the kernel setting was written, but update-grub failed, so the next start does not carry it yet: $(printf '%s\n' "$said" | awk 'NF { last = $0 } END { print last }')"
        fi
        grep -q "$DEVICES_START_PARAMETER" /boot/grub/grub.cfg \
            || refuse "the configuration update-grub wrote does not carry $DEVICES_START_PARAMETER"
        printf 'written %s\n' "$DEVICES_START_PARAMETER"
        if grep -qw "$DEVICES_START_PARAMETER" /proc/cmdline; then
            echo 'running yes'
        else
            echo 'running no'
        fi
        ;;
    server-restart)
        # Restarts this machine through systemd, nothing else: ten seconds on, so whoever asked hears the answer before
        # the machine goes, read back from the timer systemd keeps for it. A restart already scheduled is the one asked.
        # The timer's accuracy is a second: at systemd's default minute it waited 52 s (pxa-p2, 2026-12-05).
        [ $# -eq 0 ] || usage
        if ! systemctl is-active --quiet "$RESTART_UNIT.timer"; then
            systemctl reset-failed "$RESTART_UNIT.timer" "$RESTART_UNIT.service" >/dev/null 2>&1 || true
            systemd-run --quiet --unit="$RESTART_UNIT" --description="Hohenheim: restart this machine" \
                --on-active=10 --timer-property=AccuracySec=1s "$(command -v systemctl)" reboot >/dev/null 2>&1 \
                || refuse "systemd could not schedule the restart; nothing was done"
        fi
        systemctl is-active --quiet "$RESTART_UNIT.timer" || refuse "the restart is not scheduled; nothing was done"
        echo 'restarting in 10 seconds'
        ;;
    screen-read)
        # Read only: this machine's display connectors, each connected or not with the size it draws at, what its own
        # screen shows (console, page or nothing), whether the unit that draws a page or keeps it dark runs now, and
        # (since 31) whether its graphics driver was switched off at its start and which graphics cards no driver drives.
        [ $# -eq 0 ] || usage
        screen_displays
        screen_state
        screen_graphics
        screen_backlight
        screen_boot
        ;;
    screen-show)
        # What this machine's own screen shows: its console (the unit stops and is disabled, the page's address
        # forgotten), a page (one kiosk browser full screen on a terminal of its own, with an empty profile every
        # start, silent; its address read from stdin, never an argument and never printed, and a page given none
        # shows the one given before), or nothing (the same compositor holds the display with every output switched
        # off). The account it runs as has no password, shell or home; the compositor reads no input device, so no key
        # or pointer reaches a page, and the key that restarts the machine is switched off while the unit runs. Read
        # back from the unit; a page whose Hohenheim does not answer from this machine fails its start and the console
        # shows until it does.
        [ $# -eq 1 ] || usage
        shows="$1"
        case "$shows" in console|page|nothing) ;; *) usage ;; esac
        address=""
        if [ "$shows" = page ]; then
            IFS= read -r -n 4096 address || true
            plain_address='^https?://[A-Za-z0-9._~:/?#@!$&()*+,;=%-]{1,4080}$'
            if [ -n "$address" ] && ! [[ "$address" =~ $plain_address ]]; then
                refuse "the page's address is no plain http or https address; nothing was done"
            fi
        fi
        exec 7>/run/hohenheim-screen.lock || refuse "the lock of this machine's screen cannot be opened"
        flock -w 60 7 || refuse "another change of this machine's screen works now; nothing was done"
        if [ "$shows" = console ]; then
            if systemctl is-enabled --quiet "$SCREEN_UNIT.service" 2>/dev/null \
                    || systemctl is-active --quiet "$SCREEN_UNIT.service" 2>/dev/null; then
                systemctl disable --now --quiet "$SCREEN_UNIT.service" \
                    || refuse "the unit that draws on this machine's screen could not be stopped"
            fi
            rm -f "$SCREEN_HOME/user.js" "$SCREEN_HOME/answer" "$SCREEN_HOME/away.js"
            screen_state
            exit 0
        fi
        if [ "$shows" = page ] && [ -z "$address" ] && [ ! -s "$SCREEN_HOME/answer" ]; then
            refuse "no page address was given, and none was given before; nothing was done"
        fi
        [ "$(screen_displays | awk '$3 == "connected"' | wc -l)" -gt 0 ] \
            || refuse "no display is connected to this machine; nothing was done"
        cage="$(command -v cage || true)"
        [ -n "$cage" ] || refuse "cage is not installed, so nothing can draw on this machine's screen; nothing was done"
        chvt="$(command -v chvt || true)"
        [ -n "$chvt" ] || refuse "chvt is not installed, so this machine's screen cannot be switched; nothing was done"
        env="$(command -v env || true)"
        [ -n "$env" ] || refuse "env is not installed, so this machine's screen cannot be stopped cleanly; nothing was done"
        curl="$(command -v curl || true)"
        [ -n "$curl" ] || refuse "curl is not installed, so a page cannot ask its address; nothing was done"
        firefox="$(command -v firefox-esr || true)"
        [ "$shows" != page ] || [ -n "$firefox" ] \
            || refuse "firefox-esr is not installed, so no page can be shown; nothing was done"
        wlr="$(command -v wlr-randr || true)"
        [ "$shows" != nothing ] || [ -n "$wlr" ] \
            || refuse "wlr-randr is not installed, so the screen cannot be switched off; nothing was done"
        if ! getent passwd "$SCREEN_USER" >/dev/null 2>&1; then
            useradd --system --user-group --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin \
                "$SCREEN_USER" || refuse "the screen's account could not be made; nothing was done"
        fi
        for group in video render; do
            if getent group "$group" >/dev/null 2>&1; then
                usermod -a -G "$group" "$SCREEN_USER"
            fi
        done
        install -d -o "$SCREEN_USER" -g "$SCREEN_USER" -m 0700 "$SCREEN_HOME"
        if [ -z "$address" ] && [ "$shows" = page ]; then
            # The address given before, from the answer its unit asks: the profile is written again with it, so a page
            # shown again by a newer helper opens with that helper's settings.
            address="$(sed -n 's/^url = "\(.*\)"$/\1/p' "$SCREEN_HOME/answer")"
        fi
        if [ -n "$address" ]; then
            screen_file "$SCREEN_HOME/user.js" 0600 "$SCREEN_USER:$SCREEN_USER" "$(screen_profile "$address")"
            screen_file "$SCREEN_HOME/answer" 0600 "$SCREEN_USER:$SCREEN_USER" "url = \"$address\""
        fi
        # The settings an outside address of a turn opens with, in a second browser: the same, its start page given
        # by the unit after them.
        screen_file "$SCREEN_HOME/away.js" 0600 "$SCREEN_USER:$SCREEN_USER" "$(screen_profile about:blank)"
        devices_file "$SCREEN_HOME/shows" 0644 "$shows"
        devices_file "$SCREEN_HOME/glass" 0644 "$HELPER_VERSION"
        devices_file "$SCREEN_PAM" 0644 "$(printf '%s\n' \
            '# Written by hohenheim-helper screen-show; do not edit: the session of the screen account, opened by its unit.' \
            'auth     required pam_deny.so' \
            'account  required pam_unix.so' \
            'session  required pam_unix.so' \
            'session  required pam_systemd.so')"
        devices_file "$SCREEN_SCRIPT" 0755 "$(screen_script "$curl" "${firefox:-firefox-esr}" "${wlr:-wlr-randr}" "$chvt")"
        devices_file "/etc/systemd/system/$SCREEN_UNIT.service" 0644 "$(screen_unit "$cage" "$chvt" "$env")"
        systemctl daemon-reload
        systemctl enable --quiet "$SCREEN_UNIT.service" || refuse "the screen's unit could not be enabled"
        if ! systemctl restart "$SCREEN_UNIT.service" >/dev/null 2>&1; then
            screen_state
            refuse "the screen's unit did not start: for a page, Hohenheim did not answer from this machine; it tries again every minute"
        fi
        [ "$(cat "$SCREEN_HOME/shows")" = "$shows" ] || refuse "$SCREEN_HOME/shows does not read back as written"
        screen_state
        ;;
    screen-bright)
        # The backlight of the display this machine's screen draws on (screen_backlight_device) set to a whole percent,
        # 1 to 100, at least its lowest step above nothing; its power switched on first, since a backlight powered down
        # (bl_power other than 0) takes no level (an iMac's gmux_backlight, measured 2026-12-09). Never switched off
        # here: a screen showing nothing switches its outputs off and leaves the backlight as it is. Read back (since
        # 32).
        [ $# -eq 1 ] || usage
        whole_percent='^([1-9][0-9]?|100)$'
        [[ "$1" =~ $whole_percent ]] || usage
        device="$(screen_backlight_device)"
        [ -n "$device" ] || refuse "the display of this machine's screen cannot be dimmed from Linux; nothing was done"
        light="/sys/class/backlight/$device"
        read -r max < "$light/max_brightness" && [ "${max:-0}" -gt 0 ] \
            || refuse "the backlight $device says no maximum; nothing was done"
        level=$(( ($1 * max + 50) / 100 ))
        [ "$level" -ge 1 ] || level=1
        if [ -e "$light/bl_power" ]; then
            read -r power < "$light/bl_power" || power=0
            if [ "$power" != 0 ]; then
                printf '0\n' > "$light/bl_power" || refuse "the backlight $device could not be powered on; nothing was done"
            fi
        fi
        printf '%s\n' "$level" > "$light/brightness" || refuse "the backlight $device did not take its level"
        screen_backlight
        ;;
    staging-own)
        # The staging folder of one storage area, made when missing and given to the account sudo runs this for (the
        # service), mode 0700: only at the mount point of the first area, a further area or a mounted pool.
        [ $# -eq 1 ] || usage
        own_area_folder staging-own "$1" "$STAGING_FOLDER"
        ;;
    network-route)
        # The way out of a network of one's own through one of its apps: a route table of the network's own, a default
        # through the gateway app on the bridge, an unreachable default behind it so nothing falls through to the
        # machine's own way out while that app is stopped, the block's own route, and the rules sending there what
        # arrives on the bridge and the machine's own DNS questions from the bridge's address (its name forwarder's,
        # since 38), so the network's other names leave through the app too and never by the machine's own route.
        # The routes are replaced in place BEFORE the rules are touched, so the bridge never falls to the main table
        # while a gateway changes. 'none' takes every rule of the table away, then the table. Only a Hohenheim
        # network's bridge that exists (h, six base-36 digits, the controller token), a table of its range (20000 +
        # the network id), an address the bridge holds and the block the machine routes on it.
        # Since 75 it takes the ranges the network reaches over the VPN too, each sent back into the bridge to the
        # network's way in with an unreachable route behind it, so none leaves by the machine's own way while that app
        # is stopped; 'direct' for the gateway is a network that leaves through no app, whose table holds no default.
        # Every destination of the table but the ones this call names is taken from it.
        [ $# -eq 3 ] || [ $# -eq 5 ] || [ $# -ge 7 ] || usage
        bridge="$1"; table="$2"; gateway="$3"
        [[ "$bridge" =~ ^h[0-9a-z]{14}$ ]] || refuse "'$bridge' is not a Hohenheim network's bridge"
        [[ "$table" =~ ^[0-9]{5,10}$ ]] && (( table > 20000 && table <= 2147503647 )) \
            || refuse "'$table' is not a network's route table"
        [ -d "/sys/class/net/$bridge" ] || refuse "there is no bridge '$bridge' on this machine"
        # The machine's route lock (since 70; the table's since 69), the root shell's form's too: two applies at once
        # both add where there is none and both delete where there are two, leaving none, so the bridge falls to the
        # main table; and two networks placing at once would each choose a priority from a list the other changes.
        exec 9>"/run/hohenheim-network-route.lock" || refuse "the lock of this machine's route rules cannot be opened"
        flock -w 15 9 || refuse "another apply of a network's route works on this machine now; nothing was written"
        if [ "$gateway" != none ]; then
            [ $# -ge 5 ] || usage
            own="$4"; block="$5"; way_in="${6:-}"
            [ "$gateway" != direct ] || [ -n "$way_in" ] || usage
            address_shape='^[0-9]{1,3}(\.[0-9]{1,3}){3}$'
            [ "$gateway" = direct ] || [[ "$gateway" =~ $address_shape ]] || refuse "'$gateway' is not an IPv4 address"
            [ -z "$way_in" ] || [[ "$way_in" =~ $address_shape ]] || refuse "'$way_in' is not an IPv4 address"
            [[ "$own" =~ $address_shape ]] || refuse "'$own' is not an IPv4 address"
            block_shape='^[0-9]{1,3}(\.[0-9]{1,3}){3}/[0-9]{1,2}$'
            [[ "$block" =~ $block_shape ]] || refuse "'$block' is not an IPv4 block"
            ip -4 -o addr show dev "$bridge" | grep -qF " inet $own/" || refuse "$bridge does not hold $own"
            ip -4 route show table main dev "$bridge" | grep -qE "^${block//./\\.}( |\$)" \
                || refuse "the machine routes no $block on $bridge"
            for range in "${@:7}"; do
                [[ "$range" =~ $block_shape ]] || refuse "'$range' is not an IPv4 range"
                (( ${range##*/} > 0 && ${range##*/} <= 32 )) || refuse "'$range' is no range a network reaches"
            done
            ip route replace "$block" dev "$bridge" table "$table" || refuse "the route to $block could not be written"
            kept=" $block "
            if [ "$gateway" != direct ]; then
                ip route replace default via "$gateway" dev "$bridge" table "$table" \
                    && ip route replace unreachable default metric 4000 table "$table" \
                    || refuse "the route through $gateway could not be written"
                kept="${kept}default "
            fi
            for range in "${@:7}"; do
                ip route replace "$range" via "$way_in" dev "$bridge" table "$table" \
                    && ip route replace unreachable "$range" metric 4000 table "$table" \
                    || refuse "the route to $range through $way_in could not be written"
                kept="${kept}${range%/32} "
            done
            held="$(ip route show table "$table")" || refuse "the routes of $bridge could not be read, so none was taken away"
            while read -r to behind _; do
                [ "$to" != unreachable ] || to="$behind"
                case "$kept" in
                    *" $to "*) ;;
                    *) ip route del "$to" table "$table" || refuse "the route to $to could not be taken away" ;;
                esac
            done <<< "$held"
            # One rule of each kind (since 68), each in front of every foreign rule (since 70): the rules are read once,
            # a read that fails refuses rather than reading as none (a reader that stops early kills ip with SIGPIPE,
            # which pipefail turns into a failed read), and planned by the awk program OwnNetworkState.ROUTE_PLACE
            # (this text verbatim, PrivilegedHelperDriftTest): a kind with none is added in front of the first foreign
            # rule (any but this installation's ways out and priority 0's), a kind whose first copy stands behind one
            # is added there, confirmed listed, and only then deleted where it was, so it is never absent; the later
            # copies an earlier apply left go by their priority. With no free priority in front, nothing is changed.
            place='function own(l, t) { if (l !~ /^from (all iif h[0-9a-z]+|[0-9.]+ ipproto (udp|tcp) dport 53) lookup ([0-9]+)( |$)/) return 0;
                t = l; sub(/.* lookup /, "", t); sub(/ .*/, "", t); return t + 0 > 20000 && t + 0 <= 2147503647 }
                { line = $0; gsub(/[[:space:]]+/, " ", line); sub(/ $/, "", line); if (line !~ /^[0-9]+: /) next
                pref = line; sub(/:.*/, "", pref); sub(/^[0-9]+: /, "", line); n++; P[n] = pref + 0; L[n] = line; used[pref + 0] = 1
                if (front == "" && pref + 0 > 0 && !own(line)) { front = pref + 0; first = pref ": " line } }
                END { S[1] = s1; S[2] = s2; S[3] = s3; for (k = 1; k <= 3; k++) { want = (S[k] ~ /^iif / ? "from all " : "") S[k] " lookup " table " "; kept = ""
                for (i = 1; i <= n; i++) if (index(L[i] " ", want) == 1) { if (kept == "") kept = P[i]; else dels = dels "del " P[i] " - " S[k] "\n" }
                if (kept != "" && (front == "" || kept < front)) continue; p = (front == "" ? 32766 : front) - 1; while (p > 0 && (p in used)) p--
                if (p < 1) { print "refuse " first; exit } used[p] = 1; how = kept == "" ? "add " p " -" : "move " p " " kept; plan = plan how " " S[k] "\n" }
                printf "%s%s", plan, dels }'
            listed='BEGIN { want = pref ": " (sel ~ /^iif / ? "from all " : "") sel " lookup " table " " } { line = $0; gsub(/[[:space:]]+/, " ", line) } index(line " ", want) == 1 { found = 1 } END { exit !found }'
            rules="$(ip rule show)" || refuse "the rules of this machine could not be read, so none was written"
            plan="$(printf '%s\n' "$rules" | awk -v table="$table" -v s1="iif $bridge" \
                -v s2="from $own ipproto udp dport 53" -v s3="from $own ipproto tcp dport 53" "$place")" \
                || refuse "the rules of this machine could not be counted, so none was written"
            case "$plan" in
                refuse\ *) refuse "no priority is free in front of the rule '${plan#refuse }', so the rules of $bridge stay as they were" ;;
            esac
            while read -r verb pref old rule; do
                # shellcheck disable=SC2086 # the rule's words are its selectors
                case "$verb" in
                    '') ;;
                    add) ip rule add pref "$pref" $rule lookup "$table" || refuse "the rule '$rule' of $bridge could not be written" ;;
                    move)
                        ip rule add pref "$pref" $rule lookup "$table" \
                            || refuse "the rule '$rule' of $bridge could not be written in front at $pref; it stays at $old"
                        shown="$(ip rule show)" && printf '%s\n' "$shown" \
                            | awk -v table="$table" -v pref="$pref" -v sel="$rule" "$listed" \
                            || refuse "the rule '$rule' of $bridge is not listed at $pref, so it stays at $old too"
                        ip rule del pref "$old" $rule lookup "$table" \
                            || refuse "the rule '$rule' of $bridge stands at $pref now, but could not be taken away at $old"
                        ;;
                    del) ip rule del pref "$pref" $rule lookup "$table" \
                        || refuse "a second rule '$rule' of $bridge could not be taken away" ;;
                    *) refuse "the plan of $bridge's rules said '$verb'" ;;
                esac
            done <<< "$plan"
        else
            [ $# -eq 3 ] || usage
            while ip rule del lookup "$table" 2>/dev/null; do :; done
            ip route flush table "$table" 2>/dev/null || true
        fi
        ;;
    volume-share)
        # A shared folder's group: the folder itself gets the group, the setgid bit and a default ACL giving the group
        # read and write and everyone else read, so what one writer makes inside it the next can rename and delete
        # whatever umask either has. Only a folder of <area>/shared/<name>, only a group of the shared window that the
        # host's own group database does not name. Entered with the per-component checks, then changed as "." alone.
        [ $# -eq 2 ] || usage
        volume "$1"
        rel="$BELOW"
        case "$rel" in
            shared/*) ;;
            *) refuse "'$1' is not a shared folder" ;;
        esac
        shared_group "$2"
        # The ledger and the folders on disk are the machine's truth, read as a claim reads them: a group another
        # folder holds is refused, and a folder made by a helper older than 23 (no line yet) is entered with the group
        # it is given once it has it.
        folder="$VOLUME_ROOT/$rel"
        shared_ledger "$folder"
        case " $(shared_groups_elsewhere "$folder" | tr '\n' ' ') " in
            *" $2 "*) refuse "group $2 is held by another shared folder of this machine" ;;
        esac
        [ -z "$GROUP_OF" ] || [ "$GROUP_OF" = "$2" ] || refuse "'$1' holds group $GROUP_OF on this machine, not $2"
        command -v setfacl >/dev/null 2>&1 || refuse "setfacl is missing (package acl); nothing was changed"
        if on_zfs; then
            zfs_dataset "$rel"
            zfs set acltype=posixacl xattr=sa "$DS"
        fi
        enter "$VOLUME_ROOT" "$rel"
        chgrp -h "$2" .
        chmod 2775 .
        setfacl -m "g:$2:rwx,d:g:$2:rwx,d:o::rx" .
        # Written only once the folder has its group: a share that failed half way enters nothing.
        [ -n "$GROUP_OF" ] || ledger_enter "$2" "$folder"
        ;;
    volume-group)
        # A shared folder's group number, from the machine's ledger whichever installation asks. claim prints the
        # number the folder holds there; a folder on disk that has none yet (a helper older than 23 made it) is entered
        # with the group it carries; else the lowest of the shared window that no other folder holds (the ledger, the
        # folders on the storage areas) nor the machine's own groups nor a number owning a top folder of the place
        # (since 41), entered first; before a folder is entered, every root mapping of the window no folder holds is
        # dropped (subgid_heal) and one that stays is never handed out.
        # claim <group> enters the folder
        # with exactly that number, refused where the ledger or the folder itself says another or another folder holds
        # it. claim asks a folder that is there. map lets an unprivileged guest map the folder's group (subgid_add),
        # asked only for one that writes in it. release drops the folder's line and that mapping once the folder is
        # gone from its mounted storage area, never while it is there or the area is not mounted. Only a folder of
        # <area>/shared/<name>. list prints every ledger line whose
        # folder lies on this helper's own storage, what an installation reconciles against its rows.
        if [ $# -eq 1 ] && [ "$1" = list ]; then
            shared_ledger ""
            [ -e "$SHARED_GROUPS" ] || exit 0
            while read -r group path; do
                while read -r root; do
                    [ -n "$root" ] || continue
                    case "$path" in "$root"/shared/*) printf '%s %s\n' "$group" "$path"; break ;; esac
                done <<< "$(printf '%s\n' "$VOLUME_ROOT_FIRST" ${AREA_ROOTS[@]+"${AREA_ROOTS[@]}"}; pool_roots)"
            done < "$SHARED_GROUPS"
            exit 0
        fi
        [ $# -eq 2 ] || { [ $# -eq 3 ] && { [ "$2" = claim ] || [ "$2" = map ]; }; } || usage
        case "$2" in claim|map|release) ;; *) usage ;; esac
        volume "$1"
        rel="$BELOW"
        case "$rel" in
            shared/*) ;;
            *) refuse "'$1' is not a shared folder" ;;
        esac
        wanted="${3:-}"
        [ -z "$wanted" ] || shared_group "$wanted"
        folder="$VOLUME_ROOT/$rel"
        shared_ledger "$folder"
        if [ "$2" = release ]; then
            # A storage area that is not mounted shows none of its folders: gone is told only on the mounted one.
            mountpoint -q "$VOLUME_ROOT" 2>/dev/null || refuse "$VOLUME_ROOT is not mounted, so whether '$1' is gone cannot be told"
            [ ! -e "$folder" ] && [ ! -L "$folder" ] || refuse "'$1' is still there, so it keeps its group"
            if [ -n "$GROUP_OF" ]; then
                # The number read from the ledger is judged as a claim judges one (a hand-edited line aims nowhere
                # else), then the mapping goes first: a refusal there keeps the ledger's line, so the next release
                # tries again.
                shared_group "$GROUP_OF"
                subgid_drop "$GROUP_OF"
                kept="$(grep -vxF -- "$GROUP_OF $folder" "$SHARED_GROUPS")" || [ $? -eq 1 ] \
                    || refuse "the ledger of shared groups could not be read; it is as it was"
                replace_file "$SHARED_GROUPS" "${kept:+$kept$'\n'}" 0644
            fi
            exit 0
        fi
        [ -d "$folder" ] && [ ! -L "$folder" ] || refuse "'$1' is not there"
        if [ "$2" = map ]; then
            [ -n "$GROUP_OF" ] || refuse "'$1' holds no group on this machine yet"
            # An inner group of a folder on a pool of drives as they are: one a folder directly inside it carries,
            # which no other folder holds; its writers' unprivileged guests map it beside the folder's own.
            if [ -n "$wanted" ] && [ "$wanted" != "$GROUP_OF" ]; then
                [ -n "$(find "$folder" -mindepth 1 -maxdepth 1 -type d -gid "$wanted" -print -quit 2>/dev/null)" ] \
                    || refuse "no folder directly inside '$1' carries group $wanted"
                case " $(shared_groups_elsewhere "$folder" | tr '\n' ' ') " in
                    *" $wanted "*) refuse "group $wanted is held by another shared folder of this machine" ;;
                esac
                subgid_add "$wanted"
                exit 0
            fi
            subgid_add "$GROUP_OF"
            exit 0
        fi
        if [ -n "$GROUP_OF" ]; then
            [ -z "$wanted" ] || [ "$GROUP_OF" = "$wanted" ] || refuse "'$1' holds group $GROUP_OF on this machine, not $wanted"
        else
            taken=" $(shared_groups_elsewhere "$folder" | tr '\n' ' ') "
            own="$(stat -c %g -- "$folder")"
            if [ -n "$wanted" ]; then
                case "$taken" in *" $wanted "*) refuse "group $wanted is held by another shared folder of this machine" ;; esac
                if [ "$own" -ge "$SHARED_GROUP_FIRST" ] && [ "$own" -le "$SHARED_GROUP_LAST" ] && [ "$own" != "$wanted" ]; then
                    refuse "'$1' carries group $own, not $wanted"
                fi
                GROUP_OF="$wanted"
            elif [ "$own" -ge "$SHARED_GROUP_FIRST" ] && [ "$own" -le "$SHARED_GROUP_LAST" ]; then
                case "$taken" in
                    *" $own "*) refuse "'$1' carries group $own, which another shared folder of this machine holds" ;;
                esac
                GROUP_OF="$own"
            else
                # A mapping of the window no folder holds (an older helper's release left it) goes before a number is
                # handed out, so no new folder inherits it; a number whose mapping stays is passed by, and so is one
                # already owning a top folder of the place (shared_numbers_owning).
                subgid_heal "$taken$own "
                owning=" $(shared_numbers_owning | tr '\n' ' ') "
                for ((group = SHARED_GROUP_FIRST; group <= SHARED_GROUP_LAST; group++)); do
                    case "$taken$UNHEALED$owning" in *" $group "*) continue ;; esac
                    ! getent group "$group" >/dev/null 2>&1 || continue
                    GROUP_OF="$group"
                    break
                done
                [ -n "$GROUP_OF" ] || refuse "every group of $SHARED_GROUP_FIRST..$SHARED_GROUP_LAST is held on this machine"
            fi
            ledger_enter "$GROUP_OF" "$folder"
        fi
        printf '%s\n' "$GROUP_OF"
        ;;
    vpn-route)
        # A server routing its local network into the VPN. up: the NetBird client programs-install brought (and this
        # helper alone) is enrolled at the https management address under the peer name, with the setup key read from
        # stdin into a file only root reads and gone once the client answered; only once it came up is forwarding
        # scoped to the ranges (vpn_route_scope) and turned on, the value found kept first. A client that did not come
        # up is taken down again and nothing else is left. ranges: the scope of a route that is up, changed. down: the
        # forwarding is put back and its scope taken away first, then the client leaves the VPN and is removed with
        # its state and its repository; a removal that fails still leaves forwarding as it was found. A client this
        # helper did not install is never enrolled, stopped or removed.
        [ $# -ge 1 ] || usage
        case "$1" in
            up)
                [ $# -eq 4 ] || usage
                management="$2"
                peer_name="$3"
                management_shape='^https://[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(:[0-9]{1,5})?$'
                [[ "$management" =~ $management_shape ]] \
                    || refuse "'$management' is not an https management address"
                [[ "$peer_name" =~ ^[a-z0-9][a-z0-9-]{0,62}$ ]] || refuse "'$peer_name' is not a plain peer name"
                vpn_route_ranges "$4"
                setup_key=""
                IFS= read -r -n 128 setup_key || true
                [[ "$setup_key" =~ ^[A-Za-z0-9-]{8,128}$ ]] || refuse "no setup key on stdin"
                command -v netbird >/dev/null 2>&1 \
                    || refuse "the NetBird client is not installed; install it first (programs-install netbird)"
                [ -f "$VPN_ROUTE_DIR/installed" ] \
                    || refuse "the NetBird client on this machine was not installed by Hohenheim; nothing was changed"
                exec 6>/run/hohenheim-vpn-route.lock || refuse "the lock of vpn-route cannot be opened"
                flock -n 6 || refuse "another vpn-route works on this machine now"
                key_file="$VPN_ROUTE_DIR/setup-key"
                rm -f "$key_file"
                (umask 077 && printf '%s\n' "$setup_key" > "$key_file")
                timeout 60 netbird down </dev/null >/dev/null 2>&1 || true
                said=""
                if ! said="$(timeout 120 netbird up --management-url "$management" --setup-key-file "$key_file" \
                        --hostname "$peer_name" --interface-name "$VPN_ROUTE_INTERFACE" </dev/null 2>&1)"; then
                    rm -f "$key_file"
                    timeout 60 netbird down </dev/null >/dev/null 2>&1 || true
                    refuse "the NetBird client did not come up: $(printf '%s\n' "$said" | awk 'NF { last = $0 } END { print last }')"
                fi
                rm -f "$key_file"
                [ -f "$VPN_ROUTE_DIR/forwarding" ] || cat /proc/sys/net/ipv4/ip_forward > "$VPN_ROUTE_DIR/forwarding"
                if ! vpn_route_scope; then
                    vpn_route_unscope
                    timeout 60 netbird down </dev/null >/dev/null 2>&1 || true
                    refuse "the forwarding of the VPN route could not be scoped; the client was taken down again"
                fi
                printf '1\n' > /proc/sys/net/ipv4/ip_forward
                echo "up $peer_name"
                ;;
            ranges)
                [ $# -eq 2 ] || usage
                vpn_route_ranges "$2"
                exec 6>/run/hohenheim-vpn-route.lock || refuse "the lock of vpn-route cannot be opened"
                flock -n 6 || refuse "another vpn-route works on this machine now"
                [ -f "$VPN_ROUTE_DIR/forward.nft" ] || refuse "this machine routes no local network into the VPN; nothing was changed"
                vpn_route_scope || refuse "the forwarding of the VPN route could not be scoped; it is as it was"
                echo "ranges $2"
                ;;
            down)
                [ $# -eq 1 ] || usage
                exec 6>/run/hohenheim-vpn-route.lock || refuse "the lock of vpn-route cannot be opened"
                flock -n 6 || refuse "another vpn-route works on this machine now"
                vpn_route_unscope
                if [ -f "$VPN_ROUTE_DIR/installed" ]; then
                    if command -v netbird >/dev/null 2>&1; then
                        timeout 60 netbird down </dev/null >/dev/null 2>&1 || true
                        said=""
                        said="$(DEBIAN_FRONTEND=noninteractive timeout 600 apt-get purge -y -q \
                            -o DPkg::Lock::Timeout=120 netbird </dev/null 2>&1)" \
                            || refuse "the NetBird client could not be removed: $(printf '%s\n' "$said" | awk 'NF { last = $0 } END { print last }')"
                    fi
                    rm -rf /var/lib/netbird
                    rm -f "$NETBIRD_SOURCES" "$NETBIRD_KEYRING" "$VPN_ROUTE_DIR/installed"
                fi
                echo down
                ;;
            read)
                # Where the VPN's devices arrive on this machine (since 51): the interface the client was enrolled on
                # and that interface's own address with its prefix, as the kernel holds them, only while the route is
                # up (its scope written); nothing else is said, and Hohenheim then lets nothing of the VPN in.
                [ $# -eq 1 ] || usage
                if [ -f "$VPN_ROUTE_DIR/forward.nft" ]; then
                    own="$(ip -o -4 addr show dev "$VPN_ROUTE_INTERFACE" 2>/dev/null | awk '{ print $4; exit }')" || own=""
                    if [[ "$own" =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}/[0-9]{1,2}$ ]]; then
                        echo "through $VPN_ROUTE_INTERFACE $own"
                    fi
                fi
                ;;
            *) usage ;;
        esac
        ;;
    remote-mount)
        # A shared folder of another machine (remote_spec: NFS by address or Kerberos, or SMB 3 encrypted with an
        # account whose password comes on stdin): mount puts it at $REMOTE_ROOT/<name>, read says what is there
        # (remote_facts), unmount takes it away and removes its mount point. The mount point is an empty directory made
        # immutable before anything is mounted on it and kept so, so while the other machine's folder is not mounted there
        # nothing writes beside it on this machine's disk, root in a privileged container neither (measured on daystrom
        # 2026-12-06). A mount point holding another source, or holding anything while nothing is mounted, is refused;
        # so is a machine that does not answer on its kind's port, before the mount would wait for it. An NFS machine
        # given by name with addr= is named at that address in the helper's block of HOSTS_FILE (remote_hosts_put) from
        # its mount until its unmount; a line there that gives the name another address is refused first.
        # AIDEV-NOTE: one machine that hangs never holds another's folder or this helper: mount and unmount take the
        # folder's own lock, read takes none, whether something is mounted is read from the mount table, and every step
        # that touches a mount runs under timeout -k (remote_step); an unmount that does not end falls back to a lazy one.
        [ $# -ge 2 ] || usage
        remote_point "$1"
        case "$2" in
            mount|read)
                if [ "$3" = smb ]; then [ $# -eq 8 ] || usage; else [ $# -eq 7 ] || usage; fi
                remote_spec "$3" "$4" "$5" "$6" "$7" "${8:-}"
                ;;
            unmount) [ $# -eq 2 ] || usage ;;
            *) usage ;;
        esac
        [ ! -L "${REMOTE_ROOT%/*}" ] && [ ! -L "$REMOTE_ROOT" ] || refuse "'$REMOTE_ROOT' lies through a symlink"
        if [ "$2" = read ]; then
            remote_facts
            exit 0
        fi
        # An account's password comes on stdin, never as an argument: at most 512 characters and no line break, refused
        # rather than cut, before anything else is looked at.
        password=""
        if [ "$2" = mount ] && [ -n "$REMOTE_ACCOUNT" ]; then
            IFS= read -r -d '' -n 514 password || true
            password="${password%$'\n'}"
            [ -n "$password" ] || refuse "no password was given for $REMOTE_ACCOUNT; nothing was mounted"
            [ "${#password}" -le 512 ] \
                || refuse "the password of $REMOTE_ACCOUNT is longer than 512 characters; nothing was mounted"
            case "$password" in
                *$'\n'*|*$'\r'*) refuse "the password of $REMOTE_ACCOUNT holds a line break; nothing was mounted" ;;
            esac
        fi
        # Whatever ends this arm from here removes what it leaves behind (remote_mount_cleanup): the credentials, a
        # name list being written, and the folder's name line written for a mount that did not come about.
        credentials=""
        REMOTE_HOSTS_FRESH=""
        REMOTE_HOSTS_LINE=""
        trap remote_mount_cleanup EXIT
        remote_lock "$1" "$REMOTE_LOCK_WAIT" "$1"
        remote_held
        if [ -z "$REMOTE_HELD" ]; then
            # Nothing is mounted there, so its own folder is read, never a mount.
            remote_step test ! -L "$REMOTE_POINT" || refuse "'$REMOTE_POINT' lies through a symlink"
        fi
        if [ "$2" = unmount ]; then
            if [ -n "$REMOTE_HELD" ]; then
                remote_step umount -- "$REMOTE_POINT" 2>/dev/null || remote_step umount -l -- "$REMOTE_POINT" \
                    || refuse "'$REMOTE_POINT' could not be unmounted"
            fi
            if remote_step test -d "$REMOTE_POINT"; then
                remote_step chattr -i -- "$REMOTE_POINT" \
                    || refuse "'$REMOTE_POINT' could not be made writable to be removed"
                remote_step rmdir -- "$REMOTE_POINT" || refuse "'$REMOTE_POINT' is not empty, so it stays"
            fi
            # Its name's line goes with it, and the helper's block of HOSTS_FILE with its last line.
            remote_hosts take "$1"
            exit 0
        fi
        # Refused before anything is made when the name list would refuse the folder's line; checked again, and
        # written, in one pass under its lock once the machine answers.
        remote_hosts check "$1"
        if [ -n "$REMOTE_HELD" ]; then
            [ "$REMOTE_HELD" = "$REMOTE_SOURCE" ] || refuse "'$REMOTE_POINT' holds $REMOTE_HELD, not $REMOTE_SOURCE"
            # Mounted already: its name's line is kept, as rpc.gssd looks the name up again for each new context.
            remote_hosts put "$1"
        else
            command -v "mount.$REMOTE_TYPE" >/dev/null 2>&1 \
                || refuse "mount.$REMOTE_TYPE is missing (package $( [ "$REMOTE_TYPE" = nfs ] && echo nfs-common || echo cifs-utils)); nothing was mounted"
            # The password goes into a credentials file only root reads, removed when this helper ends, whatever ends
            # it (remote_mount_cleanup).
            if [ -n "$REMOTE_ACCOUNT" ]; then
                credentials="$(mktemp -- "$REMOTE_LOCKS/credentials.XXXXXX")" \
                    || refuse "the account's credentials could not be written; nothing was mounted"
                chmod 0600 -- "$credentials"
                printf 'username=%s\npassword=%s\n' "$REMOTE_ACCOUNT" "$password" > "$credentials"
                unset password
            fi
            mkdir -p -- "$REMOTE_ROOT"
            remote_step test -d "$REMOTE_POINT" || remote_step mkdir -m 0755 -- "$REMOTE_POINT" \
                || refuse "'$REMOTE_POINT' could not be made; nothing was mounted"
            listing="$(remote_step ls -A -- "$REMOTE_POINT")" \
                || refuse "'$REMOTE_POINT' could not be read; nothing was mounted"
            [ -z "$listing" ] || refuse "'$REMOTE_POINT' holds files while nothing is mounted there; nothing was mounted"
            remote_step chattr +i -- "$REMOTE_POINT" \
                || refuse "'$REMOTE_POINT' could not be made unwritable; nothing was mounted"
            remote_answers 5 \
                || refuse "$REMOTE_HOST${REMOTE_ADDR:+ at $REMOTE_ADDR} does not answer on port $REMOTE_PORT ($REMOTE_KIND); nothing was mounted"
            if [ -n "$REMOTE_ADDR" ]; then
                # From here a refusal takes the line away again (remote_mount_cleanup): no mount, no line.
                REMOTE_HOSTS_LINE="$1"
                remote_hosts put "$1"
            fi
            if [ -n "$REMOTE_SECURITY" ] && [ "$REMOTE_SECURITY" != sys ]; then
                # This machine's Kerberos stays as it is while a Kerberos folder is mounted (clear checks after it).
                kerberos_lock_shared
                systemctl is-active --quiet rpc-gssd \
                    || refuse "rpc.gssd does not run, so a $REMOTE_SECURITY folder cannot be mounted; nothing was mounted"
            fi
            if [ "$REMOTE_TYPE" = nfs ] && [ "${REMOTE_OPTIONS#vers=3,}" != "$REMOTE_OPTIONS" ]; then
                # NFS 3 needs rpcbind, which kerberos_set may have closed: opened again under the Kerberos lock.
                [ -n "$REMOTE_SECURITY" ] && [ "$REMOTE_SECURITY" != sys ] || kerberos_lock_shared
                rpcbind_reopen
            fi
            timeout -k "$REMOTE_KILL" 30 mount -t "$REMOTE_TYPE" \
                -o "$REMOTE_OPTIONS${credentials:+,credentials=$credentials}" -- "$REMOTE_SOURCE" "$REMOTE_POINT" \
                || refuse "$REMOTE_SOURCE could not be mounted within 30 seconds"
            REMOTE_HOSTS_LINE=""
            if [ -n "$credentials" ]; then
                rm -f -- "$credentials"
            fi
        fi
        remote_facts
        ;;
    remote-kerberos)
        # This machine's Kerberos for NFS: set (kerberos_set) from a realm, a domain and KDCs with the host keytab on
        # stdin, and take-over to take over what another made of it; read; or clear (kerberos_clear). Under the
        # Kerberos lock, which a Kerberos folder's mount holds shared.
        [ $# -ge 1 ] || usage
        case "$1" in
            set) [ $# -eq 4 ] || { [ $# -eq 5 ] && [ "$5" = take-over ]; } || usage ;;
            read|clear) [ $# -eq 1 ] || usage ;;
            *) usage ;;
        esac
        remote_lock kerberos "$REMOTE_LOCK_WAIT" "this machine's Kerberos"
        case "$1" in
            set) kerberos_set "$2" "$3" "$4" "${5:-}" ;;
            clear) kerberos_clear ;;
        esac
        kerberos_facts
        ;;
    incus-quota)
        # Whether the btrfs pool Incus mounts at /var/lib/incus/storage-pools/<pool>, or a storage area of this machine
        # named by its root, counts its quota groups now, start that count again, or wait until what was deleted there
        # is cleaned (sync, since 28): a root disk given its first size can read nothing until it ran (Kumulus
        # 2026-12-07), and no size limit holds while a btrfs filesystem's count is inconsistent (daystrom 2026-12-08).
        # The line after the arguments and the machine's storage areas is PrivilegedHelper.INCUS_QUOTA_LINES
        # (PrivilegedHelperDriftTest binds the two), whose check of a root a root controller runs with its own records.
        # A container's root disk on a pool (root <container>, since 30) prints the pool's count, then its quota group's
        # limit and what it references: Incus repeats its own config and counts exclusive bytes, so a limit is judged
        # and verified here, and only on a count that is consistent and not running.
        [ $# -eq 2 ] || { [ $# -eq 3 ] && [ "$2" = root ]; } || usage
        pool="$1"
        action="$2"
        name="${3:-}"
        set -- "$VOLUME_ROOT_FIRST" ${AREA_ROOTS[@]+"${AREA_ROOTS[@]}"} $(pool_roots)
        case "$pool" in /*) k=''; for r in "$@"; do [ "$r" != "$pool" ] || k=yes; done; if [ -z "$k" ]; then echo "hohenheim-helper: refused: '$pool' is no storage area of this machine" >&2; exit 77; fi; m="$pool"; if [ -L "$m" ] || [ "$(stat -f -c %T "$m" 2>/dev/null || true)" != btrfs ]; then echo 'hohenheim-helper: refused: not a btrfs storage area' >&2; exit 77; fi ;; ''|.*|-*|*[!A-Za-z0-9_.-]*) echo 'hohenheim-helper: refused: not a plain pool name' >&2; exit 77 ;; *) m="/var/lib/incus/storage-pools/$pool"; if [ -L "$m" ] || [ "$(findmnt -n -f -o FSTYPE --mountpoint "$m" 2>/dev/null || true)" != btrfs ]; then echo 'hohenheim-helper: refused: not a mounted btrfs pool of Incus' >&2; exit 77; fi ;; esac; case "$action" in root) case "$pool" in /*) echo 'hohenheim-helper: refused: a root disk is read on a pool of Incus' >&2; exit 77 ;; esac; case "${name:-}" in ''|.*|-*|*[!A-Za-z0-9-]*) echo 'hohenheim-helper: refused: not a plain container name' >&2; exit 77 ;; esac; v="$m/containers/$name"; if [ -L "$v" ] || [ "$(stat -c %i "$v" 2>/dev/null || true)" != 256 ]; then echo 'hohenheim-helper: refused: no root disk of that container on the pool' >&2; exit 77; fi ;; esac; case "$action" in state|root) r="$(btrfs quota rescan -s "$m" 2>&1 || true)"; case "$r" in *'operation running'*) echo 'running yes' ;; *'no rescan operation in progress'*) echo 'running no' ;; *) echo 'running unknown' ;; esac; if q="$(btrfs qgroup show "$m" 2>&1)"; then case "$q" in *'not enabled'*) echo 'consistent off' ;; *inconsistent*) echo 'consistent no' ;; *) echo 'consistent yes' ;; esac; else case "$q" in *'not enabled'*) echo 'consistent off' ;; *) echo 'consistent unknown' ;; esac; fi ;; esac; case "$action" in state) ;; rescan) if ! btrfs quota rescan "$m" >/dev/null 2>&1; then case "$(btrfs quota rescan -s "$m" 2>&1 || true)" in *'operation running'*) ;; *) echo 'hohenheim-helper: refused: the count of the pool did not start' >&2; exit 77 ;; esac; fi; echo started ;; sync) if ! timeout 120 btrfs subvolume sync "$m" >/dev/null 2>&1; then echo 'hohenheim-helper: refused: what was deleted there was not cleaned within 120 seconds' >&2; exit 77; fi; echo synced ;; root) if timeout 10 btrfs filesystem sync "$m" >/dev/null 2>&1 && q="$(btrfs qgroup show -rf --raw "$v" 2>&1)"; then printf '%s\n' "$q" | awk '$1 ~ /^0\/[0-9]+$/ { print "referenced " $2; print "limit " $4; f = 1 } END { if (!f) exit 1 }' || echo 'figures none'; else echo 'figures none'; fi ;; *) echo 'hohenheim-helper: refused: a quota action is state, rescan, sync or root' >&2; exit 77 ;; esac
        ;;
    remote-ticket)
        # The ticket of principal $3 for number $2 of this machine, which rpc.gssd hands the NFS client for that
        # number's files (its ticket cache /tmp/krb5cc_<number>, measured on daystrom 2026-12-06: a guest's own cache is
        # never read), under its folder's lock: fetched from the keytab on stdin, which is never kept here, once none is
        # there or the one there is halfway through its life; written beside and renamed into place, so no symlink
        # there is followed. A fetch that fails while the ticket there is still valid keeps it and says so (a KDC away
        # takes no folder away before its ticket ends).
        # AIDEV-NOTE: a number the machine's passwd gives a user who logs in (a shell other than nologin or false) is
        # refused unless the call ends in host-user: /tmp/krb5cc_<number> is then that user's own ticket cache, which
        # Hohenheim owns from then on and replaces with the folder's principal.
        [ $# -eq 3 ] || { [ $# -eq 4 ] && [ "$4" = host-user ]; } || usage
        remote_point "$1"
        number='^[1-9][0-9]{0,9}$'
        principal='^[A-Za-z0-9._-]{1,64}(/[A-Za-z0-9._-]{1,253})?@[A-Z0-9.-]{1,253}$'
        [[ "$2" =~ $number ]] && [ "$2" -le 4294967294 ] || refuse "'$2' is not a number of this machine other than root's"
        [[ "$3" =~ $principal ]] || refuse "'$3' is not a Kerberos principal"
        account="$(getent passwd "$2" || true)"
        if [ -n "$account" ] && [ "${4:-}" != host-user ]; then
            case "${account##*:}" in
                */nologin|*/false) ;;
                *) refuse "number $2 is ${account%%:*}, who logs in on this machine, so its ticket cache is that user's own; no ticket was fetched (host_user_tickets lets Hohenheim own it)" ;;
            esac
        fi
        kerberos_keytab_in "no ticket was fetched"
        [ -s "$KERBEROS_DIR/krb5.conf" ] || refuse "this machine has no Kerberos settings, so no ticket was fetched"
        remote_lock "$1" "$REMOTE_LOCK_WAIT" "$1"
        export KRB5_CONFIG="$KERBEROS_DIR/krb5.conf"
        cache="/tmp/krb5cc_$2"
        [ ! -L "$cache" ] || refuse "'$cache' is a symlink; no ticket was fetched"
        if [ -e "$cache" ]; then
            held="$(stat -c %u -- "$cache")"
            [ "$held" = "$2" ] || refuse "'$cache' belongs to number $held, not $2; no ticket was fetched"
        fi
        renewal=""
        if ! ticket_fresh "$cache" "$3"; then
            keytab="$(mktemp -- "$REMOTE_LOCKS/keytab.XXXXXX")" || refuse "no keytab could be written"
            fresh="$(mktemp -- "/tmp/krb5cc_$2.XXXXXX")" || refuse "no ticket cache could be written"
            trap 'rm -f -- "$keytab" "$fresh"' EXIT
            chmod 0600 -- "$keytab"
            printf '%s' "$KERBEROS_KEYTAB" | base64 -d > "$keytab" 2>/dev/null && [ -s "$keytab" ] \
                || refuse "the keytab of $3 is not base64; no ticket was fetched"
            if said="$(timeout -k 2 15 kinit -k -t "$keytab" -c "FILE:$fresh" "$3" 2>&1)"; then
                rm -f -- "$keytab"
                chown "$2" -- "$fresh" && chmod 0600 -- "$fresh" && mv -fT -- "$fresh" "$cache" \
                    || refuse "the ticket of $3 could not be put at '$cache'"
                ticket_valid "$cache" "$3" || true
            else
                rm -f -- "$keytab" "$fresh"
                said="$(printf '%s\n' "$said" | tail -n 1)"
                said="${said:-kinit did not end within 15 seconds (the KDC does not answer)}"
                ticket_valid "$cache" "$3" || refuse "no ticket for $3: $said"
                renewal="$said"
            fi
        fi
        printf 'ticket %s %s\n' "${TICKET_END:-0}" "$3"
        [ -z "$renewal" ] || printf 'renewal-failed %s\n' "$renewal"
        ;;
    volume-files)
        # One verb on the files of a shared folder of <area>/shared/<name>, as SFTP reaches them (since 35). The path
        # inside it is the tree's own ("/" the folder, "/videos/x.mkv"), every part plain. The verb runs as FILES_USER
        # in the folder's group, and on a pool of drives as they are its inner groups too, with no other group, no new
        # privileges and no capability: what it writes lands in the folder's group as an app's write does, it reads
        # and writes what those groups may and nothing else. Every directory on the way is entered as root with the
        # per-component checks (a link is refused, an absent one is "absent", exit 3); the last part is never followed
        # (dd nofollow, touch -h, a write to a new name renamed over it), so a link raced in reaches nothing more than
        # those groups do. A rename runs from the folder by both inside paths, checked as root first: a link raced
        # into a directory on its way between the check and the move is followed, as far as those groups reach.
        # list <dir> <most>: up to <most>+1 NUL-ended "<type> <size> <seconds> <mode> <owner> <group> <name>" of its
        # entries; stat <path>: that line of the path itself; read <file>: its bytes on stdout; write <file> <mode>:
        # stdin to a new file beside it, given the mode, renamed over it; mkdir <dir>; rename <from> <to>; delete
        # <path> [recursive]; mode <path> <octal>; time <path> <epoch>. Nothing at the path is exit 3, something
        # already where a verb makes one exit 4. A write given <size> (since 65) first reads the room free where it
        # goes (df): less than <size> is exit 5 saying "room <bytes>", unread room goes on, the part being what keeps
        # a full disk harmless; the part is renamed over the file only when it holds exactly <size> bytes, else it is
        # removed, exit 6 saying "landed <bytes>": a stream cut short never replaces the file.
        [ $# -ge 3 ] || usage
        volume "$1"
        rel="$BELOW"
        case "$rel" in
            shared/*) ;;
            *) refuse "'$1' is not a shared folder" ;;
        esac
        folder="$VOLUME_ROOT/$rel"
        [ -d "$folder" ] && [ ! -L "$folder" ] || refuse "'$1' is not there"
        action="$2"
        shift 2
        case "$action" in
            list) [ $# -eq 2 ] && [[ "$2" =~ ^[1-9][0-9]{0,6}$ ]] || usage ;;
            stat|read|mkdir) [ $# -eq 1 ] || usage ;;
            write) { [ $# -eq 2 ] || { [ $# -eq 3 ] && [[ "$3" =~ ^(0|[1-9][0-9]{0,18})$ ]]; }; } \
                && [[ "$2" =~ ^0[0-7]{3}$ ]] || usage ;;
            rename) [ $# -eq 2 ] || usage ;;
            delete) [ $# -eq 1 ] || { [ $# -eq 2 ] && [ "$2" = recursive ]; } || usage ;;
            mode) [ $# -eq 2 ] && [[ "$2" =~ ^0[0-7]{3}$ ]] || usage ;;
            time) [ $# -eq 2 ] && [[ "$2" =~ ^[0-9]{1,12}$ ]] || usage ;;
            *) usage ;;
        esac
        files_groups "$folder"
        files_account
        if [ "$action" = rename ]; then
            # Both parents are checked from the folder; the move runs from the folder by the two inside paths.
            files_path "$1"
            [ -n "$FILES_LEAF" ] || refuse "the folder itself is not renamed"
            from="${FILES_PARENT:+$FILES_PARENT/}$FILES_LEAF"
            files_enter "$folder" "$FILES_PARENT" || exit 3
            files_path "$2"
            [ -n "$FILES_LEAF" ] || refuse "nothing is renamed to the folder itself"
            to="${FILES_PARENT:+$FILES_PARENT/}$FILES_LEAF"
            files_enter "$folder" "$FILES_PARENT" || exit 3
            cd -P -- "$folder" || refuse "cannot enter '$1'"
            files_as 'if [ ! -e "$1" ] && [ ! -L "$1" ]; then exit 3; fi
                if [ -e "$2" ] || [ -L "$2" ]; then echo "something is already there" >&2; exit 4; fi
                exec mv -T -- "$1" "$2"' "./$from" "./$to"
        fi
        files_path "$1"
        files_enter "$folder" "$FILES_PARENT" || exit 3
        leaf="${FILES_LEAF:-.}"
        case "$action" in
            list)
                # The directory itself is entered too, as root with the checks; listed from inside it.
                if [ "$leaf" != . ]; then
                    files_enter "$PWD" "$leaf" || exit 3
                fi
                # head ends find early on a folder past <most>: find's broken pipe is no failure.
                files_as 'find . -mindepth 1 -maxdepth 1 -printf "%y %s %T@ %m %U %G %f\0" | head -z -n "$(( $1 + 1 ))"
                    found="${PIPESTATUS[0]}"; [ "$found" -eq 0 ] || [ "$found" -eq 141 ]' "$2"
                ;;
            stat)
                [ -e "./$leaf" ] || [ -L "./$leaf" ] || exit 3
                files_as 'exec find "$1" -maxdepth 0 -printf "%y %s %T@ %m %U %G %f\0"' "./$leaf"
                ;;
            read)
                [ -e "./$leaf" ] || [ -L "./$leaf" ] || exit 3
                [ -f "./$leaf" ] && [ ! -L "./$leaf" ] || refuse "'$1' is no file"
                files_as 'exec dd if="$1" iflag=nofollow bs=1M status=none' "./$leaf"
                ;;
            write)
                [ "$leaf" != . ] || refuse "the folder itself is no file"
                files_as 'part=".hohenheim-upload.$$.part"
                    if [ -n "$3" ]; then
                        room="$(df -P -k -- . 2>/dev/null | tail -n 1)"; read -r _ _ _ room _ <<< "$room"
                        if [[ "$room" =~ ^[0-9]{1,15}$ ]] && [ $(( room * 1024 )) -lt "$3" ]; then
                            echo "room $(( room * 1024 ))" >&2; exit 5
                        fi
                    fi
                    if dd of="$part" oflag=nofollow conv=excl bs=1M status=none && chmod "$2" -- "$part"; then
                        landed="$(stat -c %s -- "$part")"
                        if [ -n "$3" ] && [ "$landed" != "$3" ]; then
                            rm -f -- "$part"; echo "landed ${landed:-0}" >&2; exit 6
                        fi
                        if mv -f -T -- "$part" "$1"; then exit 0; fi
                    fi
                    rm -f -- "$part"; exit 1' "./$leaf" "$2" "${3:-}"
                ;;
            mkdir)
                [ "$leaf" != . ] || refuse "the folder itself is there"
                [ ! -e "./$leaf" ] && [ ! -L "./$leaf" ] || exit 4
                files_as 'umask 0002; exec mkdir -- "$1"' "./$leaf"
                ;;
            delete)
                [ "$leaf" != . ] || refuse "the folder itself is not deleted here"
                [ -e "./$leaf" ] || [ -L "./$leaf" ] || exit 3
                if [ "${2:-}" = recursive ]; then
                    files_as 'exec rm -r --one-file-system -- "$1"' "./$leaf"
                elif [ -d "./$leaf" ] && [ ! -L "./$leaf" ]; then
                    files_as 'exec rmdir -- "$1"' "./$leaf"
                else
                    files_as 'exec rm -f -- "$1"' "./$leaf"
                fi
                ;;
            mode)
                [ -e "./$leaf" ] || [ -L "./$leaf" ] || exit 3
                [ ! -L "./$leaf" ] || refuse "a link keeps no mode of its own"
                files_as 'exec chmod "$2" -- "$1"' "./$leaf" "$2"
                ;;
            time)
                [ -e "./$leaf" ] || [ -L "./$leaf" ] || exit 3
                files_as 'exec touch -h -m -d "@$2" -- "$1"' "./$leaf" "$2"
                ;;
        esac
        ;;

    files-serve)
        # A server serving its shared folders to computers over SMB (ServedFolders). write takes the whole served state
        # on stdin, judged whole before anything changes (serve_parse, serve_judge), and makes this machine serve
        # exactly it (serve_write), printing "closed <share>" for every share it closed; read prints what is in force
        # (serve_read). An account's NT hash is as good as its password: it travels on stdin, leaves it only into
        # pdbedit's import file in a folder of root's for the moment pdbedit reads it, and is never an argument, a log
        # line or a refusal.
        # The folders it opens by NFS (since 92) are nfs_write's and nfs_read's: each of the two programs is set
        # whatever became of the other, so an account taken away ends though nfsd failed, which its last line then says.
        [ $# -eq 1 ] || usage
        case "$1" in
            read)
                serve_read
                nfs_read
                ;;
            write)
                serve_parse
                serve_judge
                nfs_said="$(nfs_write 2>&1)" && nfs_said="" || nfs_said="${nfs_said:-nfsd was not set}"
                serve_write
                [ -z "$nfs_said" ] || printf 'nfs-refused %s\n' "${nfs_said##*hohenheim-helper: refused: }"
                ;;
            *) usage ;;
        esac
        ;;
    volume-repair)
        # Repair access (since 40): every entry of a shared folder of <area>/shared/<name>, or of its one top folder,
        # set as volume-share gives a new folder (access_walk), or with preview only counted and changed nothing. On a
        # pool of drives as they are each drive is walked under its own mount, never through the join, every top folder
        # in its own group when that is one of the folder's (files_groups), any other left alone and named. A call walks
        # at most <most entries> entries and <most seconds> seconds and says where to go on; the cursor it printed,
        # given back, goes on from there. One repair of a folder at a time; a drive not mounted stops it before a step.
        # With <changed since> (an epoch second, since 49) only what changed from then on is judged: a folder keeping
        # itself right (AccessRepairs.keep) walks so, and leaves what was there before to an operator's repair.
        # preview-close and repair-close (since 55) also take others' write away, once the group's rights are right.
        # Of a folder of several groups (since 57) every entry also names them all, before others lose write; with
        # <users> (since 85) every entry names those users too, and none of <users leaving>. It gives way to everything
        # else the machine does (since 85): the idle disk class and the lowest processor share.
        [ $# -eq 6 ] || [ $# -eq 7 ] || [ $# -eq 9 ] || usage
        case "$2" in preview|repair|preview-close|repair-close) ;; *) usage ;; esac
        [[ "$5" =~ ^[1-9][0-9]{0,7}$ ]] && [[ "$6" =~ ^[1-9][0-9]{0,3}$ ]] || usage
        since="${7:-}"
        [ $# -ne 9 ] || [ "$since" != - ] || since=""
        [ -z "$since" ] || [[ "$since" =~ ^[1-9][0-9]{0,11}$ ]] || usage
        named="${8:--}"
        leaving="${9:--}"
        users_shape='^[1-9][0-9]{0,9}(,[1-9][0-9]{0,9}){0,63}$'
        [ "$named" != - ] || named=""
        [ "$leaving" != - ] || leaving=""
        [ -z "$named" ] || [[ "$named" =~ $users_shape ]] || usage
        [ -z "$leaving" ] || [[ "$leaving" =~ $users_shape ]] || usage
        access_folder "$1"
        top="$3"
        if [ "$top" = - ]; then
            top=""
        else
            case "$top" in
                ''|.|..|-*|*/*|*$'\n'*) refuse "'$top' is not the name of a top folder" ;;
            esac
        fi
        cursor="$4"
        if [ "$cursor" = - ]; then
            cursor=""
        else
            cursor_shape='^([0-9a-f]{2}){1,4096}$'
            [[ "$cursor" =~ $cursor_shape ]] || refuse "'$cursor' is not where a repair stopped"
        fi
        command -v getfacl >/dev/null 2>&1 && command -v setfacl >/dev/null 2>&1 \
            || refuse "getfacl or setfacl is missing (package acl); nothing was changed"
        files_groups "$folder"
        mkdir -p -- "$REPAIR_LOCKS" || refuse "the lock of a repair cannot be made; nothing was changed"
        exec 7>"$REPAIR_LOCKS/$(printf '%s' "$folder" | sha256sum | cut -c 1-32).lock" \
            || refuse "the lock of a repair cannot be opened; nothing was changed"
        flock -n 7 || refuse "another repair of '$1' runs now; nothing was changed"
        access_places "$1" "$folder" "$rel"
        renice -n 19 -p $$ >/dev/null 2>&1 || true
        ionice -c 3 -p $$ >/dev/null 2>&1 || true
        access_walk "$2" "$joined" "$FILES_GROUP" "$FILES_GROUPS" "$top" "$cursor" "$5" "$6" "$since" "$folder" \
            "$named" "$leaving" "${places[@]}"
        ;;
    volume-reach)
        # Whether running programs may write in a shared folder (since 85), asked of the kernel as each one's user,
        # group and groups, which its caller read from /proc: access_walk's reach. Changes nothing. A folder changed
        # from <changed before> on is not judged: the folder's next keeping puts it right first.
        [ $# -ge 3 ] && [ $# -le 66 ] || usage
        since="$2"
        [ "$since" != - ] || since=""
        [ -z "$since" ] || [[ "$since" =~ ^[1-9][0-9]{0,11}$ ]] || usage
        program_shape='^[1-9][0-9]{0,9}:[0-9]{1,10}:([0-9]{1,10}(,[0-9]{1,10})*)?$'
        programs=""
        for program in "${@:3}"; do
            [[ "$program" =~ $program_shape ]] || usage
            programs="${programs:+$programs;}$program"
        done
        access_folder "$1"
        files_groups "$folder"
        access_places "$1" "$folder" "$rel"
        access_walk reach "$joined" "$FILES_GROUP" "$FILES_GROUPS" "" "" 4000 60 "$since" "$folder" "$programs" "" \
            "${places[@]}"
        ;;
    fan-control)
        # A machine's fans (since 47): set takes each connector of one fan chip of FAN_CHIPS by hand (pwm<n>_enable
        # 1, the mode found kept in FAN_STATE) at a pwm of 0 to 255, read back; first the unit that keeps them safe is
        # written and started, so no connector is taken without it; each set is Hohenheim's last word (FAN_WORD).
        # release gives each connector back in the mode found, and the last one takes the unit away. guard, run by
        # that unit at the machine's start and every 30 seconds, loads the chips' modules and sets every connector
        # taken to full while Hohenheim's last word is missing or older than FAN_WORD_SECONDS: never slower. While
        # Hohenheim speaks, guard keeps the machine's highest temperatures since the last set (fan_peak, since 54);
        # each set empties them.
        [ $# -ge 1 ] || usage
        action="$1"
        shift
        case "$action" in
            set|release)
                [ $# -ge 2 ] || usage
                chip="$1"
                shift
                fan_chip "$chip"
                module="$FAN_MODULE"
                connectors=()
                values=()
                # A pattern with groups is held in a word, as the helper's other patterns are: a reader of the text
                # (ServerProgramsDriftTest) takes its parentheses for the shell's own.
                fan_pair='^([1-9]):(0|[1-9][0-9]{0,2})$'
                for pair in "$@"; do
                    if [ "$action" = set ]; then
                        [[ "$pair" =~ $fan_pair ]] || usage
                        [ "${BASH_REMATCH[2]}" -le 255 ] || usage
                        connector="${BASH_REMATCH[1]}"
                        values+=("${BASH_REMATCH[2]}")
                    else
                        [[ "$pair" =~ ^[1-9]$ ]] || usage
                        connector="$pair"
                    fi
                    case " ${connectors[*]-} " in
                        *" $connector "*) usage ;;
                    esac
                    connectors+=("$connector")
                done
                exec 7>/run/hohenheim-fans.lock || refuse "the lock of this machine's fans cannot be opened"
                flock -w 20 7 || refuse "another change of this machine's fans works now; nothing was set"
                fan_dir "$chip"
                if [ -z "$FAN_DIR" ] && [ "$action" = set ]; then
                    modprobe "$module" >/dev/null 2>&1 || true
                    fan_dir "$chip"
                fi
                if [ "$action" = set ]; then
                    [ -n "$FAN_DIR" ] || refuse "the fan chip $chip is not read on this machine; nothing was set"
                    for connector in "${connectors[@]}"; do
                        [ -f "$FAN_DIR/pwm$connector" ] && [ -f "$FAN_DIR/pwm${connector}_enable" ] \
                            || refuse "connector $connector of $chip takes no speed; nothing was set"
                    done
                    mkdir -p -- "$(dirname "$FAN_STATE")"
                    taken="$(cat -- "$FAN_STATE" 2>/dev/null || true)"
                    for connector in "${connectors[@]}"; do
                        if [ -z "$(fan_found "$chip" "$connector")" ]; then
                            read -r mode < "$FAN_DIR/pwm${connector}_enable" || mode=""
                            [[ "$mode" =~ ^[0-9]$ ]] || refuse "connector $connector of $chip says no mode; nothing was set"
                            taken="${taken:+$taken$'\n'}$chip $connector $mode"
                        fi
                    done
                    devices_file "$FAN_STATE" 0644 "$taken"
                    fan_units
                    at=0
                    for connector in "${connectors[@]}"; do
                        value="${values[$at]}"
                        at=$((at + 1))
                        read -r mode < "$FAN_DIR/pwm${connector}_enable" || mode=""
                        if [ "$mode" != 1 ]; then
                            fan_write "$FAN_DIR" "pwm${connector}_enable" 1 \
                                || refuse "connector $connector of $chip did not take a speed by hand"
                        fi
                        fan_write "$FAN_DIR" "pwm$connector" "$value" \
                            || refuse "connector $connector of $chip did not take the speed $value"
                        printf 'set %s %s %s\n' "$connector" "$value" "$(cat -- "$FAN_DIR/fan${connector}_input" 2>/dev/null || echo -)"
                    done
                    : > "$FAN_WORD" || refuse "Hohenheim's word could not be kept; the fans turn at full within $FAN_WORD_SECONDS seconds"
                    rm -f -- "$FAN_PEAK"
                else
                    for connector in "${connectors[@]}"; do
                        mode="$(fan_found "$chip" "$connector")"
                        if [ -z "$mode" ]; then
                            printf 'untouched %s\n' "$connector"
                            continue
                        fi
                        [ -n "$FAN_DIR" ] || refuse "the fan chip $chip is not read on this machine; connector $connector stays as it is"
                        fan_write "$FAN_DIR" "pwm${connector}_enable" "$mode" \
                            || refuse "connector $connector of $chip did not take its mode $mode back"
                        devices_file "$FAN_STATE" 0644 "$(awk -v c="$chip" -v n="$connector" '!($1 == c && $2 == n)' "$FAN_STATE")"
                        printf 'released %s %s\n' "$connector" "$mode"
                    done
                    if [ -f "$FAN_STATE" ] && [ -z "$(tr -d '[:space:]' < "$FAN_STATE")" ]; then
                        systemctl disable --now --quiet "$FAN_UNIT.timer" "$FAN_UNIT.service" >/dev/null 2>&1 || true
                        rm -f -- "/etc/systemd/system/$FAN_UNIT.service" "/etc/systemd/system/$FAN_UNIT.timer" \
                            "$FAN_MODULES" "$FAN_STATE" "$FAN_WORD" "$FAN_PEAK"
                        systemctl daemon-reload >/dev/null 2>&1 || true
                    fi
                fi
                ;;
            guard)
                [ $# -eq 0 ] || usage
                [ -s "$FAN_STATE" ] || exit 0
                word=0
                if [ -f "$FAN_WORD" ]; then
                    word="$(stat -c %Y -- "$FAN_WORD" 2>/dev/null || echo 0)"
                fi
                if [ $(( $(date +%s) - word )) -le "$FAN_WORD_SECONDS" ]; then
                    fan_peak
                    echo 'spoken'
                    exit 0
                fi
                failed=""
                while read -r chip connector _; do
                    [ -n "$chip" ] || continue
                    fan_chip "$chip"
                    fan_dir "$chip"
                    if [ -z "$FAN_DIR" ]; then
                        modprobe "$FAN_MODULE" >/dev/null 2>&1 || true
                        fan_dir "$chip"
                    fi
                    if [ -n "$FAN_DIR" ] && [[ "$connector" =~ ^[1-9]$ ]] \
                            && fan_write "$FAN_DIR" "pwm${connector}_enable" 1 \
                            && fan_write "$FAN_DIR" "pwm$connector" 255; then
                        printf 'full %s %s\n' "$chip" "$connector"
                    else
                        printf 'not set %s %s\n' "$chip" "$connector"
                        failed=yes
                    fi
                done < "$FAN_STATE"
                [ -z "$failed" ] || refuse "a fan Hohenheim drives could not be set to full"
                ;;
            *)
                usage
                ;;
        esac
        ;;
    drive-stop)
        # Stops the motor of each drive named by its serial (one an operator took out of use), never waking one that
        # sleeps: smartctl first asks whether it sleeps (-n standby), which wakes none, and tells only a drive found
        # spinning to stop (-s standby,now). One line per serial: asleep, stopped (it was spinning), absent (not
        # exactly one whole disk has that serial) or failed with smartctl's exit status.
        [ $# -ge 1 ] || usage
        for serial in "$@"; do
            case "$serial" in ''|*[!A-Za-z0-9._-]*) refuse "not a plain serial" ;; esac
        done
        command -v smartctl >/dev/null 2>&1 || refuse "smartctl is not installed"
        for serial in "$@"; do
            d=$(lsblk -dnr -o NAME,SERIAL,TYPE | awk -v s="$serial" '$2 == s && $3 == "disk" { n++; d = $1 } END { if (n == 1) print d }')
            if [ -z "$d" ] || [ "$(lsblk -dnr -o SERIAL "/dev/$d")" != "$serial" ]; then
                printf 'absent %s\n' "$serial"
                continue
            fi
            s=0
            said=$(smartctl -n standby -s standby,now "/dev/$d" 2>&1) || s=$?
            if printf '%s\n' "$said" | grep -Eq 'Device is in (STANDBY|SLEEP)'; then
                printf 'asleep %s\n' "$serial"
            elif [ "$s" = 0 ]; then
                printf 'stopped %s\n' "$serial"
            else
                printf 'failed %s %s\n' "$serial" "$s"
            fi
        done
        ;;
    system-mirror)
        # Gives the server's own mirror of two drives its second half again: the disk with serial $1 erased, the
        # partition table of the healthy half (serial $2) copied onto it with new GUIDs, each md mirror the system's
        # mounts lie on (/, /boot, /boot/efi, swap) given its member there, and a boot entry for the new half's EFI
        # partition made with the healthy half's label and loader and ordered right after its entry. A member md
        # marks faulty is taken out first, and a boot entry of the same loader on a partition no disk has now (a
        # dead half's) or on the faulty member's EFI partition removed. Refuses, before it writes anything, a layout
        # that is not exactly that (an array not
        # a mirror of two, a mount on no mirror, /boot/efi on none, a machine not started through EFI), a mirror that
        # has a working second half, a healthy half not in step in every mirror, and a new disk that is mounted,
        # held, in a volume group or ZFS pool, or smaller than the healthy half's partitions need. Says "step <name>"
        # before each step that writes, so a refusal names the step it stopped in, and "mirrored <serial>" at the end;
        # the rebuild itself is the kernel's, read by the controller's storage sweep.
        [ $# -eq 2 ] || usage
        [ "$1" != "$2" ] || refuse "the new half and the healthy half are one drive"
        exec 8>/run/hohenheim-system-mirror.lock || refuse "the lock of the system mirror cannot be opened"
        flock -n 8 || refuse "another change of the system mirror runs now"
        [ -d /sys/firmware/efi ] || refuse "this machine did not start through EFI"
        command -v mdadm >/dev/null 2>&1 || refuse "mdadm is not installed"
        command -v sgdisk >/dev/null 2>&1 || refuse "sgdisk is not installed"
        command -v efibootmgr >/dev/null 2>&1 || refuse "efibootmgr is not installed"
        pool_disk "$2" any
        healthy="$DISK_NAME"
        healthy_layout="$(pool_layout)"
        pool_disk "$1" any
        new="$DISK_NAME"
        newdisk="$DISK"
        # The mirrors the system lies on, each mount on exactly one md RAID1 of two devices.
        arrays=" "
        efi=""
        for m in / /boot /boot/efi $(awk 'NR > 1 && $1 ~ /^\/dev\// { print $1 }' /proc/swaps); do
            if [ "${m#/dev/}" != "$m" ]; then
                src="$m"
            else
                src="$(findmnt -n -o SOURCE -M "$m" 2>/dev/null || true)"
                if [ -z "$src" ]; then
                    [ "$m" != / ] && [ "$m" != /boot/efi ] || refuse "nothing is mounted at $m"
                    continue
                fi
            fi
            found=""
            while read -r name type; do
                case "$type" in
                    raid1) found="$found $name" ;;
                    raid*) refuse "$m lies on $name, a $type array, not a mirror" ;;
                esac
            done <<< "$(lsblk -nrs -o NAME,TYPE "$src" 2>/dev/null || true)"
            found="${found# }"
            case "$found" in
                ''|*' '*) refuse "$m does not lie on exactly one mirror" ;;
            esac
            [ "$(cat "/sys/block/$found/md/raid_disks" 2>/dev/null || true)" = 2 ] \
                || refuse "$found, which $m lies on, is not a mirror of two drives"
            [ "$m" != /boot/efi ] || efi="$found"
            case "$arrays" in
                *" $found "*) ;;
                *) arrays="$arrays$found " ;;
            esac
        done
        [ -n "$efi" ] || refuse "/boot/efi lies on no mirror"
        # Each mirror: its member on the healthy half in step, no working member elsewhere, a faulty one taken out.
        faulty=""
        dead=" "
        numbers=""
        for md in $arrays; do
            k=""
            for dev in $(ls "/sys/block/$md/md" | sed -n 's/^dev-//p'); do
                state="$(cat "/sys/block/$md/md/dev-$dev/state" 2>/dev/null || true)"
                disk="$(lsblk -dnr -o PKNAME "/dev/$dev" 2>/dev/null || true)"
                if [ "$disk" = "$healthy" ]; then
                    case ",$state," in
                        *,in_sync,*) k="$(cat "/sys/class/block/$dev/partition")" ;;
                        *) refuse "the healthy half's member $dev of $md is not in step ($state)" ;;
                    esac
                elif [ "$disk" = "$new" ]; then
                    refuse "the drive $1 is a member of $md already"
                else
                    case ",$state," in
                        *,faulty,*)
                            faulty="$faulty $md:$dev"
                            # The failed half's own EFI partition: its boot entry goes with it.
                            [ "$md" != "$efi" ] || dead="$dead$(lsblk -dnr -o PARTUUID "/dev/$dev" | tr '[:upper:]' '[:lower:]') "
                            ;;
                        *) refuse "$md has a working second half on ${disk:-$dev} ($state)" ;;
                    esac
                fi
            done
            [ -n "$k" ] || refuse "the healthy half $2 holds no member of $md"
            numbers="$numbers $md:$k"
            [ "$md" != "$efi" ] || efi_number="$k"
        done
        one_free
        one_unowned
        need=0
        while read -r k label start size; do
            [ -z "$k" ] || [ $(((start + size + 33) * 512)) -le "$need" ] || need=$(((start + size + 33) * 512))
        done <<< "$healthy_layout"
        have="$(lsblk -bdnr -o SIZE "$newdisk")"
        [ "$have" -ge "$need" ] || refuse "the drive $1 holds $have bytes, the healthy half's partitions need $need"
        hpart="/dev/$(DISK_NAME="$healthy" pool_partition_name "$efi_number")"
        huuid="$(lsblk -dnr -o PARTUUID "$hpart")"
        entry="$(efibootmgr -v | grep -i "HD($efi_number,GPT,$huuid," | head -n 1 || true)"
        [ -n "$entry" ] || refuse "no boot entry starts this system from the healthy half's EFI partition $hpart"
        entry_number="$(printf '%s\n' "$entry" | sed -n 's/^Boot\([0-9A-Fa-f]\{4\}\).*/\1/p')"
        entry_label="$(printf '%s\n' "$entry" | sed -n 's/^Boot[0-9A-Fa-f]\{4\}\*\{0,1\} \(.*\)[[:space:]]HD(.*/\1/p' | sed 's/[[:space:]]*$//')"
        loader="$(printf '%s\n' "$entry" | sed -n 's/.*HD([^)]*)\/\(File(\)\{0,1\}\([^)[:space:]]*\).*/\2/p')"
        [ -n "$entry_number" ] && [ -n "$loader" ] || refuse "the boot entry of $hpart could not be read"
        # Every check passed: from here it writes.
        for each in $faulty; do
            echo "step remove ${each%%:*}"
            mdadm --manage "/dev/${each%%:*}" --remove "/dev/${each#*:}" >/dev/null 2>&1 \
                || refuse "the failed member ${each#*:} could not be taken out of ${each%%:*}"
        done
        echo "step erase"
        (set +f; for p in /sys/block/"$new"/*/partition; do
            if [ -f "$p" ]; then d="${p%/partition}"; wipefs --all --quiet "/dev/${d##*/}"; fi
        done)
        wipefs --all --quiet "$newdisk" || refuse "$newdisk could not be erased"
        sgdisk --zap-all "$newdisk" >/dev/null || refuse "$newdisk could not be erased"
        echo "step table"
        sgdisk --replicate="$newdisk" "/dev/$healthy" >/dev/null || refuse "the partition table could not be copied"
        sgdisk --randomize-guids "$newdisk" >/dev/null || refuse "the copied table could not be given new GUIDs"
        udevadm settle
        [ "$(pool_layout | cut -d ' ' -f 1,3,4)" = "$(printf '%s\n' "$healthy_layout" | cut -d ' ' -f 1,3,4)" ] \
            || refuse "$newdisk was not cut as the healthy half is"
        for each in $numbers; do
            md="${each%%:*}"
            part="$(pool_partition_name "${each#*:}")"
            for ((i = 0; i < 20; i++)); do [ -b "/dev/$part" ] && break; sleep 0.5; done
            echo "step add $md"
            mdadm --manage "/dev/$md" --add "/dev/$part" >/dev/null 2>&1 || refuse "/dev/$part could not be added to $md"
            [ -e "/sys/block/$md/md/dev-$part" ] || refuse "$md does not list /dev/$part after the add"
        done
        echo "step boot"
        nuuid="$(lsblk -dnr -o PARTUUID "/dev/$(pool_partition_name "$efi_number")")"
        [ -n "$nuuid" ] || refuse "the new half's EFI partition has no partition UUID"
        if ! efibootmgr -v | grep -qi "HD($efi_number,GPT,$nuuid,"; then
            efibootmgr -q -c -d "$newdisk" -p "$efi_number" -L "${entry_label% "$2"} $1" -l "$loader" \
                || refuse "the boot entry of the new half could not be made"
        fi
        made="$(efibootmgr -v | grep -i "HD($efi_number,GPT,$nuuid," | head -n 1 | sed -n 's/^Boot\([0-9A-Fa-f]\{4\}\).*/\1/p' || true)"
        [ -n "$made" ] || refuse "the boot entry of the new half is not there after it was made"
        order=""
        placed=""
        for o in $(efibootmgr | sed -n 's/^BootOrder: //p' | tr ',' ' '); do
            [ "$o" != "$made" ] || continue
            order="$order${order:+,}$o"
            if [ "$o" = "$entry_number" ]; then
                order="$order,$made"
                placed=yes
            fi
        done
        [ -n "$placed" ] || order="$order${order:+,}$made"
        efibootmgr -q -o "$order" || refuse "the boot order could not be set"
        present=" $(lsblk -nr -o PARTUUID | tr '[:upper:]\n' '[:lower:] ') "
        while read -r line; do
            number="$(printf '%s\n' "$line" | sed -n 's/^Boot\([0-9A-Fa-f]\{4\}\).*/\1/p')"
            uuid="$(printf '%s\n' "$line" | sed -n 's/.*HD([0-9]*,GPT,\([0-9A-Fa-f-]*\),.*/\1/p' | tr '[:upper:]' '[:lower:]')"
            [ -n "$number" ] && [ -n "$uuid" ] || continue
            case "$present" in
                *" $uuid "*) case "$dead" in *" $uuid "*) ;; *) continue ;; esac ;;
            esac
            efibootmgr -q -b "$number" -B || refuse "the dead half's boot entry $number could not be removed"
            echo "removed $number"
        done <<< "$(efibootmgr -v | grep -iF "$loader" | grep 'HD(' || true)"
        printf 'mirrored %s\n' "$1"
        ;;
    processor-boost)
        # A machine's processor boost (since 53): set writes, to every file of one way of BOOST_WAYS, that way's value
        # for on or off, reads each back and prints "boost <way> on|off" as the files say it after. Nothing else is
        # written. The kernel forgets it at every start: a unit of the helper's sets one held off again (since 82), and
        # the controller settles it each minute.
        [ $# -eq 3 ] && [ "$1" = set ] || usage
        case "$3" in
            on|off) ;;
            *) usage ;;
        esac
        boost_way "$2"
        [ -n "$BOOST_FILES" ] || refuse "this machine's processor offers no boost the way $2 sets it; nothing was set"
        value="$BOOST_ON"
        if [ "$3" = off ]; then
            value=$((1 - BOOST_ON))
        fi
        while IFS= read -r file; do
            printf '%s\n' "$value" 2>/dev/null > "$file" || refuse "$file did not take $value"
        done <<< "$BOOST_FILES"
        while IFS= read -r file; do
            now=""
            IFS= read -r now < "$file" || true
            [ "$now" = "$value" ] || refuse "$file says ${now:-nothing} after $value was written"
        done <<< "$BOOST_FILES"
        boost_at_start "$2" "$3" || refuse "the boost is $3 now, but the machine's next start was not told"
        printf 'boost %s %s\n' "$2" "$3"
        ;;
    ssh-penalties)
        # sshd's per-source penalties (since 56): write exempts the ranges given, the addresses Hohenheim never bans,
        # through SSH_PENALTIES_FILE alone, the interim file going with it. sshd itself checks the whole configuration
        # before it takes effect, and what stood is put back where that check or the reload fails: a server never
        # loses its SSH to this. Then prints what sshd -T answers and every other file setting the keyword, which it
        # never edits. An sshd without per-source penalties (before OpenSSH 9.8), or none at all, is left alone.
        [ $# -eq 2 ] && [ "$1" = write ] || usage
        ranges="$2"
        [[ "$ranges" =~ ^[0-9A-Fa-f:./]+(,[0-9A-Fa-f:./]+)*$ ]] && [ "${#ranges}" -le 65536 ] \
            || refuse "that is no list of address ranges; nothing was written"
        if ! command -v sshd >/dev/null 2>&1; then
            echo 'sshd none'
            exit 0
        fi
        ssh_passwords_alone
        if ! before="$(sshd_answers)"; then
            refuse "sshd's configuration as it stands does not pass its own check, so nothing was written: ${before##*$'\n'}"
        fi
        case $'\n'"$before" in
            *$'\n'"persourcepenalties "*) ;;
            *)
                echo 'penalties none'
                exit 0
                ;;
        esac
        [ -d "$SSH_DROP_INS" ] && [ ! -L "$SSH_DROP_INS" ] \
            || refuse "$SSH_DROP_INS is no folder of sshd's drop-ins here; nothing was written"
        [ ! -L "$SSH_PENALTIES_FILE" ] && [ ! -L "$SSH_PENALTIES_INTERIM" ] \
            || refuse "a link stands where ssh-penalties writes; nothing was written"
        text="# Written whole by hohenheim-helper ssh-penalties: the addresses Hohenheim never bans, which sshd never"$'\n'
        text+="# penalises either (security.never_ban, private and own addresses); do not edit."$'\n'
        text+="PerSourcePenaltyExemptList $ranges"$'\n'
        held=""
        [ ! -f "$SSH_PENALTIES_FILE" ] || held="$(cat -- "$SSH_PENALTIES_FILE")"$'\n'
        if [ "$held" != "$text" ] || [ -e "$SSH_PENALTIES_INTERIM" ]; then
            kept="$(mktemp -d /etc/ssh/hohenheim-kept.XXXXXX)" || refuse "what stands could not be kept aside; nothing was written"
            if [ -f "$SSH_PENALTIES_FILE" ] && ! cp -p -- "$SSH_PENALTIES_FILE" "$kept/own"; then
                rmdir -- "$kept" 2>/dev/null || true
                refuse "$SSH_PENALTIES_FILE could not be kept aside; nothing was written"
            fi
            # From here on every way out but the last puts back what stood, a refusal's and an interrupted run's alike.
            trap 'ssh_penalties_restore "$kept" || exit 77' EXIT
            trap 'exit 143' HUP INT TERM
            if [ -e "$SSH_PENALTIES_INTERIM" ] && ! mv -- "$SSH_PENALTIES_INTERIM" "$kept/interim"; then
                refuse "$SSH_PENALTIES_INTERIM could not be taken away; what stood is back"
            fi
            fresh="$(mktemp -- "$SSH_PENALTIES_FILE.XXXXXX")" || refuse "$SSH_PENALTIES_FILE cannot be written; what stood is back"
            if ! { printf '%s' "$text" > "$fresh" && chmod 0644 -- "$fresh" && sync -- "$fresh" \
                    && mv -f -- "$fresh" "$SSH_PENALTIES_FILE"; }; then
                rm -f -- "$fresh"
                refuse "$SSH_PENALTIES_FILE could not be written; what stood is back"
            fi
            if ! checked="$(sshd -t 2>&1)"; then
                refuse "sshd's own check refused these ranges, so what stood is back and sshd was not reloaded: ${checked##*$'\n'}"
            fi
            if ! reloaded="$(ssh_penalties_reload)"; then
                refuse "sshd did not reload, so what stood is back: ${reloaded##*$'\n'}"
            fi
            trap - EXIT HUP INT TERM
            [ -z "$reloaded" ] || printf '%s\n' "$reloaded"
            rm -f -- "$kept/own" "$kept/interim" || true
            rmdir -- "$kept" 2>/dev/null || true
            echo 'written'
        fi
        after="$(sshd_answers)" || refuse "sshd -T did not answer after the write: ${after##*$'\n'}"
        (
            set +f
            for conf in "$SSH_CONFIG" "$SSH_DROP_INS"/*.conf; do
                [ "$conf" != "$SSH_PENALTIES_FILE" ] && [ -f "$conf" ] || continue
                if grep -qiE '^[[:space:]]*PerSourcePenaltyExemptList([[:space:]=]|$)' -- "$conf"; then
                    printf 'foreign %s\n' "$conf"
                fi
            done
        )
        exempt="$(printf '%s\n' "$after" | sed -n 's/^persourcepenaltyexemptlist //p')"
        printf 'exempt %s\n' "${exempt:-none}"
        ;;
    ssh-passwords)
        # Whether sshd refuses every password while it goes on asking for one (since 83): on, off, or auto, which is on
        # unless somebody could still sign in with one. Prints "passwords refused", "asked <who could>" or "unasked" as it stands
        # after it, "passwords people <names>" where auto found some and wrote nothing, "passwords contained" on a
        # machine that is a container itself, "passwords old" for an sshd without PAMServiceName (before OpenSSH 9.8)
        # and "sshd none" for none, nothing written on those three either.
        [ $# -eq 2 ] && [ "$1" = write ] && [[ "$2" =~ ^(auto|on|off)$ ]] || usage
        if ! command -v sshd >/dev/null 2>&1; then
            echo 'sshd none'
            exit 0
        fi
        command -v systemd-detect-virt >/dev/null 2>&1 \
            || refuse "systemd-detect-virt is missing, so whether this machine is a container is not known; nothing was written"
        if systemd-detect-virt --quiet --container 2>/dev/null; then
            echo 'passwords contained'
            exit 0
        fi
        ssh_passwords_alone
        before="$(sshd_answers)" \
            || refuse "sshd's configuration as it stands does not pass its own check, so nothing was written: ${before##*$'\n'}"
        case $'\n'"$before" in
            *$'\n'"pamservicename "*) ;;
            *)
                echo 'passwords old'
                exit 0
                ;;
        esac
        if [ "$2" = off ]; then
            if [ -e "$SSH_PASSWORDS_FILE" ]; then
                ( ssh_passwords_switch off "$before" )
            fi
        elif ! ssh_passwords_refused "$before"; then
            [ -f /etc/pam.d/sshd ] && [ -d "$SSH_DROP_INS" ] && [ ! -L "$SSH_DROP_INS" ] \
                || refuse "sshd has no PAM service or no folder of drop-ins here; nothing was written"
            [ ! -L "$SSH_PASSWORDS_FILE" ] && [ ! -L "$SSH_PASSWORDS_PAM" ] \
                || refuse "a link stands where ssh-passwords writes; nothing was written"
            needs="$( set +f; grep -hiE '^[[:space:]]*AuthenticationMethods[[:space:]=].*(password|keyboard-interactive)' \
                -- "$SSH_CONFIG" "$SSH_DROP_INS"/*.conf 2>/dev/null )" || true
            [ -z "$needs" ] || refuse "sshd wants a password beside a key here (${needs%%$'\n'*}), which nobody could give any more; nothing was written"
            people="$(ssh_passwords_people "$before")"
            if [ "$2" = auto ] && [ -n "$people" ]; then
                printf 'passwords people %s\n' "$people"
                exit 0
            fi
            ( ssh_passwords_switch on "$before" )
        fi
        after="$(sshd_answers)" || refuse "sshd -T did not answer after it: ${after##*$'\n'}"
        if ssh_passwords_refused "$after"; then
            echo 'passwords refused'
        elif printf '%s\n' "$after" | grep -qE '^(password|kbdinteractive)authentication yes$'; then
            people="$(ssh_passwords_people "$after")"
            echo 'passwords asked'"${people:+ $people}"
        else
            echo 'passwords unasked'
        fi
        ;;
    ssh-keys)
        # Every key that opens an account here by the files sshd reads for it, read only (since 88): the lines of
        # ssh_keys_in, "unread <account>" where sshd or a file did not answer, "also command" and "also certificates"
        # where sshd lets in by more than files, "keys off" where it takes no key, "proof <fingerprint>" for each key
        # ssh-passwords proved with, "read" last once every account was looked at, "sshd none" for a machine without.
        # AIDEV-NOTE: an account without a shell is said too, as a key still opens its forwards.
        [ $# -eq 0 ] || usage
        if ! command -v sshd >/dev/null 2>&1; then
            echo 'sshd none'
            exit 0
        fi
        before="$(sshd_answers)" || refuse "sshd's configuration does not pass its own check: ${before##*$'\n'}"
        ! printf '%s\n' "$before" | grep -qx 'pubkeyauthentication no' || echo 'keys off'
        ! printf '%s\n' "$before" | grep -q '^authorizedkeyscommand [^n]' || echo 'also command'
        ! printf '%s\n' "$before" | grep -q '^trustedusercakeys /' || echo 'also certificates'
        while IFS=: read -r name _ _ _ _ home _; do
            [ -n "$name" ] && [ -d "$home" ] || continue
            files="$(sshd_answers -C "user=$name,host=localhost,addr=192.0.2.1" \
                | sed -n 's/^authorizedkeysfile //p')" || { printf 'unread %s\n' "$name"; continue; }
            for file in $files; do
                file="${file//%h/$home}"
                file="${file//%u/$name}"
                case "$file" in none) continue ;; /*) ;; *) file="$home/$file" ;; esac
                [ -f "$file" ] || continue
                ssh_keys_in "$name" "$file" || printf 'unread %s\n' "$name"
            done
        done < <(getent passwd)
        [ ! -f "$SSH_PROOFS" ] || sed 's/^/proof /' -- "$SSH_PROOFS"
        echo 'read'
        ;;
    ssh-recording)
        # What is started after an SSH sign-in, by the kernel's audit (since 89): on writes our own folder and unit and
        # runs Debian's auditd in it, never the distribution's service; off takes all of it away; state only says. Prints
        # "recording on|off|stopped", "recording none" (no sshd), "contained" (a container has no audit of its own),
        # "missing <program>" or "taken" where another audit daemon runs, nothing written on those; "lost <count>", what
        # the kernel and auditd dropped since the machine started; "again" where on found it stopped or without its rules and brought it back.
        # AIDEV-NOTE: nothing here can keep anybody out: the queue never makes a program wait
        # (--backlog_wait_time 0) and sshd knows nothing of it.
        [ $# -eq 1 ] && [[ "$1" =~ ^(on|off|state)$ ]] || usage
        exec 9>/run/hohenheim-ssh-recording.lock || refuse "the lock of the SSH recording cannot be opened"
        flock -w 20 9 || refuse "another change of the SSH recording is under way"
        if [ "$1" = off ]; then
            if [ -e "$SSH_RECORDING_UNIT_FILE" ]; then
                systemctl disable --now --quiet "$SSH_RECORDING_UNIT" 2>/dev/null || true
                ! systemctl is-active --quiet "$SSH_RECORDING_UNIT" || refuse "the SSH recording did not stop"
                rm -f -- "$SSH_RECORDING_UNIT_FILE"
                systemctl daemon-reload
            fi
            rm -rf -- "$SSH_RECORDING_CONFIG" "$SSH_RECORDING_RUN"
            rm -f -- "$SSH_RECORDING_SPOOL"
            echo 'recording off'
            exit 0
        fi
        if [ "$1" = on ]; then
            command -v sshd >/dev/null 2>&1 || { echo 'recording none'; exit 0; }
            command -v systemd-detect-virt >/dev/null 2>&1 \
                || refuse "systemd-detect-virt is missing, so whether this machine is a container is not known; nothing was written"
            if systemd-detect-virt --quiet --container 2>/dev/null; then echo 'recording contained'; exit 0; fi
            for program in auditd auditctl perl; do
                command -v "$program" >/dev/null 2>&1 || { printf 'recording missing %s\n' "$program"; exit 0; }
            done
            stands="$(auditctl -s 2>/dev/null)" || refuse "the kernel's audit does not answer; it may be switched off at boot (audit=0)"
            daemon="$(printf '%s\n' "$stands" | sed -n 's/^pid //p')"
            if [ "${daemon:-0}" != 0 ] && ! grep -q "/$SSH_RECORDING_UNIT\$" "/proc/$daemon/cgroup" 2>/dev/null; then
                echo 'recording taken'
                exit 0
            fi
            case "${SUDO_GID:-0}" in *[!0-9]*) refuse "sudo names no group this runs for" ;; esac
            ssh_recording_write "${SUDO_GID:-0}"
        fi
        if [ ! -e "$SSH_RECORDING_UNIT_FILE" ]; then
            echo 'recording off'
        elif ssh_recording_runs; then
            echo 'recording on'
        else
            echo 'recording stopped'
        fi
        # What auditd itself had no room for the kernel does not count: only auditd's own log says it.
        missed="$(journalctl -b -u "$SSH_RECORDING_UNIT" -o cat --no-pager 2>/dev/null \
            | grep -cE 'No buffer space available|queue to plugins is full' || true)"
        auditctl -s 2>/dev/null | awk -v missed="${missed:-0}" '$1 == "lost" { print "lost " $2 + missed }' || true
        ;;
    backups-own)
        # The backups folder of one storage area (BACKUPS_FOLDER), made when missing and given to the account sudo
        # runs this for (the service), mode 0700: only at the mount point of the first area, a further area that is
        # mounted or a mounted pool.
        [ $# -eq 1 ] || usage
        own_area_folder backups-own "$1" "$BACKUPS_FOLDER"
        ;;
    volume-copy-usage)
        # What one copy in the volume root's snapshot tree holds, as its btrfs quota group counts it (since 60): read
        # only, no file walked; the place checked as volume-read checks it.
        [ $# -eq 1 ] || usage
        ! on_zfs || refuse "a copy on ZFS is no subvolume of the snapshot tree"
        ! on_xfs || refuse "a copy on XFS has no quota group of its own"
        below "$VOLUME_ROOT/.snapshots" "$1" 2 2
        rel="$BELOW"
        enter "$VOLUME_ROOT" ".snapshots/${rel%/*}"
        leaf="${rel##*/}"
        [ ! -L "$leaf" ] || refuse "'$leaf' is a symlink"
        [ "$(stat -c %i "./$leaf" 2>/dev/null || true)" = 256 ] || refuse "'$1' is not a copy"
        btrfs qgroup show --raw -f "./$leaf"
        ;;
    volume-copies-apart)
        # What each of several copies of one app's folder in the volume root's snapshot tree, oldest first, holds that
        # no later one does (since 90): a line of bytes per copy but the last. btrfs compares the trees of two copies
        # and names what differs, reading no file; all of them within 120 seconds. A part a later copy holds as well
        # comes as a clone of it, counted by none. A comparison that fails ends the verb: nothing printed is a zero.
        [ $# -ge 2 ] || usage
        ! on_zfs || refuse "copies on ZFS are no subvolumes of the snapshot tree"
        ! on_xfs || refuse "copies on XFS are no subvolumes"
        copies=()
        within=''
        for copy in "$@"; do
            below "$VOLUME_ROOT/.snapshots" "$copy" 2 2
            [ -z "$within" ] || [ "$within" = "${BELOW%/*}" ] || refuse "the copies are not one app's"
            within="${BELOW%/*}"
            copies+=("./${BELOW##*/}")
        done
        enter "$VOLUME_ROOT" ".snapshots/$within"
        for copy in "${copies[@]}"; do
            [ ! -L "$copy" ] || refuse "'$copy' is a symlink"
            [ "$(stat -c %i "$copy" 2>/dev/null || true)" = 256 ] || refuse "'$copy' is not a copy"
        done
        while [ "${#copies[@]}" -gt 1 ]; do
            copy="${copies[0]}"
            copies=("${copies[@]:1}")
            later=()
            for other in "${copies[@]:1}"; do
                later+=(-c "$other")
            done
            left=$((120 - SECONDS))
            [ "$left" -gt 0 ] || refuse "the copies were not compared within 120 seconds"
            timeout "$left" btrfs -q send --no-data -p "${copies[0]}" ${later[@]+"${later[@]}"} "$copy" \
                | btrfs receive --dump \
                | awk '$1 == "update_extent" { sub(/.* len=/, ""); s += $0 } END { printf "%.0f\n", s }'
        done
        ;;
    card-speed)
        # One graphics card's speed (since 62): set writes one of CARD_LEVELS to CARD_LEVEL_FILE of the card at one
        # PCI address, only while the card there has the <vendor>:<device> given and a driver of CARD_DRIVERS, reads it
        # back and prints "card <address> <level>" as the file says it after. Nothing else is written. The kernel
        # forgets it at every start; the controller settles it each minute.
        [ $# -eq 4 ] && [ "$1" = set ] || usage
        [[ "$2" =~ ^[0-9a-f]{4}:[0-9a-f]{2}:[0-9a-f]{2}\.[0-7]$ ]] || refuse "'$2' is no PCI address; nothing was set"
        [[ "$3" =~ ^[0-9a-f]{4}:[0-9a-f]{4}$ ]] || refuse "'$3' names no card as <vendor>:<device>; nothing was set"
        level=""
        for known in $CARD_LEVELS; do
            [ "$4" != "$known" ] || level="$known"
        done
        [ -n "$level" ] || refuse "'$4' is no speed of a card Hohenheim sets; nothing was set"
        card="$CARD_PCI/$2"
        [ -d "$card" ] || refuse "no device is at $2; nothing was set"
        ids="$(cat -- "$card/vendor" 2>/dev/null || true):$(cat -- "$card/device" 2>/dev/null || true)"
        ids="${ids//0x/}"
        [ "$ids" = "$3" ] || refuse "the device at $2 is ${ids}, not $3; nothing was set"
        driver="$(readlink -- "$card/driver" 2>/dev/null || true)"
        driver="${driver##*/}"
        taken=""
        for known in $CARD_DRIVERS; do
            [ "$driver" != "$known" ] || taken="$known"
        done
        [ -n "$taken" ] || refuse "the card at $2 is driven by ${driver:-no driver}, whose speed Hohenheim does not set; nothing was set"
        file="$card/$CARD_LEVEL_FILE"
        [ -f "$file" ] && [ ! -L "$file" ] || refuse "the card at $2 has no $CARD_LEVEL_FILE; nothing was set"
        printf '%s\n' "$level" 2>/dev/null > "$file" || refuse "$file did not take $level"
        now=""
        IFS= read -r now < "$file" || true
        [ "$now" = "$level" ] || refuse "$file says ${now:-nothing} after $level was written"
        printf 'card %s %s\n' "$2" "$level"
        ;;
    machine-firmware)
        # The name of the firmware variables file one virtual machine's qemu.nvram links to (since 64), read in the
        # machine's folder on whichever pool below MACHINE_POOLS holds it: MACHINE_SAID and that name for a link naming
        # a plain file of that folder, MACHINE_NONE for anything else (a machine that never ran, a pool that mounts it
        # only while it runs, no such machine). Only the link is read; nothing is written.
        [ $# -eq 1 ] || usage
        [[ "$1" =~ ^[A-Za-z0-9][A-Za-z0-9-]*$ ]] || refuse "'$1' is no machine name"
        named="$(set +f; for link in "$MACHINE_POOLS"/*/virtual-machines/"$1"/qemu.nvram; do
            if [ -L "$link" ] && [ -f "$link" ]; then readlink -- "$link" || true; fi; done)"
        if [[ "$named" =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]]; then
            printf '%s%s\n' "$MACHINE_SAID" "$named"
        else
            printf '%s%s\n' "$MACHINE_SAID" "$MACHINE_NONE"
        fi
        ;;
    loop-direct)
        # Each storage root this helper was installed with, the volume root and every --area, whose filesystem lies in a
        # loop file: its loop device put on direct I/O (since 76), one line a root saying what it was or is now
        # (loop_direct). A root on a real partition, or with no loop device, is left alone; no device is ever named by
        # the caller. The switch is live and reversible, and the kernel forgets it at every unmount.
        # AIDEV-NOTE: without direct I/O the loop driver's worker (Workqueue: loop0 loop_workfn) writes through the page
        # cache of the file and charges that cache to the memory cgroup of the app that wrote. It allocates there with
        # GFP_NOIO, so it cannot reclaim, and the kernel kills in that app: 590 times in nine days on one live server, a
        # database during its own dump among them. Proven with 256 MB containers writing 1.5 GB: cached 3 kills and 41
        # kernel traces of that worker, direct none of either, cached again a kill.
        [ $# -eq 0 ] || usage
        for root in "$VOLUME_ROOT_FIRST" ${AREA_ROOTS[@]+"${AREA_ROOTS[@]}"}; do
            loop_direct "$root"
        done
        ;;
    guest-swap)
        # An in-place restore's swap of a machine's images from its stand-in (since 66). probe: whether the machine's
        # folder is there and each pool named clones a file without writing its data, said as SWAP_SAID and
        # SWAP_REFLINK, or SWAP_REFRESH and the first pool that does not; nothing is left behind. Since 67 it takes the
        # state files reflink will be given and refuses one reflink would refuse, and once the stand-in stands (asked
        # again after its fill, before the machine stops) it judges the stand-in's files as reflink does, saying
        # SWAP_REFRESH and why for one that does not fit. reflink: with the
        # machine and its stand-in both stopped, its image, each data disk's and each state file named cloned from the
        # stand-in beside its file in the machine (SWAP_PART, given the NOCOW flag of the file it clones, as btrfs
        # clones only between files alike, its length checked), and only once every part stands each renamed over its
        # file. A failure before the first rename removes every part and exits 5, the machine as it was; one after it
        # exits 6, for the caller to put the machine back from its way back. Both folders derive from the machine's
        # name, which must be a controller's instance; its stand-in is that name and SWAP_STAND_IN.
        [ $# -ge 3 ] || usage
        swap_mode="$1"; swap_guest="$2"; swap_pool="$3"; shift 3
        case "$swap_mode" in probe|reflink|measure|subvolume|drop|back) ;; *) usage ;; esac
        [[ "$swap_guest" =~ $SWAP_GUEST ]] || refuse "'$swap_guest' is no machine of a controller"
        [[ "$swap_pool" =~ ^[A-Za-z0-9][A-Za-z0-9_.-]*$ ]] || refuse "'$swap_pool' is no pool name"
        swap_stand_in="$swap_guest$SWAP_STAND_IN"
        # The referenced bytes and referenced limit of the subvolume $1's own qgroup (since 73); fails where $1 is no
        # subvolume's root (a folder's figures would be its parent's), where btrfs gives no one row of them, or where it
        # says its quotas are inconsistent.
        swap_qgroup() {
            local q
            { [ ! -L "$1" ] && [ "$(stat -c %i -- "$1" 2>/dev/null || true)" = 256 ]; } || return 1
            q="$(btrfs qgroup show -re --raw -f -- "$1" 2>&1)" || return 1
            case "$q" in *inconsistent*) return 1 ;; esac
            q="$(printf '%s\n' "$q" | awk '$1 ~ /^0\/[0-9]+$/ {print $2, $4}')"
            [[ "$q" =~ ^[0-9]+\ ([0-9]+|none)$ ]] || return 1
            printf '%s\n' "$q"
        }
        # What a system container's root would hold against its root size limit (since 73), said as SWAP_SAID,
        # SWAP_ROOM and three figures GuestSwap judges: the referenced bytes of the stand-in's subvolume ("-" while none
        # stands), of the container's own, and the container's referenced limit ("none" where its pool keeps no
        # quotas); "unread" for a figure btrfs did not give, also the limit where it did not say whether quotas are on.
        swap_room() {
            swap_held=-; swap_own=unread; swap_limit=none
            if [ -e "$swap_source" ] || [ -L "$swap_source" ]; then swap_held=unread; fi
            if swap_quotas="$(btrfs qgroup show -- "$MACHINE_POOLS/$swap_pool" 2>&1)" \
                    || [[ "$swap_quotas" != *'quotas not enabled'* ]]; then
                swap_limit=unread
                if timeout 60 btrfs filesystem sync "$MACHINE_POOLS/$swap_pool" >/dev/null 2>&1; then
                    if swap_row="$(swap_qgroup "$swap_folder")"; then read -r swap_own swap_limit <<< "$swap_row"; fi
                    if [ "$swap_held" = unread ] && swap_row="$(swap_qgroup "$swap_source")"; then
                        read -r swap_held _ <<< "$swap_row"
                    fi
                fi
            fi
            printf '%s%s %s %s %s\n' "$SWAP_SAID" "$SWAP_ROOM" "$swap_held" "$swap_own" "$swap_limit"
        }
        if [ "$swap_mode" = measure ]; then
            # What Incus's refresh of a system container from its filled stand-in writes (since 71): rsync's dry run
            # with the flags Incus 7.3 gives that refresh (seen on Daystrom 2026-12-19), said as SWAP_SAID, SWAP_WRITTEN
            # and the bytes of the files it would write whole (GuestSwap.refreshBytes). Only on btrfs, where it was
            # measured, its pool synced first so what the fill wrote is counted in what the pool says is free, and
            # only where both folders hold a root; anything else is refused, never a figure.
            [ $# -eq 0 ] || usage
            swap_folder="$MACHINE_POOLS/$swap_pool/containers/$swap_guest"
            swap_source="$MACHINE_POOLS/$swap_pool/containers/$swap_stand_in"
            { [ ! -L "$MACHINE_POOLS/$swap_pool" ] \
                && [ "$(stat -f -c %T -- "$MACHINE_POOLS/$swap_pool" 2>/dev/null || true)" = btrfs ]; } \
                || refuse "pool '$swap_pool' is no btrfs pool"
            swap_room
            for swap_root in "$swap_folder" "$swap_source"; do
                { [ ! -L "$swap_root" ] && [ ! -L "$swap_root/rootfs" ] && [ -d "$swap_root/rootfs" ] \
                    && [ -n "$(ls -A -- "$swap_root/rootfs")" ]; } || refuse "$swap_root holds no root"
            done
            btrfs filesystem sync "$MACHINE_POOLS/$swap_pool" >/dev/null || refuse "pool '$swap_pool' was not synced"
            swap_stats="$(LC_ALL=C rsync -n -a -HA --sparse --devices --delete --numeric-ids --modify-window=-1 \
                --xattrs --filter='-x security.selinux' --stats -- "$swap_source/" "$swap_folder")" \
                || refuse "rsync's dry run of $swap_guest failed"
            swap_bytes="$(printf '%s\n' "$swap_stats" \
                | sed -n 's/^Total transferred file size: \([0-9,]*\) bytes$/\1/p' | tr -d ,)"
            [[ "$swap_bytes" =~ ^[0-9]+$ ]] || refuse "rsync's dry run of $swap_guest named no bytes"
            printf '%s%s %s\n' "$SWAP_SAID" "$SWAP_WRITTEN" "$swap_bytes"
            exit 0
        fi
        # A system container's swap by its subvolume (since 72): on btrfs the container's folder is one subvolume
        # (rootfs, metadata.yaml, templates/, backup.yaml, credentials/; its root size the referenced limit of its
        # qgroup), so the stand-in's is snapshotted beside it (SWAP_PART), given the container's own backup.yaml and
        # credentials and its qgroup limits, and exchanged with it in one rename (renameat2 RENAME_EXCHANGE): the
        # container's folder is at no moment missing, its snapshots, definition and ID mapping stay its own, and no file
        # is skipped by a size and time check as the refresh skips it (measured on Daystrom 2026-12-19, Incus 7.3).
        # probe (no further arguments, the container's folder standing) says SWAP_SUBVOLUME or SWAP_REFRESH and why;
        # subvolume does it with both stopped, a failure before the exchange removing the part, exit 5, the container
        # as it was; drop removes the part left aside afterwards, the container's old subvolume, and says
        # SWAP_DROPPED (also when none stands).
        swap_folder="$MACHINE_POOLS/$swap_pool/containers/$swap_guest"
        swap_source="$MACHINE_POOLS/$swap_pool/containers/$swap_stand_in"
        swap_aside="$swap_folder$SWAP_PART"
        swap_subvolume() {
            # Whether $1 is a subvolume's own root holding a non-empty rootfs and no subvolume below it (a snapshot
            # takes none of those along), said in swap_why where not.
            if [ -L "$1" ] || [ ! -d "$1" ] || [ "$(stat -c %i -- "$1" 2>/dev/null || true)" != 256 ]; then
                swap_why="$1 is no subvolume"; return 1
            fi
            if [ -L "$1/rootfs" ] || [ ! -d "$1/rootfs" ] || [ -z "$(ls -A -- "$1/rootfs")" ]; then
                swap_why="$1 holds no root"; return 1
            fi
            if [ -n "$(btrfs subvolume list -o -- "$1" 2>/dev/null || echo unread)" ]; then
                swap_why="$1 holds subvolumes of its own"; return 1
            fi
        }
        swap_btrfs() {
            [ ! -L "$MACHINE_POOLS/$swap_pool" ] \
                && [ "$(stat -f -c %T -- "$MACHINE_POOLS/$swap_pool" 2>/dev/null || true)" = btrfs ]
        }
        if [ "$swap_mode" = drop ]; then
            [ $# -eq 0 ] || usage
            if [ -e "$swap_aside" ] || [ -L "$swap_aside" ]; then
                { [ ! -L "$swap_aside" ] && [ "$(stat -c %i -- "$swap_aside" 2>/dev/null || true)" = 256 ]; } \
                    || refuse "$swap_aside is no subvolume"
                # AIDEV-NOTE: (since 74, measured on Daystrom 2026-12-20, kernel 7.1.5, Incus 7.3) btrfs marks the
                # pool's qgroups inconsistent when it drops a subvolume born as a snapshot and written since while a
                # snapshot taken of it after those writes still holds its tree: the dropped one's qgroup keeps the
                # bytes it inherited at birth. The way back is such a snapshot of the old subvolume, and Incus's delete
                # of it returns while the cleaner may still be dropping it (or drop this one first), so every drop
                # asked before is awaited first.
                timeout 100 btrfs subvolume sync -- "$MACHINE_POOLS/$swap_pool" >/dev/null \
                    || refuse "the subvolumes removed before $swap_aside were not all dropped yet"
                btrfs subvolume delete -- "$swap_aside" >/dev/null || refuse "$swap_aside could not be removed"
            fi
            printf '%s%s\n' "$SWAP_SAID" "$SWAP_DROPPED"
            exit 0
        fi
        # back (since 74) puts a stopped container back on the subvolume its way back (a snapshot of it Incus took
        # before the swap, named) was taken of, instead of restoring that snapshot: by exchanging it back from aside,
        # saying SWAP_RETURNED, or saying SWAP_HELD where the container's folder already is that one (no exchange was
        # made). Whatever lies aside afterwards is no snapshot's origin, so its drop leaves the qgroups whole; a
        # container that holds neither is refused, nothing exchanged.
        if [ "$swap_mode" = back ]; then
            [ $# -eq 1 ] || usage
            [[ "$1" =~ ^[A-Za-z0-9][A-Za-z0-9_.-]*$ ]] || refuse "'$1' is no snapshot name"
            swap_btrfs || refuse "pool '$swap_pool' is no btrfs pool"
            swap_state="$(incus query "/1.0/instances/$swap_guest/state" 2>/dev/null)" \
                || refuse "Incus did not say whether $swap_guest runs"
            [[ "$swap_state" == *'"status": "Stopped"'* ]] || refuse "$swap_guest is not stopped"
            # The UUID ($2 = UUID) or the parent's ($2 = Parent) of the subvolume whose own root $1 is; none else.
            swap_uuid() {
                [ ! -L "$1" ] && [ "$(stat -c %i -- "$1" 2>/dev/null || true)" = 256 ] || return 0
                btrfs subvolume show -- "$1" 2>/dev/null \
                    | awk -v of="$2" '(of == "UUID" && $1 == "UUID:") || (of == "Parent" && $1 == "Parent" \
                        && $2 == "UUID:") { print $NF; exit }' || true
            }
            swap_origin="$(swap_uuid "$MACHINE_POOLS/$swap_pool/containers-snapshots/$swap_guest/$1" Parent)"
            [[ "$swap_origin" =~ ^[0-9a-f]{8}-[0-9a-f-]{27}$ ]] \
                || refuse "the way back $1 of $swap_guest names no subvolume it was taken of"
            if [ "$(swap_uuid "$swap_folder" UUID)" = "$swap_origin" ]; then
                printf '%s%s\n' "$SWAP_SAID" "$SWAP_HELD"
                exit 0
            fi
            [ "$(swap_uuid "$swap_aside" UUID)" = "$swap_origin" ] \
                || refuse "neither $swap_folder nor $swap_aside is the subvolume the way back $1 was taken of"
            mv --exchange -T -- "$swap_aside" "$swap_folder" || refuse "the subvolumes were not exchanged back"
            printf '%s%s\n' "$SWAP_SAID" "$SWAP_RETURNED"
            exit 0
        fi
        if [ "$swap_mode" = probe ] && [ -d "$swap_folder" ] && [ ! -L "$swap_folder" ]; then
            [ $# -eq 0 ] || usage
            swap_way="$SWAP_SUBVOLUME"
            if ! swap_btrfs; then
                swap_way="$SWAP_REFRESH pool '$swap_pool' is no btrfs pool"
            elif ! mv --help 2>/dev/null | grep -q -- '--exchange'; then
                swap_way="$SWAP_REFRESH mv cannot exchange two folders"
            elif ! swap_subvolume "$swap_folder"; then
                swap_way="$SWAP_REFRESH $swap_why"
            elif [ -e "$swap_aside" ] || [ -L "$swap_aside" ]; then
                swap_way="$SWAP_REFRESH $swap_aside stands"
            elif ! btrfs qgroup show -re --raw -f -- "$swap_folder" >/dev/null 2>&1 \
                    && btrfs qgroup show -- "$MACHINE_POOLS/$swap_pool" >/dev/null 2>&1; then
                swap_way="$SWAP_REFRESH the root size limit of $swap_guest was not read"
            elif { [ -e "$swap_source" ] || [ -L "$swap_source" ]; } && ! swap_subvolume "$swap_source"; then
                swap_way="$SWAP_REFRESH $swap_why"
            fi
            swap_room
            printf '%s%s\n' "$SWAP_SAID" "$swap_way"
            exit 0
        fi
        if [ "$swap_mode" = subvolume ]; then
            [ $# -eq 0 ] || usage
            swap_btrfs || refuse "pool '$swap_pool' is no btrfs pool"
            for swap_name in "$swap_guest" "$swap_stand_in"; do
                swap_state="$(incus query "/1.0/instances/$swap_name/state" 2>/dev/null)" \
                    || refuse "Incus did not say whether $swap_name runs"
                [[ "$swap_state" == *'"status": "Stopped"'* ]] || refuse "$swap_name is not stopped"
            done
            swap_parted=""
            swap_untouched() {
                if [ -n "$swap_parted" ]; then btrfs subvolume delete -- "$swap_aside" >/dev/null 2>&1 || true; fi
                printf 'hohenheim-helper: %s; %s was left as it was\n' "$1" "$swap_guest" >&2
                exit 5
            }
            swap_subvolume "$swap_folder" || swap_untouched "$swap_why"
            swap_subvolume "$swap_source" || swap_untouched "$swap_why"
            { [ ! -e "$swap_aside" ] && [ ! -L "$swap_aside" ]; } || swap_untouched "$swap_aside stands"
            # The referenced and exclusive limits of the container's qgroup, read before anything is made: none
            # where quotas are off; a pool with quotas whose limits are not read is refused.
            swap_limits=""
            if btrfs qgroup show -- "$MACHINE_POOLS/$swap_pool" >/dev/null 2>&1; then
                swap_limits="$(btrfs qgroup show -re --raw -f -- "$swap_folder" 2>/dev/null \
                    | awk 'NR > 2 {print $4, $5}')"
                [[ "$swap_limits" =~ ^([0-9]+|none)\ ([0-9]+|none)$ ]] \
                    || swap_untouched "the root size limit of $swap_guest was not read"
            fi
            btrfs subvolume snapshot -- "$swap_source" "$swap_aside" >/dev/null \
                || swap_untouched "$swap_stand_in could not be snapshotted"
            swap_parted=1
            for swap_kept in backup.yaml credentials; do
                rm -rf -- "${swap_aside:?}/$swap_kept" || swap_untouched "$swap_aside/$swap_kept could not be removed"
                if [ -e "$swap_folder/$swap_kept" ] || [ -L "$swap_folder/$swap_kept" ]; then
                    cp -a -- "$swap_folder/$swap_kept" "$swap_aside/$swap_kept" \
                        || swap_untouched "$swap_kept of $swap_guest could not be carried over"
                fi
            done
            if [ -n "$swap_limits" ]; then
                read -r swap_rfer swap_excl <<< "$swap_limits"
                for swap_limit in "$swap_rfer" "-e $swap_excl"; do
                    [[ "$swap_limit" == *none ]] && continue
                    # shellcheck disable=SC2086
                    btrfs qgroup limit $swap_limit -- "$swap_aside" \
                        || swap_untouched "the root size limit of $swap_guest could not be given"
                done
            fi
            mv --exchange -T -- "$swap_aside" "$swap_folder" || swap_untouched "the subvolumes were not exchanged"
            printf '%s%s\n' "$SWAP_SAID" "$SWAP_SUBVOLUME"
            exit 0
        fi
        swap_folder="$MACHINE_POOLS/$swap_pool/virtual-machines/$swap_guest"
        swap_source="$MACHINE_POOLS/$swap_pool/virtual-machines/$swap_stand_in"
        swap_from=("$swap_source/$SWAP_IMAGE"); swap_to=("$swap_folder/$SWAP_IMAGE")
        swap_pools=("$swap_pool"); swap_states=(); swap_named=""; swap_why=""
        # The one list of the state files a machine's archive carries (NativeSnapshotSupport.STATE_FILE), which probe
        # and reflink both take: the link to its firmware variables, or one TPM's state in that TPM's folder.
        swap_carried() {
            [ "$1" = "$SWAP_VARIABLES" ] \
                || [[ "$1" =~ ^tpm\.$SWAP_TPM_DEVICE/(.+)$ && "${BASH_REMATCH[1]}" == "$SWAP_TPM_STATE" ]]
        }
        # The stand-in's files the state files name, each added to what is cloned: its firmware variables under the
        # name its link gives, which must be one SWAP_VARIABLES_FILE takes, and every file cloned a plain one. Read by
        # probe once the stand-in stands and by reflink before any part is made; says why not in swap_why.
        swap_sources() {
            for swap_state in ${swap_states[@]+"${swap_states[@]}"}; do
                if [ "$swap_state" = "$SWAP_VARIABLES" ]; then
                    swap_named="$(readlink -- "$swap_source/$SWAP_VARIABLES" 2>/dev/null || true)"
                    if [[ ! "$swap_named" =~ $SWAP_VARIABLES_FILE ]]; then
                        swap_why="the stand-in's $SWAP_VARIABLES names no firmware variables file"
                        return 1
                    fi
                    swap_from+=("$swap_source/$swap_named"); swap_to+=("$swap_folder/$swap_named")
                else
                    swap_from+=("$swap_source/$swap_state"); swap_to+=("$swap_folder/$swap_state")
                fi
            done
            for swap_file in "${swap_from[@]}"; do
                if [ ! -f "$swap_file" ] || [ -L "$swap_file" ]; then
                    swap_why="$swap_file is no plain file"
                    return 1
                fi
            done
        }
        for item in "$@"; do
            if [[ "$item" =~ ^([A-Za-z0-9][A-Za-z0-9_-]*)@([A-Za-z0-9][A-Za-z0-9_.-]*)$ ]]; then
                swap_pools+=("${BASH_REMATCH[2]}")
                swap_from+=("$MACHINE_POOLS/${BASH_REMATCH[2]}/custom/${SWAP_PROJECT}_$swap_stand_in-${BASH_REMATCH[1]}/$SWAP_IMAGE")
                swap_to+=("$MACHINE_POOLS/${BASH_REMATCH[2]}/custom/${SWAP_PROJECT}_$swap_guest-${BASH_REMATCH[1]}/$SWAP_IMAGE")
            elif swap_carried "$item"; then
                swap_states+=("$item")
            else
                refuse "'$item' is no data disk or state file a machine's archive carries"
            fi
        done
        if [ "$swap_mode" = probe ]; then
            swap_way="$SWAP_REFLINK"
            if [ -L "$swap_folder" ] || [ ! -d "$swap_folder" ]; then swap_way="$SWAP_REFRESH $swap_pool"; fi
            if [ "$swap_way" = "$SWAP_REFLINK" ] && { [ -e "$swap_source" ] || [ -L "$swap_source" ]; }; then
                if [ -L "$swap_source" ] || [ ! -d "$swap_source" ]; then
                    swap_way="$SWAP_REFRESH $swap_source is no folder"
                elif ! swap_sources; then
                    swap_way="$SWAP_REFRESH $swap_why"
                fi
            fi
            for swap_probed in "${swap_pools[@]}"; do
                [ "$swap_way" = "$SWAP_REFLINK" ] || break
                swap_probe="$MACHINE_POOLS/$swap_probed/.hohenheim-swap-probe"
                if [ -L "$MACHINE_POOLS/$swap_probed" ] \
                        || [ "$(stat -f -c %T -- "$MACHINE_POOLS/$swap_probed" 2>/dev/null || true)" != btrfs ] \
                        || ! head -c 65536 /dev/urandom > "$swap_probe" 2>/dev/null \
                        || ! cp --reflink=always -- "$swap_probe" "$swap_probe$SWAP_PART" 2>/dev/null; then
                    swap_way="$SWAP_REFRESH $swap_probed"
                fi
                rm -f -- "$swap_probe" "$swap_probe$SWAP_PART"
            done
            printf '%s%s\n' "$SWAP_SAID" "$swap_way"
            exit 0
        fi
        for swap_name in "$swap_guest" "$swap_stand_in"; do
            swap_state="$(incus query "/1.0/instances/$swap_name/state" 2>/dev/null)" \
                || refuse "Incus did not say whether $swap_name runs"
            [[ "$swap_state" == *'"status": "Stopped"'* ]] || refuse "$swap_name is not stopped"
        done
        swap_parts=()
        swap_untouched() {
            rm -f -- ${swap_parts[@]+"${swap_parts[@]}"}
            printf 'hohenheim-helper: %s; %s was left as it was\n' "$1" "$swap_guest" >&2
            exit 5
        }
        swap_sources || swap_untouched "$swap_why"
        for swap_at in "${!swap_from[@]}"; do
            swap_file="${swap_from[$swap_at]}"; swap_over="${swap_to[$swap_at]}"; swap_part="$swap_over$SWAP_PART"
            if [[ "$swap_over" == */tpm.*/"$SWAP_TPM_STATE" ]] && [ ! -e "${swap_over%/*}" ]; then
                mkdir -m 0700 -- "${swap_over%/*}" || swap_untouched "${swap_over%/*} could not be made"
            fi
            [ -d "${swap_over%/*}" ] && [ ! -L "${swap_over%/*}" ] || swap_untouched "${swap_over%/*} is no folder"
            [ ! -L "$swap_over" ] && { [ ! -e "$swap_over" ] || [ -f "$swap_over" ]; } \
                || swap_untouched "$swap_over is no plain file"
            rm -f -- "$swap_part" || swap_untouched "$swap_part stood and could not be removed"
            swap_parts+=("$swap_part")
            : > "$swap_part" || swap_untouched "$swap_part could not be made"
            swap_attrs="$(lsattr -- "$swap_file" 2>/dev/null)" || swap_untouched "the flags of $swap_file were not read"
            if [[ "${swap_attrs%% *}" == *C* ]]; then swap_flag=+C; else swap_flag=-C; fi
            chattr "$swap_flag" -- "$swap_part" 2>/dev/null || swap_untouched "$swap_part could not be given $swap_flag"
            cp --reflink=always --preserve=mode -- "$swap_file" "$swap_part" 2>/dev/null \
                || swap_untouched "$swap_file could not be cloned beside $swap_over"
            [ "$(stat -c %s -- "$swap_file")" = "$(stat -c %s -- "$swap_part")" ] \
                || swap_untouched "$swap_part is not as long as $swap_file"
        done
        if [ -n "$swap_named" ]; then
            swap_over="$swap_folder/$SWAP_VARIABLES"
            [ ! -e "$swap_over" ] || [ -L "$swap_over" ] || swap_untouched "$swap_over is no link"
            rm -f -- "$swap_over$SWAP_PART"
            swap_parts+=("$swap_over$SWAP_PART"); swap_to+=("$swap_over")
            ln -s -- "$swap_named" "$swap_over$SWAP_PART" || swap_untouched "$swap_over$SWAP_PART could not be made"
        fi
        swap_done=0
        for swap_at in "${!swap_parts[@]}"; do
            if ! mv -f -T -- "${swap_parts[$swap_at]}" "${swap_to[$swap_at]}"; then
                rm -f -- "${swap_parts[@]:$swap_at}"
                printf 'hohenheim-helper: %s was not renamed over %s after %s of %s; put %s back from its way back\n' \
                    "${swap_parts[$swap_at]}" "${swap_to[$swap_at]}" "$swap_done" "${#swap_parts[@]}" "$swap_guest" >&2
                exit 6
            fi
            swap_done=$((swap_done + 1))
        done
        printf '%sreflinked %s\n' "$SWAP_SAID" "$swap_done"
        ;;
    updates-read)
        # What this machine says of its system and its packages; "packages" lists every installed one instead.
        [ $# -eq 0 ] || { [ $# -eq 1 ] && [ "$1" = packages ]; } || usage
        if ! command -v apt-get >/dev/null 2>&1; then
            updates_section os; cat /etc/os-release
            updates_section kernel; uname -r
            updates_section end
        elif [ $# -eq 1 ]; then
            LC_ALL=C dpkg-query -W -f '${db:Status-Abbrev}\t${Package}\t${Architecture}\t${Version}\t${binary:Summary}\n'
        else
            updates_read
        fi
        ;;
    updates-lists)
        [ $# -eq 0 ] || usage
        command -v apt-get >/dev/null 2>&1 || refuse "this machine has no apt-get"
        updates_lists
        ;;
    updates-rehearse)
        # What an install of the names on stdin would do, from apt's own rehearsal: nothing is changed.
        [ $# -eq 1 ] || usage
        case "$1" in pressed|nightly) ;; *) usage ;; esac
        command -v apt-get >/dev/null 2>&1 || refuse "this machine has no apt-get"
        mapfile -t -n 5001 UPDATES_ASKED
        [ "${#UPDATES_ASKED[@]}" -le 5000 ] || refuse "more than 5000 packages were named"
        for name in "${UPDATES_ASKED[@]}"; do [[ "$name" =~ $updates_plain ]] || refuse "'$name' is no package name"; done
        updates_choose "$1"
        printf '%s\n' "$UPDATES_SIM" | grep -E '^(Inst|Remv) ' || true
        if [ "${#UPDATES_TAKES[@]}" -gt 0 ]; then
            fetch="$(updates_bytes)"
            echo "fetch $fetch"
            updates_room "$fetch"
            updates_would_start
        fi
        ;;
    updates-start)
        # Starts an install of the names on stdin (mend and database take none) in a unit of its own, and answers at
        # once; the same number again is the same install, never a second.
        [ $# -eq 2 ] || usage
        [[ "$1" =~ ^[0-9a-f]{32}$ ]] || usage
        case "$2" in pressed|nightly|mend|database) ;; *) usage ;; esac
        command -v apt-get >/dev/null 2>&1 || refuse "this machine has no apt-get"
        mapfile -t -n 5001 UPDATES_ASKED
        [ "${#UPDATES_ASKED[@]}" -le 5000 ] || refuse "more than 5000 packages were named"
        for name in "${UPDATES_ASKED[@]}"; do [[ "$name" =~ $updates_plain ]] || refuse "'$name' is no package name"; done
        # Passed through by apt's own account, which fetches without root; each install's folder is root's alone.
        mkdir -p -m 0711 -- "$UPDATES_DIR"
        # An install's folder goes a month after it; the lists' own files stay.
        find "$UPDATES_DIR" -mindepth 1 -maxdepth 1 -type d -regextype posix-extended -regex '.*/[0-9a-f]{32}' \
            -mtime +31 -exec rm -rf -- {} +
        UPDATES_RUN="$UPDATES_DIR/$1"
        if ! mkdir -m 0700 -- "$UPDATES_RUN" 2>/dev/null; then
            echo "started before"
            exit 0
        fi
        printf '%s\n' "$2" > "$UPDATES_RUN/mode"
        [ "${#UPDATES_ASKED[@]}" -eq 0 ] || printf '%s\n' "${UPDATES_ASKED[@]}" > "$UPDATES_RUN/asked"
        [ -e "$UPDATES_RUN/asked" ] || : > "$UPDATES_RUN/asked"
        systemd-run --quiet --collect --unit="hohenheim-updates-$1" --description="Hohenheim: this machine's updates" \
            --property=KillMode=process --property=TimeoutStopSec=600 "$0" updates-work "$1" >/dev/null 2>&1 \
            || [ -d "$UPDATES_RUN/working" ] || systemctl --quiet is-active "hohenheim-updates-$1.service" \
            || { rm -rf -- "$UPDATES_RUN"; refuse "systemd could not start the install; nothing was done"; }
        echo started
        ;;
    updates-work)
        # The install's own unit runs this, nobody else: a folder updates-start made and no install worked on yet.
        [ $# -eq 1 ] || usage
        [[ "$1" =~ ^[0-9a-f]{32}$ ]] || usage
        UPDATES_RUN="$UPDATES_DIR/$1"
        grep -q "^0::/system\.slice/hohenheim-updates-$1\.service$" /proc/self/cgroup || refuse "only the install's own unit does this"
        exec 8>"$UPDATES_RUN/alive"
        # Waited for a moment: updates-follow holds it as long as it looks.
        flock -w 10 8 || refuse "this install is worked on now"
        mkdir -- "$UPDATES_RUN/working" 2>/dev/null || refuse "this install was worked on before"
        updates_work
        ;;
    updates-follow)
        # Where an install stands: its story from line $2 on, then "running", "end <how>", or "gone" for one nobody
        # works on any more and that never said its end (the machine went down in the middle).
        [ $# -eq 2 ] || usage
        [[ "$1" =~ ^[0-9a-f]{32}$ ]] && [[ "$2" =~ ^[1-9][0-9]{0,5}$ ]] || usage
        UPDATES_RUN="$UPDATES_DIR/$1"
        [ -d "$UPDATES_RUN" ] || { echo unknown; exit 0; }
        # AIDEV-NOTE: never asked of systemctl: while systemd's own packages are replaced it fails with "symbol lookup
        # error" (Debian 13, 2026-12-28), which would call a working install gone. The worker holds the lock of its
        # folder for its life, and only a lock that was free (exit 0) says it is gone; one not started yet has a minute.
        flock -n "$UPDATES_RUN/alive" true 2>/dev/null
        active=$?
        if [ ! -d "$UPDATES_RUN/working" ] && [ -n "$(find "$UPDATES_RUN/mode" -mmin -1 2>/dev/null)" ]; then
            active=1
        fi
        # Its end is looked for before its story, so a story told with an end is whole.
        ended="$(cat "$UPDATES_RUN/end" 2>/dev/null)"
        [ ! -e "$UPDATES_RUN/said" ] || tail -n "+$2" "$UPDATES_RUN/said" | sed 's/^/said /'
        if [ -n "$ended" ]; then
            echo "end $ended"
        elif [ "$active" -ne 0 ]; then
            echo running
        else
            echo gone
        fi
        ;;
    updates-own)
        # Whether Hohenheim does this machine's nightly updates: on switches the machine's own off by a file of the
        # helper's own, off takes that file away, so the machine does again what it did before.
        [ $# -eq 1 ] || usage
        case "$1" in
            on)
                [ -d /etc/apt/apt.conf.d ] || refuse "this machine has no apt settings"
                printf '// Hohenheim installs the security updates of this machine every night, so the machine itself does not.\nAPT::Periodic::Unattended-Upgrade "0";\n' \
                    > "$UPDATES_TAKEN.new" && chmod 0644 "$UPDATES_TAKEN.new" && mv "$UPDATES_TAKEN.new" "$UPDATES_TAKEN" \
                    || refuse "the setting could not be written; nothing was changed"
                ;;
            off) rm -f -- "$UPDATES_TAKEN" || refuse "the setting could not be taken away" ;;
            *) usage ;;
        esac
        apt-config dump 2>/dev/null | grep -E '^APT::Periodic::Unattended-Upgrade ' || true
        ;;
    memory-guard)
        # The memory of the host (since 79): write gives its own services their part and switches the guard, which ends
        # one process of the app farthest above its reservation when the whole machine stands still for memory; the
        # apps come on stdin, one "app<TAB><key><TAB>incus|docker|vm<TAB><handle><TAB><reserved bytes>" per line. Both
        # forms print whether the guard runs and what it did after the moment given.
        case "${1:-}" in
            write)
                [ $# -eq 3 ] && [[ "$2" =~ ^(on|off)$ ]] && [[ "$3" =~ ^[0-9]+(\.[0-9]+)?$ ]] || usage
                list="$(head -c 1048576)"
                while IFS= read -r line; do
                    [ -z "$line" ] || [[ "$line" =~ ^app$'\t'[A-Za-z0-9_-]+$'\t'(incus|docker|vm)$'\t'[A-Za-z0-9][A-Za-z0-9_.-]*$'\t'[0-9]+$ ]] \
                        || refuse "that is no list of apps; nothing was written"
                done <<< "$list"
                ! memory_guard_contained || exit 0
                memory_keep_host
                if [ "$2" = off ]; then
                    systemctl disable --now --quiet "$MEMORY_GUARD_UNIT.service" >/dev/null 2>&1 || true
                    ! systemctl is-active --quiet "$MEMORY_GUARD_UNIT.service" || refuse "the memory guard did not stop"
                    memory_guard_state "$3"
                    exit 0
                fi
                command -v perl >/dev/null 2>&1 || refuse "perl is missing, so the memory guard cannot run"
                docker_root=""
                if systemctl is-active --quiet docker; then
                    docker_root="$(timeout 10 docker info -f '{{.DockerRootDir}}' 2>/dev/null)" || docker_root=""
                fi
                [ -z "$docker_root" ] || list="docker-root"$'\t'"$docker_root"$'\n'"$list"
                mkdir -p -- "$MEMORY_GUARD_HOME"
                memory_guard_file "$MEMORY_GUARD_LIST" "$list" || true
                changed=""
                ! memory_guard_file "$MEMORY_GUARD_PROGRAM" "$(memory_guard_program)" || changed=yes
                if memory_guard_file "/etc/systemd/system/$MEMORY_GUARD_UNIT.service" "$(printf '%s\n' \
                    '# Written by hohenheim-helper memory-guard; do not edit.' \
                    '[Unit]' \
                    'Description=Hohenheim: ends one process when the whole server stands still for memory' \
                    'StartLimitIntervalSec=300' \
                    'StartLimitBurst=5' \
                    '[Service]' \
                    "ExecStart=/usr/bin/perl $MEMORY_GUARD_PROGRAM" \
                    'Restart=always' \
                    'RestartSec=5' \
                    'OOMScoreAdjust=-1000' \
                    'LimitMEMLOCK=infinity' \
                    'MemorySwapMax=0' \
                    'CPUSchedulingPolicy=rr' \
                    'CPUSchedulingPriority=10' \
                    '[Install]' \
                    'WantedBy=multi-user.target')"; then
                    changed=yes
                    systemctl daemon-reload || refuse "systemd did not read the memory guard's unit"
                fi
                systemctl enable --quiet "$MEMORY_GUARD_UNIT.service" >/dev/null 2>&1 \
                    || refuse "the memory guard could not be enabled"
                started="$changed"
                if ! systemctl is-active --quiet "$MEMORY_GUARD_UNIT.service"; then
                    # systemd leaves a guard that ended five times: this call is a new try.
                    systemctl reset-failed "$MEMORY_GUARD_UNIT.service" >/dev/null 2>&1 || true
                    started=yes
                fi
                if [ -n "$changed" ]; then
                    systemctl restart "$MEMORY_GUARD_UNIT.service" \
                        || refuse "the memory guard did not start: $(memory_guard_why)"
                    # Its own part, which it could not have before its unit was there.
                    memory_keep_host
                else
                    systemctl start "$MEMORY_GUARD_UNIT.service" \
                        || refuse "the memory guard did not start: $(memory_guard_why)"
                fi
                # A guard that cannot run (no pressure counted, its memory not lockable) ends within the second.
                [ -z "$started" ] || sleep 1
                systemctl is-active --quiet "$MEMORY_GUARD_UNIT.service" \
                    || refuse "the memory guard does not stay up: $(memory_guard_why)"
                memory_guard_state "$3"
                ;;
            state)
                [ $# -eq 2 ] && [[ "$2" =~ ^[0-9]+(\.[0-9]+)?$ ]] || usage
                ! memory_guard_contained || exit 0
                memory_guard_state "$2"
                ;;
            *) usage ;;
        esac
        ;;
    reset-reason)
        # Read only (since 82): why the processor of this machine last reset, as "kernel <value>" where its kernel says
        # it (6.16 and later, which then clears it), else "register <value>" as an AMD processor's chipset keeps it
        # (S5_RESET_STATUS at 0xFED803C0; arch/x86/kernel/cpu/amd.c), else "unknown".
        # AIDEV-NOTE: the register is only ever READ, through a mapping that cannot write. Some of its bits stay until
        # software clears them, so a value read here may hold the reason of an earlier reset (ResetReason says so).
        [ $# -eq 0 ] || usage
        said="$({ dmesg; journalctl -q -k -b --no-pager; } 2>/dev/null \
            | sed -n 's/.*x86\/amd: Previous system reset reason \[\(0x[0-9a-f]\{8\}\)\].*/\1/p' | sort -u | tail -n 1 || true)"
        if [ -n "$said" ]; then
            printf 'kernel %s\n' "$said"
            exit 0
        fi
        family="$(sed -n 's/^cpu family[[:space:]]*: \([0-9]*\)$/\1/p' /proc/cpuinfo | sort -u | tail -n 1)"
        if [ "$(uname -m)" = x86_64 ] && grep -q '^vendor_id[[:space:]]*: AuthenticAMD$' /proc/cpuinfo \
                && [ "${family:-0}" -ge 23 ] && ! grep -q '^flags.* hypervisor' /proc/cpuinfo \
                && ! systemd-detect-virt --quiet; then
            said="$(perl -e 'use strict; use Fcntl; sysopen(my $m, "/dev/mem", O_RDONLY) or exit 1;
                my $at = syscall(9, 0, 4096, 1, 1, fileno($m), 0xFED80000); exit 1 if $at == -1;
                printf "0x%08x", unpack("V", unpack("P4", pack("J", $at + 0x3C0)));' 2>/dev/null || true)"
            case "$said" in
                ''|0xffffffff) ;;
                *) printf 'register %s\n' "$said"; exit 0 ;;
            esac
        fi
        echo unknown
        ;;
    area-look)
        # Read only (since 81): the file system at the root of a storage area or a mounted pool, and which of the
        # volumes given are in it: an app's folder may be closed to the service, which then sees neither that a volume
        # is there nor that it is not. The last line is PrivilegedHelper.AREA_LOOK_LINES, the very text a controller
        # runs itself where no helper does (PrivilegedHelperDriftTest).
        [ $# -ge 1 ] || usage
        known_root "$1"
        for f in "${@:2}"; do below "$1" "$f" 2 2; done
        p="$1"; shift; ls -d "$p/." >/dev/null 2>&1 || true; while [ ! -e "$p" ] && [ "$p" != / ]; do p=$(dirname "$p"); done; t=$(findmnt -no FSTYPE --target "$p" || true); u=$(findmnt -no UUID --target "$p" || true); s=$(findmnt -no SOURCE --target "$p" || true); if [ -z "$u" ]; then case "$t:$s" in *:/dev/*) ;; zfs:*) u="$s" ;; *) u="$t" ;; esac; fi; echo "type=$t"; echo "source=$u"; echo "mount=$(findmnt -no TARGET --target "$p" || true)"; for f in "$@"; do if [ -e "$f" ]; then echo "seen=$f"; else d="${f%/*}"; while [ -n "$d" ] && [ ! -e "$d" ]; do d="${d%/*}"; done; [ -n "$d" ] || d=/; if [ -d "$d" ] && [ -x "$d" ]; then echo "gone=$f"; fi; fi; done; true
        ;;
    *)
        usage
        ;;
esac
HELPER
)"
# Each area root a single-quoted word: plain absolute paths, checked above, so no quote can be in one.
AREA_WORDS=""
for area_dir in ${AREA_DIRS[@]+"${AREA_DIRS[@]}"}; do
    AREA_WORDS="$AREA_WORDS '$area_dir'"
done
HELPER_BODY="${HELPER_BODY//@VOLUME_ROOT@/$VOLUME_ROOT_DIR}"
HELPER_BODY="${HELPER_BODY//@AREA_ROOTS@/${AREA_WORDS# }}
"
# The disks a pool may erase and the journals' volume group, each a single-quoted word, checked above.
POOL_DRIVE_WORDS=""
for pool_serial in ${POOL_DRIVE_SERIALS[@]+"${POOL_DRIVE_SERIALS[@]}"}; do
    POOL_DRIVE_WORDS="$POOL_DRIVE_WORDS '$pool_serial'"
done
POOL_CONTROLLER_WORDS=""
for pool_controller in ${POOL_CONTROLLER_ADDRS[@]+"${POOL_CONTROLLER_ADDRS[@]}"}; do
    POOL_CONTROLLER_WORDS="$POOL_CONTROLLER_WORDS '$pool_controller'"
done
HELPER_BODY="${HELPER_BODY//@POOL_DRIVES@/${POOL_DRIVE_WORDS# }}"
HELPER_BODY="${HELPER_BODY//@POOL_CONTROLLERS@/${POOL_CONTROLLER_WORDS# }}"
HELPER_BODY="${HELPER_BODY//@POOL_FAST@/$POOL_FAST_VG}"
# The installer's table of programs, for the helper's programs-install arm.
HELPER_BODY="${HELPER_BODY//@PROGRAM_PACKAGES@/$PROGRAM_PACKAGES}"

if [ "$HELPER_ONLY" = "yes" ] || [ "$NEED_VOLUMES" = "yes" ] || [ "$NEED_NFT" = "yes" ]; then
    # Grant first, helper second: the controller switches to the helper the moment the
    # file is executable, so the narrow grant must already be live by then.
    write_sudoers hohenheim-helper "$SERVICE_USER ALL=(root) NOPASSWD: $HELPER_PATH
"
    if [ -d "$HELPER_DIR" ]; then
        skip "$HELPER_DIR exists"
    else
        run install -d -o root -g root -m 0755 "$HELPER_DIR"
    fi
    if [ -f "$HELPER_PATH" ] && [ "$(cat "$HELPER_PATH" 2>/dev/null)" = "$(printf '%s' "$HELPER_BODY")" ]; then
        skip "$HELPER_PATH up to date"
    else
        write_file "$HELPER_PATH" 0755 root:root "$HELPER_BODY"
    fi
else
    skip "no privileged helper needed for these roles"
fi

# The pre-helper grants (btrfs, chown, chmod, mkdir, rm with ANY argument; nft with ANY
# argument, whose -f <file> read any file as root) were root for anyone who could run a
# command as the service user. They are removed on every run, after the helper above is in
# place, so the controller's switch to the helper's verbs never meets a missing grant.
for old_grant in hohenheim-volumes hohenheim-nft; do
    if [ -f "/etc/sudoers.d/$old_grant" ]; then
        info "removing the unrestricted pre-helper grant /etc/sudoers.d/$old_grant"
        run rm -f "/etc/sudoers.d/$old_grant"
    else
        skip "no pre-helper $old_grant grant present"
    fi
done

if [ "$HELPER_ONLY" = "yes" ]; then
    step "Done"
    info "the privileged helper and its sudoers grant are level with this installer; nothing else was touched"
    exit 0
fi

# --- 8. volume root ---------------------------------------------------------

step "Volume root"
# VOLUME_IMAGE is set in the preflight, which keeps it out of the found directories' foreign content.
VOLUME_MOUNT="$VOLUME_ROOT_DIR"
if [ -z "$VOLUME_ROOT_GB" ] && [ "$VOLUME_ROOT_GIVEN" = "no" ]; then
    skip "neither --volume-root nor --volume-root-size given: apps get no folders until a btrfs or ZFS filesystem is mounted at $VOLUME_MOUNT"
else
    if [ "$BTRFS_MISSING" = "no" ]; then
        skip "$(step_packages btrfs) present or not needed"
    else
        run apt-get install -y -qq $(step_packages btrfs)
    fi
    if [ -z "$VOLUME_ROOT_GB" ]; then
        info "volume root: $VOLUME_MOUNT, a mounted $(fs_type "$VOLUME_MOUNT") filesystem"
    else
        info "the volume root is a ${VOLUME_ROOT_GB} GB btrfs LOOP FILE, $VOLUME_IMAGE, on this host's own disk: for trying Hohenheim out. For production, mount a btrfs partition or disk at $VOLUME_MOUNT and run this with --volume-root $VOLUME_MOUNT and no --volume-root-size."
        if [ -f "$VOLUME_IMAGE" ]; then
            skip "$VOLUME_IMAGE exists"
        else
            run truncate -s "${VOLUME_ROOT_GB}G" "$VOLUME_IMAGE"
            run mkfs.btrfs -q "$VOLUME_IMAGE"
        fi
        # The image holds every tenant volume; a 0644 image lets any local user read all of
        # them past the 0750 on the mounted subvolumes.
        run chmod 0600 "$VOLUME_IMAGE"
        if [ -d "$VOLUME_MOUNT" ]; then
            skip "$VOLUME_MOUNT exists"
        else
            run install -d -o root -g root -m 0755 "$VOLUME_MOUNT"
        fi
        if grep -qF "$VOLUME_IMAGE $VOLUME_MOUNT" /etc/fstab 2>/dev/null; then
            skip "fstab entry present"
        else
            run bash -c "printf '%s %s btrfs loop,defaults,nofail 0 0\n' '$VOLUME_IMAGE' '$VOLUME_MOUNT' >> /etc/fstab"
        fi
        if mountpoint -q "$VOLUME_MOUNT" 2>/dev/null; then
            skip "$VOLUME_MOUNT already mounted"
        else
            run mount "$VOLUME_MOUNT"
        fi
        # The file's page cache would be charged to the app that writes, and the kernel stops apps for it: the helper
        # puts the loop device on direct I/O and says what it is now. Hohenheim asks the same after every restart.
        VOLUME_LOOP_SAYS="$(run "$HELPER_PATH" loop-direct 2>&1)" \
            || info "the helper could not say whether $VOLUME_IMAGE is read and written directly"
        printf '%s\n' "$VOLUME_LOOP_SAYS"
    fi
    # A btrfs volume root counts what each folder holds only with its quota accounting on, and a fresh one has it
    # off: a size limit could not be judged against a folder's use (R12 B2). This is the one place a volume root is
    # prepared, so it is switched on here; enabling it again is a no-op. Hohenheim's host check says when it is off.
    if [ -n "$VOLUME_ROOT_GB" ] || [ "$(fs_type "$VOLUME_MOUNT")" = btrfs ]; then
        run btrfs quota enable "$VOLUME_MOUNT"
        # Said in the install log too, which showed nothing of it (R13 N2).
        info "btrfs quota accounting is on at $VOLUME_MOUNT: each app folder's use is counted, so its size limit can be judged"
    fi
    # ROOT-owned, 0755: every volume directory below it is created and handed out by the
    # privileged helper, and a root owned by the service user would let that user rename
    # an entry away between the helper's check and its act. Nothing writes here as the
    # service user; docker and incus only need to traverse it.
    if [ "$DRY_RUN" = "no" ] && [ "$(stat -c '%U:%G %a' "$VOLUME_MOUNT" 2>/dev/null)" = "root:root 755" ]; then
        skip "$VOLUME_MOUNT is root-owned 0755"
    else
        run chown root:root "$VOLUME_MOUNT"
        run chmod 0755 "$VOLUME_MOUNT"
    fi
fi

# --- 8b. btrfs compression --------------------------------------------------

# AIDEV-NOTE: compression is a setting of a whole btrfs FILESYSTEM, not of one mount: the kernel keeps it per
# filesystem and, at boot, takes it from the filesystem's FIRST mount only (a later subvolume line's compress= is
# ignored: Debian 13, kernel 6.12, 2026-12-07). So every fstab line mounting the filesystem gets the same compress=,
# found by the filesystem's UUID, and the remount of one of its mounts changes all of them at once. On a line only
# compress= changes (a compress-force= or a bare compress gives way to it). Compression applies to what is written
# from now on; nothing here rewrites what is there (never a btrfs filesystem defragment).

# The UUID of the filesystem an fstab source names (UUID=, LABEL=, PARTUUID=, a device or a loop file), empty when it
# cannot be read.
fstab_source_uuid() {
    case "$1" in
        UUID=*) printf '%s' "${1#UUID=}" ;;
        *=*) blkid -o value -s UUID -t "$1" 2>/dev/null | head -n 1 || true ;;
        *) blkid -o value -s UUID "$1" 2>/dev/null || true ;;
    esac
}

# Sets FSTAB_NEW to /etc/fstab with compress=$2 on every btrfs line of the filesystem whose UUID is $1, FSTAB_LINES to
# how many lines mount it and FSTAB_SAID to each line it changes, as "<mount point>: <options before> -> <after>".
fstab_compressed() {
    local uuid="$1" value="$2" line lead source middle gap was rest target kept option parts re
    re='^([[:space:]]*)([^#[:space:]][^[:space:]]*)([[:space:]]+[^[:space:]]+[[:space:]]+btrfs)(([[:space:]]+)([^[:space:]]+))?(.*)$'
    FSTAB_NEW=""
    FSTAB_LINES=0
    FSTAB_SAID=()
    while IFS= read -r line || [ -n "$line" ]; do
        if [[ "$line" =~ $re ]]; then
            lead="${BASH_REMATCH[1]}"; source="${BASH_REMATCH[2]}"; middle="${BASH_REMATCH[3]}"
            gap="${BASH_REMATCH[5]:- }"; was="${BASH_REMATCH[6]}"; rest="${BASH_REMATCH[7]}"
            if [ "$(fstab_source_uuid "$source")" = "$uuid" ]; then
                FSTAB_LINES=$((FSTAB_LINES + 1))
                kept=""
                IFS=',' read -r -a parts <<< "$was"
                for option in ${parts[@]+"${parts[@]}"}; do
                    case "$option" in
                        compress|compress=*|compress-force|compress-force=*) ;;
                        *) kept="${kept:+$kept,}$option" ;;
                    esac
                done
                kept="${kept:+$kept,}compress=$value"
                if [ "$kept" != "$was" ]; then
                    read -r target _ <<< "$middle"
                    FSTAB_SAID+=("$target: ${was:-no options} -> $kept")
                    line="$lead$source$middle$gap$kept$rest"
                fi
            fi
        fi
        FSTAB_NEW="$FSTAB_NEW$line"$'\n'
    done < /etc/fstab
}

step "btrfs compression"
COMPRESS_PROBLEMS=()
if [ -z "$BTRFS_COMPRESS" ]; then
    skip "no --btrfs-compress given: every btrfs filesystem keeps the compression it is mounted with"
else
    # Every place this install keeps Hohenheim's data: the volume root, each area, each Incus pool on a path.
    compress_places=()
    if [ -n "$VOLUME_ROOT_GB" ] || [ "$VOLUME_ROOT_GIVEN" = "yes" ]; then
        compress_places+=("$VOLUME_MOUNT")
    fi
    compress_places+=(${AREA_DIRS[@]+"${AREA_DIRS[@]}"})
    for pool_place in ${INCUS_POOL_PLACES[@]+"${INCUS_POOL_PLACES[@]}"}; do
        case "$pool_place" in
            /*) compress_places+=("$pool_place") ;;
        esac
    done
    [ "${#compress_places[@]}" -gt 0 ] \
        || skip "no volume root, --area or --incus-pool on a path given: no btrfs filesystem of Hohenheim's to compress"
    # Each filesystem once, by its UUID, with the places it holds and one of its mount points.
    compress_uuids=()
    declare -A compress_holds=() compress_mount=()
    for place in ${compress_places[@]+"${compress_places[@]}"}; do
        if [ "$DRY_RUN" = "yes" ] && [ -n "$VOLUME_ROOT_GB" ] && [ "$place" = "$VOLUME_MOUNT" ] \
                && ! mountpoint -q "$place" 2>/dev/null; then
            printf '   PLAN: compress=%s on the fstab line of %s, then mount -o remount,compress=%s %s\n' \
                "$BTRFS_COMPRESS" "$VOLUME_IMAGE" "$BTRFS_COMPRESS" "$place"
            continue
        fi
        on="$(existing_ancestor "$place")"
        place_type="$(fs_type "$on")"
        if [ "$place_type" != btrfs ]; then
            skip "$place is on ${place_type:-no readable} filesystem, not btrfs: --btrfs-compress leaves it as it is"
            continue
        fi
        place_uuid="$(findmnt -n -o UUID --target "$on" 2>/dev/null | head -n 1 || true)"
        place_uuid="${place_uuid//[[:space:]]/}"
        if [ -z "$place_uuid" ]; then
            place_uuid="$(btrfs filesystem show "$on" 2>/dev/null | sed -n 's/.*uuid: *\([0-9a-f-]*\).*/\1/p' \
                | head -n 1 || true)"
        fi
        if [ -z "$place_uuid" ]; then
            COMPRESS_PROBLEMS+=("the btrfs filesystem of $place names no UUID (findmnt -o UUID, btrfs filesystem show), so its fstab lines cannot be found; its compression was left as it is")
            continue
        fi
        if [ -z "${compress_mount[$place_uuid]+set}" ]; then
            compress_uuids+=("$place_uuid")
            compress_mount[$place_uuid]="$(findmnt -n -o TARGET --target "$on" | head -n 1)"
            compress_holds[$place_uuid]="$place"
        else
            compress_holds[$place_uuid]="${compress_holds[$place_uuid]}, $place"
        fi
    done
    for compress_uuid in ${compress_uuids[@]+"${compress_uuids[@]}"}; do
        compress_target="${compress_mount[$compress_uuid]}"
        info "btrfs filesystem $compress_uuid (holds ${compress_holds[$compress_uuid]}): compress=$BTRFS_COMPRESS"
        fstab_compressed "$compress_uuid" "$BTRFS_COMPRESS"
        if [ "$FSTAB_LINES" -eq 0 ]; then
            COMPRESS_PROBLEMS+=("no /etc/fstab line mounts btrfs filesystem $compress_uuid (mounted at $compress_target), so it would mount without compression at the next boot; add compress=$BTRFS_COMPRESS to whatever mounts it")
        elif [ "${#FSTAB_SAID[@]}" -eq 0 ]; then
            skip "its $FSTAB_LINES /etc/fstab line(s) carry compress=$BTRFS_COMPRESS already"
        else
            for said in "${FSTAB_SAID[@]}"; do
                info "/etc/fstab, the line mounting $said"
            done
            write_file /etc/fstab "$(stat -c %a /etc/fstab)" "$(stat -c %u:%g /etc/fstab)" "$FSTAB_NEW"
            # systemd builds its mount units from fstab: they follow the new lines at once, not at the next boot.
            run systemctl daemon-reload
        fi
        compress_options=",$(findmnt -n -o OPTIONS --mountpoint "$compress_target" | head -n 1),"
        if [[ "$compress_options" == *",compress=$BTRFS_COMPRESS,"* ]]; then
            skip "$compress_target is mounted with compress=$BTRFS_COMPRESS already"
            continue
        fi
        run mount -o "remount,compress=$BTRFS_COMPRESS" "$compress_target"
        if [ "$DRY_RUN" = "no" ]; then
            compress_options=",$(findmnt -n -o OPTIONS --mountpoint "$compress_target" | head -n 1),"
            if [[ "$compress_options" != *",compress=$BTRFS_COMPRESS,"* ]]; then
                COMPRESS_PROBLEMS+=("$compress_target was remounted, yet /proc/mounts names no compress=$BTRFS_COMPRESS for it (options: ${compress_options//,/ })")
                continue
            fi
        fi
        info "remounted $compress_target with compress=$BTRFS_COMPRESS: every mount of this filesystem compresses what is written from now on; what it holds already stays as written (nothing is rewritten, no defragment)"
    done
    for problem in ${COMPRESS_PROBLEMS[@]+"${COMPRESS_PROBLEMS[@]}"}; do
        printf 'ERROR: btrfs compression: %s\n' "$problem" >&2
    done
fi

# --- 9. settings files ------------------------------------------------------

step "Settings files"

info "panel listener: $PANEL_BIND:$PANEL_PORT (--panel-bind to change)"
if [ "$PANEL_BIND" != "127.0.0.1" ] && [ "$PANEL_BIND" != "::1" ] && [ "$PANEL_BIND" != "localhost" ]; then
    info "WARNING: the admin login page will answer on a public port"
fi
info "an existing settings file is never rewritten; edit it by hand to change a seeded value"

# Creates a settings file once; an existing file is never rewritten, because the
# panel's settings editor persists into these same files.
seed_settings() {
    local path="$1" mode="$2" content="$3"
    if [ -f "$path" ]; then
        skip "$(basename "$path") exists (left untouched)"
        return 0
    fi
    write_file "$path" "$mode" "$SERVICE_USER:$SERVICE_USER" "$content"
}

# A placeholder address does not merely look untidy: Let's Encrypt REFUSES an
# account contact whose domain has no valid public suffix ("contact email has
# invalid domain"), so every certificate request on the host fails, months after
# the install, with an error that names the contact rather than the install.
# Measured 2026-08-30 on kuifje, installed with hostmaster@panel.invalid: the
# first certificate request failed and the box had no HTTPS listener at all.
# Refuse here instead, where the operator can still supply a real address.
case "$ADMIN_EMAIL" in
    "") : ;;
    *@*.invalid|*@*.local|*@*.localhost|*@*.test|*@*.example|*@example.com|*@example.org|*@example.net)
        fail "--admin-email $ADMIN_EMAIL is a reserved/placeholder domain; Let's Encrypt refuses it as an account contact. Give a real address, or omit the flag to register with no contact." ;;
    *@*.*) : ;;
    *) fail "--admin-email $ADMIN_EMAIL is not an email address" ;;
esac

LE_ENABLED="false"
[ -n "$ADMIN_EMAIL" ] && [ "$role_proxy" = "true" ] && LE_ENABLED="true"

# Where the control-plane database is named. A FRESH install (no settings file exists
# yet) names it the framework's way: zenit's database.url in local.dry. An existing
# host is never re-pointed: its (retired) hohenheim.dry carries the database.path the
# server moves to database.url itself on its first boot (a relative path resolved against
# the settings root), and a database.url seeded beside it would make that boot refuse
# both, or win over a path the operator may have changed. So a host that still has
# hohenheim.dry gets no database.url, even when local.dry is new.
if [ ! -f "$SETTINGS_DIR/hohenheim.dry" ] && [ ! -f "$SETTINGS_DIR/local.dry" ]; then
    info "fresh install: the control-plane database is database.url = jdbc:sqlite:$PREFIX/hohenheim.db in local.dry"
    LOCAL_DATABASE_BLOCK="
    \"database\": {
        \"url\": \"jdbc:sqlite:$PREFIX/hohenheim.db\"
    },"
else
    info "existing install: the database keeps the location its settings already name"
    LOCAL_DATABASE_BLOCK=""
fi

# Hohenheim's own group rides the framework's local.dry. A host that still has the
# retired settings/hohenheim.dry gets no block: the server moves that file's keys under
# hohenheim.* in local.dry on its first boot (keeping a backup), and they win there.
if [ -f "$SETTINGS_DIR/hohenheim.dry" ]; then
    skip "hohenheim.dry exists: the server moves its keys into local.dry on first boot"
    LOCAL_HOHENHEIM_BLOCK=""
else
    LOCAL_HOHENHEIM_BLOCK=",
    \"hohenheim\": {
        \"roles\": {
            \"proxy\": $role_proxy,
            \"dns\": $role_dns,
            \"firewall\": $role_firewall,
            \"stacks\": $role_stacks,
            \"databases\": $role_databases,
            \"instances\": $role_instances
        },
        \"proxy\": {
            \"http_port\": 80,
            \"https_port\": 443,
            \"force_https\": false
        },
        \"ssl\": {
            \"letsencrypt_enabled\": $LE_ENABLED,
            \"letsencrypt_email\": \"$ADMIN_EMAIL\",
            \"letsencrypt_staging\": false
        },
        \"dns\": {
            \"enabled\": $role_dns,
            \"bind_address\": \"0.0.0.0\",
            \"port\": 53,
            \"rate_limit_per_second\": 20
        },
        \"storage\": {
            \"data_path\": \"$PREFIX/data\"
        },
        \"database\": {
            \"backup_path\": \"$PREFIX/data/backups\",
            \"backup_retention\": 7
        },
        \"logging\": {
            \"access_to_file\": true,
            \"access_path\": \"/var/log/hohenheim/access.log\"
        },
        \"security\": {
            \"bans_enabled\": $role_firewall,
            \"nftables_enabled\": $role_firewall,
            \"nftables_ports\": \"80,443\",
            \"nftables_ssh_ports\": \"22\",
            \"ssh_watch_enabled\": $role_firewall
        },
        \"sftp\": {
            \"enabled\": $([ "$SFTP_ON" = yes ] && printf true || printf false)
        }
    }"
fi
# --sftp is SFTP's initial value only: from then on an administrator switches it on this server's page in Hohenheim
# (or server_set serves_sftp), at once. An existing local.dry is never rewritten.
if [ "$SFTP_ON" = "yes" ] && [ -f "$SETTINGS_DIR/local.dry" ]; then
    info "--sftp: local.dry exists and is never rewritten; switch SFTP on on this server's page in Hohenheim"
elif [ "$SFTP_ON" = "yes" ] && [ -n "$LOCAL_HOHENHEIM_BLOCK" ]; then
    info "SFTP for app files: on (hohenheim.sftp.enabled in local.dry)"
    SFTP_SEEDED="yes"
fi

seed_settings "$SETTINGS_DIR/local.dry" 0600 "{
    \"environment\": \"live\",$LOCAL_DATABASE_BLOCK
    \"network\": {
        \"port\": $PANEL_PORT,
        \"bind_address\": \"$PANEL_BIND\",
        \"main_url\": \"$MAIN_URL\",
        \"trusted_proxies\": \"loopback\"
    },
    \"debugging\": {
        \"expose_error_details\": false
    }$LOCAL_HOHENHEIM_BLOCK
}
"

# --- 10. port 53 ------------------------------------------------------------

step "Port 53"
if [ "$role_dns" != "true" ]; then
    skip "dns role not requested"
else
    RESOLVED_DROPIN="/etc/systemd/resolved.conf.d/hohenheim.conf"
    if systemctl is-active --quiet systemd-resolved 2>/dev/null; then
        if [ -f "$RESOLVED_DROPIN" ]; then
            skip "resolved stub listener already disabled"
        else
            info "switching off systemd-resolved's stub listener (it owns 127.0.0.53:53)"
            run install -d -m 0755 /etc/systemd/resolved.conf.d
            write_file "$RESOLVED_DROPIN" 0644 root:root "[Resolve]
DNSStubListener=no
"
            # The uplink file carries the real upstream servers; the stub file
            # would point at the listener that is being switched off.
            run ln -sf /run/systemd/resolve/resolv.conf /etc/resolv.conf
            run systemctl restart systemd-resolved
        fi
    else
        skip "systemd-resolved is not running"
    fi
    if [ "$DRY_RUN" = "no" ] && command -v ss >/dev/null 2>&1; then
        # Our own already-running listener is not a squatter; anything else is.
        own_pid="$(systemctl show -p MainPID --value "$SERVICE_NAME" 2>/dev/null || printf '0')"
        squatter="$(ss -lnup 'sport = :53' 2>/dev/null | tail -n +2 || true)"
        if [ "${own_pid:-0}" != "0" ]; then
            squatter="$(printf '%s' "$squatter" | grep -v "pid=$own_pid," || true)"
        fi
        if [ -n "$squatter" ]; then
            info "WARNING: something still listens on udp/53:"
            printf '   %s\n' "$squatter"
            info "the DNS listener will fail to bind until that process is stopped"
        else
            info "udp/53 is free"
        fi
    fi
fi

# --- 11. kernel limits ------------------------------------------------------

step "Swap"
SWAP_FILE="/swapfile"
if [ -z "$SWAP_SIZE" ]; then
    skip "--swap not given"
elif [ "$(awk 'NR>1 {print $3; exit}' /proc/swaps 2>/dev/null || true)" != "" ]; then
    skip "swap is already active"
elif [ -f "$SWAP_FILE" ]; then
    skip "$SWAP_FILE exists"
else
    info "creating a $SWAP_SIZE swapfile at $SWAP_FILE"
    run fallocate -l "$SWAP_SIZE" "$SWAP_FILE"
    run chmod 0600 "$SWAP_FILE"
    run mkswap -q "$SWAP_FILE"
    run swapon "$SWAP_FILE"
    if grep -qF "$SWAP_FILE none swap" /etc/fstab 2>/dev/null; then
        skip "fstab swap entry present"
    else
        run bash -c "printf '%s none swap sw 0 0\n' '$SWAP_FILE' >> /etc/fstab"
    fi
fi

step "Kernel limits"
SYSCTL_FILE="/etc/sysctl.d/99-hohenheim.conf"
# The 2026-08-04 starfleet incident: a low fs.file-max killed the HTTPS listener.
SYSCTL_BODY="fs.file-max = 200000
"
if [ -n "$SWAP_SIZE" ]; then
    # A server heap should page out reluctantly; swap is a safety net, not a tier.
    SYSCTL_BODY="${SYSCTL_BODY}vm.swappiness = 10
"
fi
if [ -f "$SYSCTL_FILE" ] && [ "$(cat "$SYSCTL_FILE" 2>/dev/null)" = "$(printf '%s' "$SYSCTL_BODY")" ]; then
    skip "$SYSCTL_FILE up to date"
else
    write_file "$SYSCTL_FILE" 0644 root:root "$SYSCTL_BODY"
    run sysctl -q -p "$SYSCTL_FILE"
fi

# --- 12. the jar ------------------------------------------------------------

step "Application jar"
if [ -f "$JAR_TARGET" ] \
    && [ "$(sha256sum "$JAR_PATH" | cut -d' ' -f1)" = "$(sha256sum "$JAR_TARGET" | cut -d' ' -f1)" ]; then
    skip "$JAR_TARGET is already this build"
else
    run install -o "$SERVICE_USER" -g "$SERVICE_USER" -m 0644 "$JAR_PATH" "$JAR_TARGET"
    # Made for the jar before it; see the unit's class-data archive below.
    run rm -f "$CDS_ARCHIVE"
    CHANGED_JAR="yes"
fi

# --- 13. systemd unit -------------------------------------------------------

step "systemd unit"
MEM_TOTAL_MB=1024
if [ -r /proc/meminfo ]; then
    MEM_TOTAL_MB=$(( $(awk '/^MemTotal:/ {print $2}' /proc/meminfo) / 1024 ))
fi
# Heap rule: 40% of MemTotal, rounded down to a 64 MB step, clamped to 512..2048.
# On starfleet's 1971 MB that is exactly the 768 MB the runbook pins by hand.
HEAP_MB=$(( MEM_TOTAL_MB * 40 / 100 ))
HEAP_MB=$(( HEAP_MB / 64 * 64 ))
[ "$HEAP_MB" -lt 512 ] && HEAP_MB=512
[ "$HEAP_MB" -gt 2048 ] && HEAP_MB=2048
info "MemTotal ${MEM_TOTAL_MB}MB -> -Xmx${HEAP_MB}m"
# The options of every JVM this installer starts as the service: the unit's Environment below and each offline
# command (migrations, the local checks, the next steps' commands), one rule for all.
# AIDEV-NOTE: an offline java without them runs on the JVM default heap, a quarter of RAM; on a 1 GB Debian 13 host
# (2026-12-07) that ran out of memory in the migration's ClassGraph boot scan and the install ended exit 1.
JVM_OPTIONS="-Xms128m -Xmx${HEAP_MB}m -XX:MaxMetaspaceSize=256m -XX:+UseSerialGC --sun-misc-unsafe-memory-access=allow -Djava.io.tmpdir=$PREFIX/tmp"
OFFLINE_JAVA="cd '$PREFIX' && sudo -u '$SERVICE_USER' env JAVA_TOOL_OPTIONS='$JVM_OPTIONS' '$JAVA_BIN' -jar '$JAR_TARGET'"
info "class-data archive $CDS_ARCHIVE (written at stop, mapped at boot)"

DOCKER_AFTER=""
DOCKER_GROUP=""
if [ "$WITH_DOCKER" = "yes" ]; then
    DOCKER_AFTER=" docker.service"
    DOCKER_GROUP="SupplementaryGroups=docker
"
fi
# Declared on the unit as well as through usermod: systemd resolves supplementary
# groups itself, so the sshd-journal read survives a service user re-creation.
JOURNAL_GROUP=""
if [ "$role_firewall" = "true" ]; then
    JOURNAL_GROUP="SupplementaryGroups=systemd-journal
"
fi
# The Incus socket's group, the same way: the daemon's socket is incus-admin's to open.
INCUS_AFTER=""
INCUS_GROUP=""
if [ "${#INCUS_POOL_NAMES[@]}" -gt 0 ]; then
    INCUS_AFTER=" incus.service"
    INCUS_GROUP="SupplementaryGroups=incus-admin
"
fi

# --sun-misc-unsafe-memory-access=allow: undertow frees its pooled direct buffers
# through sun.misc.Unsafe::invokeCleaner (DirectByteBufferDeallocator, every release
# through 2.4.x), and JDK 24+ prints a four-line warning the first time that runs --
# on a box with traffic, seconds after boot. Every other Unsafe caller was removed at
# the library (classgraph, jboss-threads); this one has no library fix, so the JVM's
# own switch is the honest answer, and it stays here rather than on the command line
# so an offline command run by hand is quiet too.
#
# The class-data archive is the opposite case, so it rides ExecStart: the JVM writes it
# when the service stops and maps it on the next boot, skipping the parse and
# verification of every class the boot loads (median of 3 boots on one pinned core
# under these limits: 8.81 s -> 6.85 s to a healthy /api/health). A changed jar or JDK makes it stale, and the JVM
# writes a new one only where none lies: with the stale one in place every boot refused it and started slower than
# with none, for weeks (hht2, 2026-12-24: 22.5 s stale, 18.9 s none, 12.9 s fresh). So whatever replaces the jar drops
# the archive with it (here, and tools/deploy-host.sh at its swap and its rollback), and the next stop writes the new
# jar's. An offline command must not share it: its class path differs, and it
# would rewrite it.
UNIT_BODY="[Unit]
Description=Hohenheim controller
After=network-online.target$DOCKER_AFTER$INCUS_AFTER
Wants=network-online.target

[Service]
Type=simple
User=$SERVICE_USER
Group=$SERVICE_USER
${DOCKER_GROUP}${JOURNAL_GROUP}${INCUS_GROUP}WorkingDirectory=$PREFIX
ExecStart=$JAVA_BIN -XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=$CDS_ARCHIVE -jar $JAR_TARGET
Restart=always
RestartSec=5
SuccessExitStatus=143
TimeoutStopSec=60
Environment=\"JAVA_TOOL_OPTIONS=$JVM_OPTIONS\"
AmbientCapabilities=CAP_NET_BIND_SERVICE
LimitNOFILE=60000
NoNewPrivileges=false
ProtectSystem=full
PrivateTmp=true
KillMode=control-group
UMask=0027
StandardOutput=journal
StandardError=journal
SyslogIdentifier=hohenheim

[Install]
WantedBy=multi-user.target
"
if [ -f "$UNIT_PATH" ] && [ "$(cat "$UNIT_PATH" 2>/dev/null)" = "$(printf '%s' "$UNIT_BODY")" ]; then
    skip "$UNIT_PATH up to date"
else
    write_file "$UNIT_PATH" 0644 root:root "$UNIT_BODY"
    run systemctl daemon-reload
    CHANGED_UNIT="yes"
fi
( write_mount_wait ) || info "the service starts without waiting for the mount of $VOLUME_ROOT_DIR; an app still waits for its data"

write_offline_command

# --- 14. migrations ---------------------------------------------------------

step "Database migrations"
DB_PATH="$PREFIX/hohenheim.db"
MIGRATED="no"
if [ ! -f "$DB_PATH" ] || [ "$CHANGED_JAR" = "yes" ] || [ "$DRY_RUN" = "yes" ]; then
    # Never migrate under a running service: stop it first, the deploy runbook's rule.
    if systemctl is-active --quiet "$SERVICE_NAME" 2>/dev/null; then
        info "stopping $SERVICE_NAME for the migration"
        run systemctl stop "$SERVICE_NAME"
    fi
    run bash -c "$OFFLINE_JAVA --run-migrations"
    MIGRATED="yes"
else
    skip "database exists and the jar did not change"
fi
# The migration above runs under THIS shell's umask, not the unit's UMask=0027, so a
# first install leaves a 0664 database (certificate keys, TSIG secrets, sessions) that
# every local user can read; SQLite copies the main file's mode onto -wal and -shm.
for db_file in "$DB_PATH" "$DB_PATH-wal" "$DB_PATH-shm"; do
    if [ -f "$db_file" ]; then
        run chmod 0640 "$db_file"
    fi
done

# --- 14b. the local host's admission ------------------------------------------

# The host page's Check and admit, run offline on this machine's own host while the
# service is still stopped: every check, then admission when the required ones pass.
# A refusal names the failed checks and the install goes on; the host then waits.
step "Local host admission"
LOCAL_HOST="not-checked"
if [ "$WITH_DOCKER" != "yes" ]; then
    skip "no role runs apps here, so the local host is not checked"
elif [ "$MIGRATED" != "yes" ]; then
    skip "database existed and the jar did not change: the local host keeps its admission"
elif [ "$DRY_RUN" = "yes" ]; then
    run bash -c "$OFFLINE_JAVA --check-local-host"
    LOCAL_HOST="planned"
elif run bash -c "$OFFLINE_JAVA --check-local-host"; then
    LOCAL_HOST="admitted"
else
    LOCAL_HOST="refused"
    info "the local host is not admitted; the line above says why (a failed check names itself)"
fi
case "$LOCAL_HOST" in
    admitted) LOCAL_HOST_NEXT="   3. The local host passed its checks and is admitted (--check-local-host above). Its
      posture is \"Trusted only\": it takes your own apps and refuses other people's. To
      host other accounts' or projects' apps too: server_set posture=shared_container, then
      acknowledge that posture on the host page." ;;
    planned) LOCAL_HOST_NEXT="   3. --check-local-host runs every check on the local host after migrating and admits
      it when the required ones pass; \"Trusted only\" then takes your own apps and refuses
      other people's. A refusal names each check that failed." ;;
    refused) LOCAL_HOST_NEXT="   3. The local host is NOT admitted (why is named above). Fix it, then
      Hosts > local > Check and admit (tool: server_admission_set state=admitted).
      Once admitted, \"Trusted only\" takes your own apps and refuses other people's." ;;
    *) LOCAL_HOST_NEXT="   3. The local host was not checked by this run. Hosts > local shows whether it takes
      apps; Check and admit there (tool: server_admission_set state=admitted) admits it." ;;
esac

# --- 14c. the local Incus daemon ---------------------------------------------
# The Incus checks a server row runs, run offline against this machine's daemon over its unix socket AS THE SERVICE
# USER: proof that the socket, the group and the daemon's pool, bridge and kernel answer before anyone enrols the
# row. A refusal names the failed checks and the install goes on. It stores nothing: no row exists yet.
# AIDEV-NOTE: a re-run that changed nothing about Incus or the jar skips it, as the local host admission does: the
# check is a second JVM beside the running service, which a 1 GB machine cannot hold (seen on Daystrom 2026-12-04).
# A bridge this run made or kept is the Incus server's lan_parent: the check admits it as Hohenheim will, and the row
# the next steps add names it.
LOCAL_INCUS_LAN=""
INCUS_LAN_FIELD=""
INCUS_LAN_TOOL=""
if [ "$LAN_BRIDGE_STATE" != "none" ]; then
    LOCAL_INCUS_LAN=" --lan-parent $LAN_BRIDGE_NAME"
    INCUS_LAN_FIELD=", Local network interface $LAN_BRIDGE_NAME"
    INCUS_LAN_TOOL=" lan_parent=$LAN_BRIDGE_NAME"
fi
step "Local Incus check"
LOCAL_INCUS="not-checked"
if [ "${#INCUS_POOL_NAMES[@]}" -eq 0 ]; then
    skip "no --incus-pool given"
elif [ "$INCUS_CHANGED" != "yes" ] && [ "$MIGRATED" != "yes" ] && [ "$LAN_BRIDGE_CHANGED" != "yes" ]; then
    skip "nothing about Incus or the jar changed: the check of the run that set it up stands"
    LOCAL_INCUS="kept"
elif [ "$DRY_RUN" = "yes" ]; then
    run bash -c "$OFFLINE_JAVA --check-local-incus$LOCAL_INCUS_LAN"
    LOCAL_INCUS="planned"
elif run bash -c "$OFFLINE_JAVA --check-local-incus$LOCAL_INCUS_LAN"; then
    LOCAL_INCUS="passed"
else
    LOCAL_INCUS="refused"
    info "this machine's Incus did not pass every check; the lines above name which"
fi
INCUS_NEXT=""
if [ "${#INCUS_POOL_NAMES[@]}" -gt 0 ]; then
    case "$LOCAL_INCUS" in
        passed) INCUS_VERDICT="It passed every check it was given (--check-local-incus above); its kernel checks run when that server is checked and admitted." ;;
        planned) INCUS_VERDICT="--check-local-incus runs its checks after this run's Incus steps." ;;
        kept) INCUS_VERDICT="This run changed nothing there, and the incus client's checks above passed; Servers > that server > Check runs every check again." ;;
        *) INCUS_VERDICT="It did NOT pass every check (--check-local-incus above names which); fix that first." ;;
    esac
    if [ "${#INCUS_PROBLEMS[@]}" -gt 0 ]; then
        INCUS_VERDICT="It is NOT as asked: $(IFS=';'; printf '%s' "${INCUS_PROBLEMS[*]}" | sed 's/;/; /g'). Fix that, then run this again."
    fi
    INCUS_NEXT="   7. Incus guests: this machine's Incus has the pools ${INCUS_POOL_NAMES[*]} and the bridge on its
      default profile. $INCUS_VERDICT
      Hohenheim reaches it as a SECOND server row: a server row runs ONE runtime, and the local
      row is Docker's. Left to click, once:
        a. Servers > Add: runtime Incus, Incus address unix://$INCUS_LAN_FIELD
           (tool: server_set name=<a name> runtime=incus incus_url=unix://$INCUS_LAN_TOOL)
        b. on that server: Check and admit (tool: server_admission_set state=admitted)
      Its read then lists the pools with their free room; a guest's Storage pool field picks one."
fi

# --- 15. service ------------------------------------------------------------

step "Service"
if systemctl is-enabled --quiet "$SERVICE_NAME" 2>/dev/null; then
    skip "$SERVICE_NAME enabled"
else
    run systemctl enable "$SERVICE_NAME"
fi
if ! systemctl is-active --quiet "$SERVICE_NAME" 2>/dev/null; then
    run systemctl start "$SERVICE_NAME"
elif [ "$CHANGED_JAR" = "yes" ] || [ "$CHANGED_UNIT" = "yes" ]; then
    info "jar or unit changed; restarting"
    run systemctl restart "$SERVICE_NAME"
else
    skip "$SERVICE_NAME already running this build"
fi

# The address the panel answers on: the bound one, with a wildcard bind probed over the
# matching loopback and an IPv6 literal bracketed.
panel_probe_host() {
    case "$PANEL_BIND" in
        ''|0.0.0.0) printf '127.0.0.1' ;;
        ::|'[::]') printf '[::1]' ;;
        \[*) printf '%s' "$PANEL_BIND" ;;
        *:*) printf '[%s]' "$PANEL_BIND" ;;
        *) printf '%s' "$PANEL_BIND" ;;
    esac
}
PANEL_PROBE="http://$(panel_probe_host):$PANEL_PORT/api/health"
if [ "$DRY_RUN" = "no" ]; then
    info "waiting for the panel to answer on $PANEL_PROBE"
    healthy="no"
    for _ in $(seq 1 60); do
        if curl -fsS -o /dev/null "$PANEL_PROBE" 2>/dev/null; then
            healthy="yes"
            break
        fi
        sleep 2
    done
    # An answering panel says nothing of WHERE its control database is (R15: it answered on one in its private /tmp),
    # so the verdict also reads the Datasource line this start of the controller logged.
    invocation="$(systemctl show -p InvocationID --value "$SERVICE_NAME" 2>/dev/null || true)"
    opened="$(journalctl -o cat --no-pager "_SYSTEMD_INVOCATION_ID=$invocation" 2>/dev/null \
        | sed -e 's/\x1b\[[0-9;]*m//g' -n -e 's/.*Datasource: \(jdbc:.*\) (\(database\.url\|fallback[^)]*\)).*/\1/p' \
        | head -1 || true)"
    # A SQLite url is judged by its file, as the controller's boot check reads it: its query left out, a file: URI's
    # path taken; a relative file is opened against the controller's working directory, so it is judged there.
    case "$opened" in
        jdbc:sqlite:*)
            body="${opened#jdbc:sqlite:}"
            body="${body%%\?*}"
            case "$body" in
                file:*) body="${body#file:}"; case "$body" in //*) body="/${body#//*/}" ;; esac ;;
            esac
            opened="jdbc:sqlite:$body"
            ;;
    esac
    case "$opened" in
        jdbc:sqlite:/*|jdbc:sqlite::*|"") ;;
        jdbc:sqlite:*)
            cwd="$(readlink "/proc/$(systemctl show -p MainPID --value "$SERVICE_NAME" 2>/dev/null)/cwd" 2>/dev/null || true)"
            [ -z "$cwd" ] || opened="jdbc:sqlite:$cwd/${opened#jdbc:sqlite:}"
            ;;
    esac
    case "$opened" in
        "jdbc:sqlite:$DB_PATH") db_ok="yes" ;;
        jdbc:sqlite:/tmp/*|jdbc:sqlite:/var/tmp/*) db_ok="no" ;;
        # A fresh install named $DB_PATH itself; an existing one keeps the absolute file its settings name.
        jdbc:sqlite:/*) [ -z "$LOCAL_DATABASE_BLOCK" ] && db_ok="yes" || db_ok="no" ;;
        jdbc:sqlite:*|"") db_ok="no" ;;
        *) db_ok="yes" ;;
    esac
    if [ "$healthy" != "yes" ]; then
        fail "the service did not answer $PANEL_PROBE; see: journalctl -u $SERVICE_NAME -n 80"
    elif [ "$db_ok" != "yes" ]; then
        fail "the service answers, but its control database is ${opened:-not named in its log}, not $DB_PATH: a database elsewhere is not the one this run migrated, and one in a temporary folder is lost at the next restart. See: journalctl -u $SERVICE_NAME -n 80 | grep -E 'Datasource|settings'. If the controller did not start in $PREFIX or did not read $SETTINGS_DIR, give $PREFIX and its directories to $SERVICE_USER; if database.url in $SETTINGS_DIR/local.dry names that file, point it at $DB_PATH. Then run this again."
    fi
    info "health: OK; control database: ${opened#jdbc:sqlite:}"
else
    printf '   PLAN: poll %s for up to 120s, then read the Datasource line of this start: health is OK only on a control database outside a temporary folder, %s on a fresh install\n' "$PANEL_PROBE" "$DB_PATH"
fi

# --- 16. what the operator still has to do ----------------------------------

step "Next steps"
if [ "$SFTP_SEEDED" = "yes" ] || /usr/bin/grep -A1 -F '"sftp": {' "$SETTINGS_DIR/local.dry" 2>/dev/null \
        | /usr/bin/grep -qF '"enabled": true'; then
    SFTP_NEXT="   4. SFTP for app files is on (port 2022 unless hohenheim.sftp.port says otherwise). An account
      signs in as <its e-mail>.<app code> (owner@example.org.AP1) with an API key as its password, or
      with its SSH key; an app's read names its own login and port."
else
    SFTP_NEXT="   4. SFTP for app files and shared folders is off. An administrator switches it on, at once,
      on this server's page in Hohenheim (Servers, local), or with server_set serves_sftp true.
      Accounts then sign in with an SFTP password (an API key) or their SSH key, with
      the files.read / files.write rights they hold on an app or a folder."
fi
if [ -n "$VOLUME_ROOT_GB" ]; then
    VOLUME_NEXT="   5. App folders live in $VOLUME_IMAGE, a ${VOLUME_ROOT_GB} GB loop FILE on this host's own disk.
      For production, mount a btrfs partition or disk at $VOLUME_ROOT_DIR instead and run this
      script with --volume-root $VOLUME_ROOT_DIR (no --volume-root-size)."
    if grep -q '^refused ' <<< "$VOLUME_LOOP_SAYS"; then
        VOLUME_NEXT+=$'\n'"      This machine refuses direct I/O on that file, so its cache counts as the memory of the app that
      writes: an app that writes a lot can be stopped for memory. A partition or disk of its own ends that."
    fi
elif [ "$VOLUME_ROOT_GIVEN" = "yes" ]; then
    VOLUME_NEXT="   5. App folders live on the filesystem mounted at $VOLUME_ROOT_DIR, its size accounting on."
else
    VOLUME_NEXT="   5. No volume root was prepared: apps get no folders until a btrfs partition or disk is
      mounted at $VOLUME_ROOT_DIR and this script runs again with --volume-root $VOLUME_ROOT_DIR."
fi
cat <<NEXT
   1. Create the first administrator through the panel's own setup page:
        http://127.0.0.1:$PANEL_PORT/    (redirects to /setup while no user exists)
      Tunnel it if this host has no desktop:  ssh -L $PANEL_PORT:127.0.0.1:$PANEL_PORT root@<host>
      There is no offline command for the FIRST user; --set-password only resets
      an existing one:
        $OFFLINE_JAVA --set-password --email <address>
   2. Verify the build that is installed:
        $OFFLINE_JAVA --build-info
$LOCAL_HOST_NEXT
      app_create_from_template's refusal names each host and why it takes no app.
$SFTP_NEXT
$VOLUME_NEXT
   6. Roles that need more than this script:
      - registrar glue / NS delegation for any zone this host serves
      - the provider firewall panel (open 53 udp+tcp, 80, 443; keep $PANEL_PORT closed)
      - adding this host as a DNS peer on the existing primary
NEXT
if [ -n "$INCUS_NEXT" ]; then
    printf '%s\n' "$INCUS_NEXT"
fi
# The Incus checks of section 5b end the run non-zero, after everything else was done and said.
if [ "${#INCUS_PROBLEMS[@]}" -gt 0 ]; then
    fail "this machine's Incus is not as asked: section Incus and step 7 above say what"
fi
# The compression checks of section 8b end the run non-zero too, after everything else was done and said.
if [ "${#COMPRESS_PROBLEMS[@]}" -gt 0 ]; then
    fail "btrfs compression is not as asked: section btrfs compression above says what"
fi
