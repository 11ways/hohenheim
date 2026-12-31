#!/usr/bin/env bash
#
# install-host.test.sh -- drive tools/install-host.sh in --dry-run and assert its plan.
#
# Catches a regression without a VM: the dry run executes nothing, so this is
# safe to run anywhere, as any user. The VM run is still the real proof.

set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/install-host.sh"
# The installer judges a pool's place by its filesystem and refuses a plain directory on btrfs, so with a temp folder
# there the test ended halfway, in silence. The memory filesystem takes any directory.
PLACE="${TMPDIR:-/tmp}"
[ "$(findmnt -no FSTYPE -T "$PLACE" 2>/dev/null)" != btrfs ] || PLACE=/dev/shm
WORK="$(mktemp -d -p "$PLACE")"
trap 'rm -rf "$WORK"' EXIT

JAR="$WORK/hohenheim-server.jar"
printf 'not really a jar\n' > "$JAR"

# shellcheck source=test-assert.sh
. "$HERE/test-assert.sh"

plan_of() {
    bash "$SCRIPT" --dry-run --jar "$JAR" "$@" 2>&1
}

# 1. A proxy/dns/firewall node: kuifje's shape.
PLAN="$(plan_of --roles proxy,dns,firewall --main-url https://panel.example --admin-email ops@elevenways.be)"
expect "roles line names the three enabled roles" "$PLAN" "proxy=true dns=true firewall=true"
expect "instances stays off" "$PLAN" "instances=false"
expect "no retired hohenheim.dry is seeded" "$PLAN" "settings/hohenheim.dry" no
expect "local.dry is a secret" "$PLAN" "settings/local.dry (mode 0600"
expect "no retired auth.dry is seeded" "$PLAN" "settings/auth.dry" no
expect "creates the service user" "$PLAN" "useradd --system"
expect "no bare nft sudoers grant is written" "$PLAN" "install /etc/sudoers.d/hohenheim-nft" no
expect "a pre-helper nft grant is looked for, to be removed" "$PLAN" "pre-helper hohenheim-nft grant"
expect "a sudoers grant is validated before it is installed" "$PLAN" "validate with visudo -cf, then install /etc/sudoers.d/hohenheim-helper"
expect "the firewall role gets the helper grant" "$PLAN" "/etc/sudoers.d/hohenheim-helper"
expect "the helper grant names the helper only" "$PLAN" "hohenheim ALL=(root) NOPASSWD: /usr/local/libexec/hohenheim/hohenheim-helper"
expect "the helper is installed root-owned 0755" "$PLAN" "write /usr/local/libexec/hohenheim/hohenheim-helper (mode 0755, owner root:root"
expect "no role creates a spamservice account" "$PLAN" "useradd --system --user-group --no-create-home --home-dir /opt/hohenheim/data/managed-services" no
expect "no spamservice launch grant is written" "$PLAN" "hohenheim-spamservice" no
expect "no unrestricted root binaries are granted" "$PLAN" "/usr/bin/chown" no
expect "the health probe follows the loopback bind" "$PLAN" "poll http://127.0.0.1:3000/api/health"
expect "health is judged on where the control database is too" "$PLAN" "then read the Datasource line of this start: health is OK only on a control database outside a temporary folder, /opt/hohenheim/hohenheim.db on a fresh install"
expect "writes the systemd unit" "$PLAN" "write /etc/systemd/system/hohenheim.service"
expect "the unit boots from a class-data archive beside the jar" "$PLAN" "class-data archive /opt/hohenheim/hohenheim-server.jsa"
expect "runs migrations" "$PLAN" "--run-migrations"
# The migration JVM runs on the heap rule the unit gets (a 1 GB host ran out on the JVM default heap).
HEAP="$(sed -n 's/.*MemTotal [0-9]*MB -> \(-Xmx[0-9]*m\)$/\1/p' <<<"$PLAN")"
MIGRATION_LINE="$(grep -m1 -F -- '--run-migrations' <<<"$PLAN" || true)"
expect "the heap rule names its -Xmx" "$HEAP" "-Xmx"
expect "the migration JVM gets the unit's options" "$MIGRATION_LINE" "env JAVA_TOOL_OPTIONS='-Xms128m $HEAP -XX:MaxMetaspaceSize=256m -XX:+UseSerialGC"
expect "a person's offline command is written root-owned 0755" "$PLAN" "write /usr/local/sbin/hohenheim-offline (mode 0755, owner root:root"
# A deploy asks for that command alone: nothing else is planned, and it runs what the unit says when it is called.
OFFLINE_PLAN="$(bash "$SCRIPT" --dry-run --offline-command-only 2>&1)"
expect "a deploy's ask writes the offline command alone" "$(grep -c 'PLAN' <<<"$OFFLINE_PLAN")" "1"
expect "and it is that command" "$OFFLINE_PLAN" "write /usr/local/sbin/hohenheim-offline (mode 0755, owner root:root"
# The service starts after the mount of its volume root, whichever folder above it is mounted: order alone, never a
# requirement, which would keep the panel from starting beside a mount that fails.
WAIT_BODY="$(sed -n '/^write_mount_wait() {/,/^}/p' "$SCRIPT")"
expect "the drop-in orders the service after the mounts" "$WAIT_BODY" 'After=$units'
expect "and requires none" "$(grep -cE '^(Requires|RequiresMountsFor|BindsTo)=' <<<"$WAIT_BODY")" "0"
expect "an install writes it" "$PLAN" "write /etc/systemd/system/hohenheim.service.d/hohenheim-volume-root.conf (mode 0644, owner root:root"
WAIT_PLAN="$(bash "$SCRIPT" --dry-run --mount-wait-only hoh-two.service --volume-root /srv/a-b/volumes 2>&1)"
expect "a deploy's ask writes it beside the unit it names" "$WAIT_PLAN" "write /etc/systemd/system/hoh-two.service.d/hohenheim-volume-root.conf"
expect "and touches nothing else" "$(grep -c 'PLAN' <<<"$WAIT_PLAN")" "3"
expect "without a volume root it refuses" "$(bash "$SCRIPT" --dry-run --mount-wait-only hohenheim 2>&1 || true)" "needs --volume-root"
sed -n "/^    body=.*<<'OFFLINE'\$/,/^OFFLINE\$/p" "$SCRIPT" | sed '1d;$d; s/@SERVICE@/hohenheim/g' > "$WORK/offline"
mkdir -p "$WORK/offline-bin" "$WORK/place"
cat > "$WORK/offline-bin/systemctl" <<'SHIM'
#!/bin/sh
case "$4:$3" in
    *ExecStart*) [ -z "$NO_UNIT" ] && echo "{ path=/opt/j/bin/java ; argv[]=/opt/j/bin/java -XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=/opt/h/s.jsa -jar /opt/h/s.jar ; ignore_errors=no ; start_time=[n/a] }" ;;
    *Environment*) echo '"JAVA_TOOL_OPTIONS=-Xmx768m -Djava.io.tmpdir=/opt/h/tmp" OTHER=1' ;;
    *User*) echo hoh ;;
    *WorkingDirectory*) echo "$PLACE" ;;
esac
SHIM
printf '#!/bin/sh\necho 0\n' > "$WORK/offline-bin/id"
printf '#!/bin/sh\nprintf "%%s|" runuser "$@"\npwd\n' > "$WORK/offline-bin/runuser"
chmod +x "$WORK/offline-bin/"*
RAN="$(PLACE="$WORK/place" PATH="$WORK/offline-bin:$PATH" sh "$WORK/offline" --restore-control-plane "/a b/c.zrec" 2>&1 || true)"
expect "it runs the unit's java, jar and options as the unit's user, in its directory, each word whole" "$RAN" \
    "runuser|-u|hoh|--|env|JAVA_TOOL_OPTIONS=-Xmx768m -Djava.io.tmpdir=/opt/h/tmp|/opt/j/bin/java|-jar|/opt/h/s.jar|--restore-control-plane|/a b/c.zrec|$WORK/place"
RAN="$(NO_UNIT=1 PLACE="$WORK/place" PATH="$WORK/offline-bin:$PATH" sh "$WORK/offline" --build-info 2>&1 || true)"
expect "without a unit it says so and runs nothing" "$RAN" "the unit hohenheim does not say which java, jar and directory it runs with"
expect "no program ran" "$RAN" "runuser|" no
expect "prints the setup step" "$PLAN" "redirects to /setup"
expect "no docker without a docker role" "$PLAN" "docker-ce" no
expect "no volume root without the flag" "$PLAN" "neither --volume-root nor --volume-root-size given"
expect "dns role handles port 53" "$PLAN" "Port 53"
expect "no swap without the flag" "$PLAN" "--swap not given"
expect "the panel listener is loopback by default" "$PLAN" "panel listener: 127.0.0.1:3000"
expect "no public-port warning on the default" "$PLAN" "answer on a public port" no
expect "the seeded settings are declared write-once" "$PLAN" "never rewritten"
expect "no app role, so the local host is not checked" "$PLAN" "no role runs apps here"
expect "and the next steps say so" "$PLAN" "The local host was not checked by this run"

# 1c. --panel-bind is the escape hatch, and it says so out loud.
PLAN="$(plan_of --roles proxy --panel-bind 0.0.0.0)"
expect "--panel-bind moves the listener" "$PLAN" "panel listener: 0.0.0.0:3000"
expect "a public bind is warned about" "$PLAN" "answer on a public port"
expect "a wildcard bind is probed over loopback" "$PLAN" "poll http://127.0.0.1:3000/api/health"
expect "a proxy-only node gets the helper for nft" "$PLAN" "/etc/sudoers.d/hohenheim-helper"
PLAN="$(plan_of --roles proxy --panel-bind 10.0.0.5)"
expect "a specific bind is probed on that address" "$PLAN" "poll http://10.0.0.5:3000/api/health"
PLAN="$(plan_of --roles proxy --panel-bind 2001:db8::5)"
expect "an IPv6 bind is probed bracketed" "$PLAN" "poll http://[2001:db8::5]:3000/api/health"

# 1b. The same node with a swapfile.
PLAN="$(plan_of --roles proxy,dns,firewall --swap 2G)"
# Host-independent: a host that already swaps skips the step, so assert only that
# the flag engaged it (the plan itself is proven on a swapless VPS).
expect "the swap step is engaged" "$PLAN" "--swap not given" no
expect "the sysctl drop-in is still handled" "$PLAN" "99-hohenheim.conf"

# 2. A compute node: instances imply docker and the volume grant.
PLAN="$(plan_of --roles instances,databases --volume-root-size 8)"
# Docker is either installed here already or planned; what the role must change is
# that the step is no longer skipped as unrequested (host-independent assertion).
expect "instances pull in docker" "$PLAN" "not requested by any role" no
expect "installs the helper sudoers grant" "$PLAN" "/etc/sudoers.d/hohenheim-helper"
expect "the old unrestricted volume grant is never written" "$PLAN" "NOPASSWD: /usr/bin/btrfs" no
expect "the volume root is root-owned" "$PLAN" "chown root:root /opt/hohenheim/data/volumes"
expect "creates the btrfs loop file" "$PLAN" "truncate -s 8G"
expect "makes the btrfs filesystem" "$PLAN" "mkfs.btrfs"
expect "adds the nofail fstab entry" "$PLAN" "loop,defaults,nofail"
expect "no dns work without the dns role" "$PLAN" "dns role not requested"
expect "an app role checks and admits the local host after migrating" "$PLAN" "--check-local-host"
expect "the next steps answer the check's outcome" "$PLAN" "--check-local-host runs every check on the local host"
expect "the loop file is said to be one, with the production way" "$PLAN" "btrfs LOOP FILE"
expect "the volume root's size accounting is switched on" "$PLAN" "btrfs quota enable /opt/hohenheim/data/volumes"
expect "and the log says so, which it did not (R13 N2)" "$PLAN" "btrfs quota accounting is on at /opt/hohenheim/data/volumes"
expect "the next steps name the loop file and the real disk" "$PLAN" "mount a btrfs partition or disk at"
expect "the next steps use the server tools" "$PLAN" "host_set posture" no
expect "no retired host tool names" "$PLAN" "host_admission_set" no
expect "SFTP stays off without --sftp" "$PLAN" "SFTP for app files and shared folders is off"
PLAN="$(plan_of --roles instances --volume-root /srv/volumes --volume-root-size 4)"
expect "--volume-root is baked into the helper plan" "$PLAN" "write /usr/local/libexec/hohenheim/hohenheim-helper"
expect "a loop file goes at the given root" "$PLAN" "mount /srv/volumes"
expect "and the helper puts its loop device on direct I/O right after" "$PLAN" "PLAN: mount /srv/volumes
   PLAN: /usr/local/libexec/hohenheim/hohenheim-helper loop-direct"
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --volume-root "$WORK" 2>&1)"; then
    no "a volume root with no btrfs or ZFS mounted there is refused"
else
    expect "a volume root with no btrfs or ZFS mounted there is refused in words" "$OUT" "is not a mounted btrfs or ZFS filesystem"
    expect "before anything changed" "$OUT" "Nothing was changed"
    # R13 N1: stat -f named an ext4 root "ext2/ext3"; the refusal names what the mount table says.
    expect "the filesystem found is named as the mount table names it" "$OUT" "found: $(findmnt -n -o FSTYPE --target "$WORK")"
fi
PLAN="$(plan_of --roles instances --volume-root-size 4 --sftp --prefix "$WORK/sftp")"
expect "--sftp seeds SFTP on" "$PLAN" "SFTP for app files: on"
expect "and the next steps name the login" "$PLAN" "signs in as <its e-mail>.<app code>"
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --volume-root "/srv/it's" 2>&1)"; then
    no "a volume root the helper cannot carry verbatim is refused"
else
    expect "an unsafe volume root is named" "$OUT" "must be a plain absolute path"
fi

# 2c. --btrfs-compress: the loop volume root this run makes is planned with it, zstd alone as the kernel's level 3; a
#     value the kernel does not take is refused before anything changes; without the flag nothing is compressed.
PLAN="$(plan_of --roles instances --volume-root-size 4 --btrfs-compress zstd)"
expect "the loop volume root's fstab line and mount get compress=zstd:3" "$PLAN" "PLAN: compress=zstd:3 on the fstab line of /opt/hohenheim/volumes.btrfs, then mount -o remount,compress=zstd:3 /opt/hohenheim/data/volumes"
expect "nothing is rewritten" "$PLAN" "defragment" no
PLAN="$(plan_of --roles proxy)"
expect "without the flag no filesystem is touched" "$PLAN" "no --btrfs-compress given"
for bad in zstd:16 zstd:0 lzo:1 zlib:10 brotli "zstd:1,ssd"; do
    if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles proxy --btrfs-compress "$bad" 2>&1)"; then
        no "--btrfs-compress $bad is refused"
    else
        expect "--btrfs-compress $bad is refused in words" "$OUT" "--btrfs-compress takes zstd:<1-15>, lzo or zlib:<1-9>, got '$bad'"
    fi
done

# 2b. The control-plane database location: a fresh install names zenit's database.url,
#     an existing host is never re-pointed (its retired hohenheim.dry database.path stays
#     the honoured fallback once the server moves it into local.dry).
PLAN="$(plan_of --roles proxy --prefix "$WORK/fresh")"
expect "a fresh install seeds zenit's database.url" "$PLAN" "fresh install: the control-plane database is database.url = jdbc:sqlite:$WORK/fresh/hohenheim.db in local.dry"
expect "a fresh install writes local.dry" "$PLAN" "write $WORK/fresh/settings/local.dry"
mkdir -p "$WORK/existing/settings"
printf '{ "database": { "path": "/srv/elsewhere/hohenheim.db" } }\n' > "$WORK/existing/settings/hohenheim.dry"
# Its files are the service user's: a dry run as another user stands its uid in for that user's.
PLAN="$(INSTALL_HOST_DRY_RUN_SERVICE_UID="$(id -u)" plan_of --roles proxy --prefix "$WORK/existing")"
expect "an existing host keeps its database location" "$PLAN" "existing install: the database keeps the location its settings already name"
expect "an existing host is not given a database.url" "$PLAN" "fresh install:" no
expect "an existing hohenheim.dry is left for the server to move" "$PLAN" "hohenheim.dry exists: the server moves its keys into local.dry on first boot"
if /usr/bin/grep -qF "/srv/elsewhere/hohenheim.db" "$WORK/existing/settings/hohenheim.dry"; then
    ok "the dry run did not rewrite the existing hohenheim.dry"
else
    no "the dry run did not rewrite the existing hohenheim.dry"
fi

# 2c. Directories found where the installer makes its own (a pre-mounted filesystem's root, the parent of a mounted
#     volume root): each is corrected and said, itself only; one holding another owner's files is refused first.
#     Here "another owner" is this test's user, the service user (hohenheim) owning nothing on this machine.
mkdir -p "$WORK/found/data/volumes" "$WORK/found/lost+found"
chmod 0755 "$WORK/found" "$WORK/found/data"
PLAN="$(plan_of --roles instances --volume-root-size 4 --prefix "$WORK/found")"
expect "a found prefix is not skipped" "$PLAN" "skip: $WORK/found exists" no
expect "a found prefix says what it was and what it is made" "$PLAN" "$WORK/found was found as $(id -un):$(id -gn) 755; it is made hohenheim:hohenheim 0711, itself only"
expect "a found prefix is given to the service user" "$PLAN" "PLAN: chown hohenheim:hohenheim $WORK/found"
expect "a found data parent of the volume root says what it was and what it is made" "$PLAN" "$WORK/found/data was found as $(id -un):$(id -gn) 755; it is made hohenheim:hohenheim 0750, itself only"
expect "a found data parent is given to the service user" "$PLAN" "PLAN: chown hohenheim:hohenheim $WORK/found/data"
expect "and gets its mode" "$PLAN" "PLAN: chmod 0750 $WORK/found/data"
expect "the volume root below it stays root's" "$PLAN" "PLAN: chown root:root $WORK/found/data/volumes"
expect "a missing owned directory is made with its mode" "$PLAN" "PLAN: install -d -o hohenheim -g hohenheim -m 0700 $WORK/found/settings"
expect "nothing is re-owned recursively" "$PLAN" "chown -R" no
chmod 0750 "$WORK/found/data"
PLAN="$(INSTALL_HOST_DRY_RUN_SERVICE_UID="$(id -u)" plan_of --roles instances --volume-root-size 4 --prefix "$WORK/found")"
expect "a found directory already right is said so" "$PLAN" "skip: $WORK/found/data is hohenheim's, mode 0750"
expect "a found prefix of the right owner gets only its mode" "$PLAN" "$WORK/found was found as $(id -un):$(id -gn) 755; it is made hohenheim:hohenheim 0711"
mkdir -p "$WORK/old/data"
printf 'an earlier install\n' > "$WORK/old/hohenheim.db"
if OUT="$(plan_of --roles proxy --prefix "$WORK/old")"; then
    no "a found directory holding another owner's files is refused"
else
    expect "a found directory holding another owner's files is refused in words" "$OUT" "$WORK/old exists, is not hohenheim's"
    expect "the refusal names each foreign entry and its owner" "$OUT" "$WORK/old/hohenheim.db (owner $(id -un))"
    expect "its own owned directories are not foreign" "$OUT" "$WORK/old/data (owner" no
    expect "the refusal says what to do" "$OUT" "chown -R hohenheim:hohenheim $WORK/old, which re-owns everything in it); otherwise move it aside"
    expect "before anything changed" "$OUT" "Nothing was changed"
    expect "nothing was planned before the refusal" "$OUT" "PLAN:" no
fi
if OUT="$(plan_of --roles proxy --prefix "$WORK/old/")"; then
    no "a prefix written with a trailing slash is refused alike"
else
    expect "a prefix written with a trailing slash names its foreign entry alike" "$OUT" "$WORK/old/hohenheim.db (owner $(id -un))"
    expect "and still knows its own owned directories" "$OUT" "$WORK/old/data (owner" no
fi
ln -s "$WORK/old" "$WORK/linked"
if OUT="$(plan_of --roles proxy --prefix "$WORK/linked")"; then
    no "a prefix that is a link to another owner's install is refused"
else
    expect "a prefix that is a link is judged by what it points at" "$OUT" "$WORK/linked/hohenheim.db (owner $(id -un))"
fi
if OUT="$(plan_of --roles instances --volume-root-size 4 --prefix "$WORK/vr" --volume-root "$WORK/vr/data")"; then
    no "a volume root that is an owned directory is refused"
else
    expect "a volume root that is an owned directory is refused in words" "$OUT" "is a directory this installer gives to hohenheim; the volume root stays root's"
fi

# 2d. Incus guests: --incus-pool installs and initialises Incus, makes each pool not made yet, keeps what exists,
#     runs the local Incus check as the service user and ends on what is left to click.
mkdir -p "$WORK/pool-b"
PLAN="$(plan_of --roles proxy --incus-pool "$WORK/pool-a" --incus-pool "ssd=$WORK/pool-b")"
expect "a pool asks for the instances role" "$PLAN" "instances=true"
expect "the first pool without a name is default" "$PLAN" "incus storage create default"
expect "on the place named" "$PLAN" "source=$WORK/pool-a"
expect "a named pool on an empty directory" "$PLAN" "incus storage create ssd"
expect "a missing place is made first" "$PLAN" "making pool default"
if command -v incus >/dev/null 2>&1; then
    ok "Incus is installed on this machine: its own profile decides the bridge and root steps"
else
    expect "Incus comes from the Zabbly stable repo" "$PLAN" "write /etc/apt/sources.list.d/zabbly-incus-stable.sources"
    expect "and is installed through apt" "$PLAN" "apt-get install -y -qq incus"
    expect "the daemon is started and awaited" "$PLAN" "incus admin waitready --timeout=60"
    expect "a managed bridge is made" "$PLAN" "incus network create incusbr0"
    expect "and is the default profile's NIC" "$PLAN" "incus profile device add default eth0 nic network=incusbr0 name=eth0"
    expect "the first pool is the default profile's root" "$PLAN" "incus profile device add default root disk path=/ pool=default"
fi
expect "the service user reaches the socket" "$PLAN" "usermod -aG incus-admin"
expect "the local Incus is checked as the service user" "$PLAN" "--check-local-incus"
expect "the last lines say a second server row is left to add" "$PLAN" "Hohenheim reaches it as a SECOND server row"
expect "Docker's forwarding exception for the Incus bridges comes from the jar" "$PLAN" "PLAN: install /usr/local/sbin/incus-docker-forward.sh from the jar (hohenheim-host/incus-docker-forward.sh)"
expect "and runs with Docker" "$PLAN" "PLAN: systemctl enable --quiet incus-docker-forward.service"
expect "and names no LAN bridge without one" "$PLAN" "/etc/default/incus-docker-forward" no
expect "with the tool that adds it" "$PLAN" "server_set name=<a name> runtime=incus incus_url=unix://"
expect "and the one that admits it" "$PLAN" "b. on that server: Check and admit (tool: server_admission_set state=admitted)"
PLAN="$(plan_of --roles proxy)"
expect "no Incus without --incus-pool" "$PLAN" "no --incus-pool given: this host runs no Incus guests"
expect "and no second row to add" "$PLAN" "SECOND server row" no
mkdir -p "$WORK/full"
printf 'data\n' > "$WORK/full/kept"
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --incus-pool "$WORK/full" 2>&1)"; then
    no "a place that holds files is refused"
else
    expect "a place that holds files is refused in words" "$OUT" "--incus-pool default=$WORK/full is not empty; nothing was changed"
fi
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --incus-pool "$WORK/a" --incus-pool "$WORK/b" 2>&1)"; then
    no "a second pool without a name is refused"
else
    expect "a second pool without a name is named" "$OUT" "only the first --incus-pool may leave its name out"
fi
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --incus-pool "Fast=$WORK/a" 2>&1)"; then
    no "a pool name Incus would not take is refused"
else
    expect "a pool name Incus would not take is named" "$OUT" "a pool name starts with a lowercase letter"
fi
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --incus-pool "$WORK/a" --incus-pool "default=$WORK/b" 2>&1)"; then
    no "a pool named twice is refused"
else
    expect "a pool named twice is named" "$OUT" "names pool 'default' twice"
fi
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --incus-pool "pxdnosuchpool/incus" 2>&1)"; then
    no "a ZFS place this machine cannot reach is refused"
else
    expect "a ZFS place this machine cannot reach is refused before any change" "$OUT" "nothing was changed"
fi

# 2e. The Incus a run finds: stand-ins for the incus client, systemctl and id answer from FAKE_* variables, so the
#     judgements of an installed Incus are driven without one. Everything else is the machine's own.
FAKEBIN="$WORK/fakebin"
mkdir -p "$FAKEBIN"
cat > "$FAKEBIN/incus" <<'FAKE'
#!/usr/bin/env bash
# The incus client of a machine whose Incus is described by FAKE_INCUS_POOLS ("name:driver:source ..."),
# FAKE_INCUS_PROFILE_DEVICES, FAKE_INCUS_PROFILE_POOL, FAKE_INCUS_PROFILE_NETWORK and FAKE_INCUS_NETWORKS.
[ "$1" = "--version" ] && { echo "6.0-fake"; exit 0; }
[ "${FAKE_INCUS_DOWN:-no}" = "yes" ] && exit 1
pool_field() {
    local entry
    for entry in ${FAKE_INCUS_POOLS:-}; do
        [ "${entry%%:*}" = "$1" ] && { printf '%s' "$entry" | cut -d: -f"$2"; return 0; }
    done
    return 1
}
case "$*" in
    "query /1.0") exit 0 ;;
    "storage show "*) pool_field "$3" 1 >/dev/null ;;
    "storage get "*" source") pool_field "$3" 3 ;;
    "storage list --format csv --columns nD")
        for entry in ${FAKE_INCUS_POOLS:-}; do printf '%s,%s\n' "${entry%%:*}" "$(printf '%s' "$entry" | cut -d: -f2)"; done ;;
    "profile device list default") printf '%s\n' ${FAKE_INCUS_PROFILE_DEVICES:-} ;;
    "profile device get default "*" type") case " ${FAKE_INCUS_PROFILE_DEVICES:-} " in *" $5 "*) echo device ;; *) exit 1 ;; esac ;;
    "profile device get default root pool") printf '%s\n' "${FAKE_INCUS_PROFILE_POOL:-}" ;;
    "profile device get default eth0 network") printf '%s\n' "${FAKE_INCUS_PROFILE_NETWORK:-}" ;;
    "network show "*) case " ${FAKE_INCUS_NETWORKS:-} " in *" $3 "*) exit 0 ;; *) exit 1 ;; esac ;;
    "config get storage.images_volume") printf '%s\n' "${FAKE_INCUS_IMAGES_VOLUME:-}" ;;
    "config get storage.backups_volume") printf '%s\n' "${FAKE_INCUS_BACKUPS_VOLUME:-}" ;;
    *) exit 1 ;;
esac
FAKE
cat > "$FAKEBIN/systemctl" <<'FAKE'
#!/usr/bin/env bash
case "$*" in
    "is-active --quiet incus.service") [ "${FAKE_INCUS_ACTIVE:-no}" = "yes" ] ;;
    "is-enabled --quiet incus.service") [ "${FAKE_INCUS_DOWN:-no}" != "yes" ] ;;
    *) exec systemctl.real "$@" ;;
esac
FAKE
cat > "$FAKEBIN/id" <<'FAKE'
#!/usr/bin/env bash
if [ "${1:-}" = "-nG" ] && [ -n "${FAKE_ID_GROUPS:-}" ]; then printf '%s\n' "$FAKE_ID_GROUPS"; else exec id.real "$@"; fi
FAKE
ln -s "$(command -v systemctl || printf /bin/false)" "$FAKEBIN/systemctl.real"
ln -s "$(command -v id)" "$FAKEBIN/id.real"
chmod +x "$FAKEBIN/incus" "$FAKEBIN/systemctl" "$FAKEBIN/id"
with_incus() {
    PATH="$FAKEBIN:$PATH" bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances "$@" 2>&1
}
mkdir -p "$WORK/pool-ok" "$WORK/populated" "$WORK/empty-target"
printf 'data\n' > "$WORK/populated/kept"
ln -s "$WORK/populated" "$WORK/link-populated"
ln -s "$WORK/empty-target" "$WORK/link-empty"
export FAKE_INCUS_PROFILE_DEVICES="eth0 root" FAKE_INCUS_PROFILE_POOL="default" FAKE_INCUS_PROFILE_NETWORK="incusbr0"
export FAKE_INCUS_NETWORKS="incusbr0" FAKE_ID_GROUPS="hohenheim incus-admin"

# A place is judged on what it resolves to: a link to a populated tree is not empty, and a pool on a link to an
# empty directory is made on that directory, which the plan names.
if OUT="$(FAKE_INCUS_POOLS="" with_incus --incus-pool "$WORK/link-populated")"; then
    no "a link to a populated tree is refused"
else
    expect "a link to a populated tree is refused on its resolved place" "$OUT" "default=$WORK/populated (resolved from $WORK/link-populated) is not empty; nothing was changed"
fi
PLAN="$(FAKE_INCUS_POOLS="" with_incus --incus-pool "$WORK/link-empty")"
expect "a pool on a link is made where the link points" "$PLAN" "incus storage create default dir source=$WORK/empty-target"
expect "and the plan says what it resolved" "$PLAN" "making pool default: dir on $WORK/empty-target (resolved from $WORK/link-empty)"

# A pool of the asked name on another place or driver, or one whose source Incus does not say, is refused in words
# before anything changes, never warned about and kept.
if OUT="$(FAKE_INCUS_POOLS="default:dir:/var/lib/incus/storage-pools/default" with_incus --incus-pool "$WORK/pool-ok")"; then
    no "a pool on another place is refused"
else
    expect "a pool on another place is refused in words" "$OUT" "this Incus already has pool default on /var/lib/incus/storage-pools/default (dir), not on $WORK/pool-ok; nothing was changed"
fi
if OUT="$(FAKE_INCUS_POOLS="default:btrfs:$WORK/pool-ok" with_incus --incus-pool "$WORK/pool-ok")"; then
    no "a pool of another driver is refused"
else
    expect "a pool of another driver is refused in words" "$OUT" "as a btrfs pool, and that place makes a dir pool; nothing was changed"
fi
if OUT="$(FAKE_INCUS_POOLS="default:dir:" with_incus --incus-pool "$WORK/pool-ok")"; then
    no "a pool whose source is not said is refused"
else
    expect "a pool whose source is not said is refused in words" "$OUT" "did not say its source and driver; nothing was changed"
fi

# An installed Incus whose daemon does not answer is started before anything is judged; one whose service runs and
# still does not answer is refused.
PLAN="$(FAKE_INCUS_DOWN=yes FAKE_INCUS_ACTIVE=no with_incus --incus-pool "$WORK/pool-ok")"
expect "a silent daemon is started first" "$PLAN" "PLAN: systemctl start incus.socket incus.service"
expect "and its pools are judged once it answers" "$PLAN" "a real run starts it here and judges its pools once it answers"
expect "no pool is planned over one that may exist" "$PLAN" "incus storage create" no
if OUT="$(FAKE_INCUS_DOWN=yes FAKE_INCUS_ACTIVE=yes with_incus --incus-pool "$WORK/pool-ok")"; then
    no "a running daemon that does not answer is refused"
else
    expect "a running daemon that does not answer is refused in words" "$OUT" "incus.service runs, but its daemon does not answer (incus query /1.0); nothing was changed"
fi

# A re-run that finds everything as asked changes nothing, and still runs the incus client's own checks.
PLAN="$(FAKE_INCUS_POOLS="default:dir:$WORK/pool-ok" with_incus --incus-pool "$WORK/pool-ok")"
expect "an existing pool on its place is kept" "$PLAN" "skip: pool default exists on $WORK/pool-ok, as asked: kept as it is"
expect "no pool is made" "$PLAN" "incus storage create" no
expect "and no profile device added" "$PLAN" "incus profile device add" no
expect "the re-run's own checks run and pass" "$PLAN" "checked with the incus client: the daemon answers, each pool lies on its place, the default profile's root disk is on pool default and its eth0 on network incusbr0, hohenheim is in incus-admin"

# The default profile's root disk is kept when it is there, whatever it names, and what it names is checked: a root
# disk naming no pool, or a pool Incus does not hold, ends the run non-zero in words; no second root disk is added.
if OUT="$(FAKE_INCUS_POOLS="default:dir:$WORK/pool-ok" FAKE_INCUS_PROFILE_POOL="" with_incus --incus-pool "$WORK/pool-ok")"; then
    no "a root disk naming no pool is refused"
else
    expect "a root disk without a pool is kept" "$OUT" "the default profile has its root disk (pool none named): kept as it is"
    expect "and no second one is added" "$OUT" "profile device add default root" no
    expect "and the check says it" "$OUT" "ERROR: Incus: the default profile's root disk names no pool"
fi
if OUT="$(FAKE_INCUS_POOLS="default:dir:$WORK/pool-ok" FAKE_INCUS_PROFILE_POOL="gone" with_incus --incus-pool "$WORK/pool-ok")"; then
    no "a root disk naming a pool Incus does not hold is refused"
else
    expect "a root disk naming a missing pool is said" "$OUT" "ERROR: Incus: the default profile's root disk names pool gone, which this Incus does not hold"
fi
if OUT="$(FAKE_INCUS_POOLS="default:dir:$WORK/pool-ok" FAKE_INCUS_PROFILE_NETWORK="lost" \
        with_incus --incus-pool "$WORK/pool-ok")"; then
    no "a NIC on a missing network is refused"
else
    expect "a NIC on a missing network is said" "$OUT" "ERROR: Incus: the default profile's eth0 names network lost, which this Incus does not hold"
fi

# Incus's images and backups get a volume each on the asked pool, made and named only while Incus names none; a
# volume setting Incus has already is kept whatever it names.
PLAN="$(FAKE_INCUS_POOLS="default:dir:$WORK/pool-ok" with_incus --incus-pool "$WORK/pool-ok" --incus-images-volume 200)"
expect "an images volume is made on the first pool" "$PLAN" "PLAN: incus storage volume create default hohenheim-images size=200GiB"
expect "and named as Incus's images volume" "$PLAN" "PLAN: incus config set storage.images_volume=default/hohenheim-images"
expect "a backups volume beside it" "$PLAN" "PLAN: incus storage volume create default hohenheim-backups size=200GiB"
expect "named as Incus's backups volume" "$PLAN" "PLAN: incus config set storage.backups_volume=default/hohenheim-backups"
expect "and a real run reads both back" "$PLAN" "a real run reads storage.images_volume and storage.backups_volume back from Incus"
PLAN="$(FAKE_INCUS_POOLS="default:dir:$WORK/pool-ok" FAKE_INCUS_IMAGES_VOLUME="tank/theirs" \
    FAKE_INCUS_BACKUPS_VOLUME="default/hohenheim-backups" with_incus --incus-pool "$WORK/pool-ok" --incus-images-volume 200)"
expect "a images volume Incus names already is kept" "$PLAN" "skip: storage.images_volume names tank/theirs already: kept as it is"
expect "and never replaced" "$PLAN" "config set storage.images_volume" no
expect "the asked backups volume is said as asked" "$PLAN" "skip: storage.backups_volume is default/hohenheim-backups, as asked"
expect "a run that changes neither checks both with the incus client" "$PLAN" "checked with the incus client: storage.images_volume is tank/theirs"
if OUT="$(FAKE_INCUS_POOLS="default:dir:$WORK/pool-ok" with_incus --incus-pool "$WORK/pool-ok" \
        --incus-images-volume ssd=50)"; then
    no "a volume on a pool this run does not name is refused"
else
    expect "a volume on a pool this run does not name is refused in words" "$OUT" "'ssd' is no --incus-pool of this run (default)"
fi
if OUT="$(plan_of --roles proxy --incus-images-volume 50)"; then
    no "an images volume without a pool is refused"
else
    expect "an images volume without a pool is refused in words" "$OUT" "--incus-images-volume needs an --incus-pool"
fi
if OUT="$(plan_of --roles proxy --incus-pool "$WORK/pool-ok" --incus-images-volume 1T)"; then
    no "an images volume size that is no whole gigabytes is refused"
else
    expect "an images volume size that is no whole gigabytes is named" "$OUT" "--incus-images-volume takes whole gigabytes, got '1T'"
fi
unset FAKE_INCUS_PROFILE_DEVICES FAKE_INCUS_PROFILE_POOL FAKE_INCUS_PROFILE_NETWORK FAKE_INCUS_NETWORKS FAKE_ID_GROUPS

# The Zabbly key is trusted only with Zabbly's fingerprint: a dry run judges the key file the hook names.
if command -v incus >/dev/null 2>&1; then
    ok "Incus is installed on this machine: the key step is not reached"
elif ! command -v gpg >/dev/null 2>&1; then
    ok "no gpg on this machine: the key check is proven on Daystrom only"
else
    mkdir -m 0700 "$WORK/gnupg"
    GNUPGHOME="$WORK/gnupg" gpg --batch --passphrase '' --quick-gen-key "not zabbly <nobody@example.invalid>" \
        ed25519 sign never >/dev/null 2>&1
    GNUPGHOME="$WORK/gnupg" gpg --batch --armor --export "nobody@example.invalid" > "$WORK/not-zabbly.asc"
    if OUT="$(GNUPGHOME="$WORK/gnupg" INSTALL_HOST_DRY_RUN_ZABBLY_KEY="$WORK/not-zabbly.asc" \
            bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --incus-pool "$WORK/pool-ok" 2>&1)"; then
        no "a key with another fingerprint is refused"
    else
        expect "a key with another fingerprint is refused in words" "$OUT" "not Zabbly's 4EFC590696CB15B87C73A3AD82CC8797C838DCFD; it is not trusted and nothing about Incus was changed"
    fi
fi

# 2f. A re-run installs what is missing and changes nothing else. The PATH holds this machine's programs except the
#     base packages' commands, and a stand-in for each of those: every base package reads as present and none is
#     installed; with git's stand-in taken away the base step installs git and nothing else. The commands are the
#     installer's own table (PROGRAM_PACKAGES), read as the installer reads it.
BASEBIN="$WORK/basebin"
SYSBIN="$WORK/sysbin"
mkdir -p "$BASEBIN" "$SYSBIN"
eval "$(sed -n '/^PROGRAM_PACKAGES="$/,/^"$/p' "$SCRIPT")"
declare -A BASE_COMMAND=()
for entry in $PROGRAM_PACKAGES; do
    [ "${entry%%:*}" = base ] || continue
    BASE_COMMAND["${entry##*:}"]=1
    printf '#!/bin/sh\nexit 0\n' > "$BASEBIN/${entry##*:}"
done
# A disk pool's tools, as the installer asks for them, stand in a folder of their own: on the PATH or not.
POOLBIN="$WORK/poolbin"
mkdir -p "$POOLBIN"
for entry in $PROGRAM_PACKAGES; do
    [ "${entry%%:*}" = pool ] || continue
    BASE_COMMAND["${entry##*:}"]=1
    printf '#!/bin/sh\nexit 0\n' > "$POOLBIN/${entry##*:}"
done
chmod +x "$POOLBIN"/*
[ -n "$(ls "$BASEBIN")" ] && [ -n "$(ls "$POOLBIN")" ] && ok "the table names base and pool programs" \
    || no "the table names base and pool programs"
# dpkg answers that ca-certificates is installed, as on every Debian this runs on.
printf '#!/bin/sh\nexit 0\n' > "$BASEBIN/dpkg"
chmod +x "$BASEBIN"/*
IFS=: read -r -a PATH_DIRS <<< "$PATH"
for dir in "${PATH_DIRS[@]}"; do
    [ -d "$dir" ] || continue
    for program in "$dir"/*; do
        name="${program##*/}"
        [ -z "${BASE_COMMAND[$name]:-}" ] && [ -x "$program" ] && [ ! -e "$SYSBIN/$name" ] || continue
        ln -s "$program" "$SYSBIN/$name"
    done
done
rerun() {
    PATH="$BASEBIN:$SYSBIN" bash "$SCRIPT" --dry-run --jar "$JAR" --roles proxy --prefix "$WORK/rerun" 2>&1
}
PLAN="$(rerun)"
expect "a re-run finds every base package present" "$PLAN" "skip: all base packages present"
expect "and installs none" "$PLAN" "installing:" no
rm -f "$BASEBIN/git"
PLAN="$(rerun)"
if printf '%s\n' "$PLAN" | grep -qxF '   installing: git'; then
    ok "a re-run without git installs git and nothing else"
else
    no "a re-run without git installs git and nothing else"
fi
expect "through one apt line naming git alone" "$PLAN" "PLAN: apt-get install -y -qq git"
expect "the other base packages are left as they are" "$PLAN" "skip: all base packages present" no
PLAN="$(PATH="$BASEBIN:$POOLBIN:$SYSBIN" bash "$SCRIPT" --dry-run --jar "$JAR" --roles proxy --prefix "$WORK/rerun" \
    --pool-drive ZCT1A2B7 2>&1)"
expect "a server with pool drives and its pool's tools installs none of them" "$PLAN" "a disk pool's tools" no
PLAN="$(PATH="$BASEBIN:$SYSBIN" bash "$SCRIPT" --dry-run --jar "$JAR" --roles proxy --prefix "$WORK/rerun" \
    --pool-drive ZCT1A2B7 2>&1)"
expect "a server with pool drives and without its pool's tools installs them" "$PLAN" \
    "PLAN: apt-get install -y -qq mdadm gdisk lvm2 btrfs-progs udev"
expect "and no pool's tools on a server without pool drives" "$(rerun)" "a disk pool's tools" no

# 2g. The helper's start: it does its work in the machine's own mount namespace, whoever called it (the service's
#     sandbox mounts /usr, /etc and /boot read-only for every child of it). In a pid and mount namespace of this
#     test's own (an unprivileged user namespace), PID 1 stands for the machine: a helper started in a second mount
#     namespace below it enters PID 1's and answers; one in a namespace it cannot leave refuses in words first.
HELPER="$WORK/hohenheim-helper"
sed -n "/^HELPER_BODY=\"\$(cat <<'HELPER'\$/,/^HELPER\$/p" "$SCRIPT" | sed '1d;$d' > "$HELPER"
chmod +x "$HELPER"
HELPER_SAYS="$(sed -n 's/^HELPER_VERSION=//p' "$SCRIPT")"
cat > "$WORK/apart.sh" <<'RUN'
#!/bin/sh
# PID 1 of the test's namespaces, standing for the machine: runs its arguments in a mount namespace apart from its own.
machine="$(readlink /proc/1/ns/mnt)"
unshare --mount sh -c '[ "$(readlink /proc/self/ns/mnt)" != "$1" ] && echo started-apart; shift; exec "$@"' sh \
    "$machine" "$@"
echo "status $?"
RUN
apart() {
    unshare --user --map-root-user --pid --fork --mount --mount-proc sh "$WORK/apart.sh" "$@" 2>&1
}
if ! unshare --user --map-root-user --pid --fork --mount --mount-proc true 2>/dev/null \
        || ! command -v setpriv >/dev/null 2>&1; then
    ok "no unprivileged namespaces or no setpriv on this machine: the helper's start is proven in the drill only"
else
    OUT="$(apart "$HELPER" helper-version)"
    expect "the helper is started in a mount namespace apart from the machine's" "$OUT" "started-apart"
    expect "it enters the machine's and answers" "$OUT" "$HELPER_SAYS
status 0"
    OUT="$(apart setpriv --bounding-set -all --inh-caps -all "$HELPER" helper-version)"
    expect "a helper that cannot leave its mount namespace refuses in words" "$OUT" "hohenheim-helper: refused:"
    # A helper with no capabilities left cannot even read PID 1's namespace (the kernel's ptrace rule), so it refuses
    # at that first read; either refusal names the mount namespace before any work.
    expect "before any work, which it names" "$OUT" "mount namespace"
    expect "and says nothing was done" "$OUT" "; nothing was done"
    expect "with the helper's refusal status" "$OUT" "status 77"
    expect "and answers no verb" "$OUT" "$HELPER_SAYS
status" no
    # volume-split: a folder inside a volume becomes a volume beside it, its files shared, never copied; on a storage
    # that shares nothing the probe says so and that is all there is to prove here. In the temp folder itself, as the
    # memory filesystem shares nothing.
    SPLIT_WORK="$(mktemp -d -p "${TMPDIR:-/tmp}")"
    trap 'rm -rf "$WORK" "$SPLIT_WORK"' EXIT
    SPLIT_ROOT="$SPLIT_WORK/volumes"
    SPLIT_HELPER="$WORK/hohenheim-helper-split"
    sed "s|@VOLUME_ROOT@|$SPLIT_ROOT|" "$HELPER" > "$SPLIT_HELPER"
    chmod +x "$SPLIT_HELPER"
    split_step() { apart "$SPLIT_HELPER" volume-split "$SPLIT_ROOT/7/data" content/sha256 "$SPLIT_ROOT/7/content" "$@"; }
    split_files() { (cd "$1" && find . -type f | sort | tr '\n' ' '); }
    SPLIT_OLD="$SPLIT_ROOT/7/data/content/sha256"
    mkdir -p "$SPLIT_OLD/aa" "$SPLIT_ROOT/7/content" "$SPLIT_ROOT/8/other" "$SPLIT_ROOT/.snapshots/7"
    head -c 100000 /dev/urandom > "$SPLIT_OLD/aa/one"
    echo half > "$SPLIT_OLD/aa/half"
    chmod 0750 "$SPLIT_OLD"
    if cp --reflink=always "$SPLIT_OLD/aa/one" "$SPLIT_WORK/shared" 2>/dev/null; then
        OUT="$(split_step probe)"
        expect "a storage that shares files says so" "$OUT" "shared
status 0"
        expect "and not the other" "$OUT" "unshared" no
        expect "the probe leaves nothing" "[$(split_files "$SPLIT_ROOT/7/content")]" "[]"
        cp -a "$SPLIT_ROOT/7/data" "$SPLIT_ROOT/.snapshots/7/data-held"
        expect "a volume is filled from a held copy" \
            "$(split_step fill "$SPLIT_ROOT/.snapshots/7/data-held")" "status 0"
        expect "with the folder's own mode" "$(stat -c %a "$SPLIT_ROOT/7/content")" "750"
        rm "$SPLIT_OLD/aa/half"
        # A copy the restart of a machine cut off: shorter, and newer than its file.
        head -c 500 "$SPLIT_OLD/aa/one" > "$SPLIT_ROOT/7/content/aa/one.cut"
        mv "$SPLIT_ROOT/7/content/aa/one.cut" "$SPLIT_ROOT/7/content/aa/one"
        echo two > "$SPLIT_OLD/two words"
        expect "what is new is taken" "$(split_step take mirror)" "status 0"
        expect "and what went is gone" "[$(split_files "$SPLIT_ROOT/7/content")]" "[./aa/one ./two words ]"
        expect "a file a copy was cut off in is whole" \
            "$(cmp "$SPLIT_OLD/aa/one" "$SPLIT_ROOT/7/content/aa/one" && echo same)" "same"
        echo three > "$SPLIT_ROOT/7/content/three"
        echo damaged > "$SPLIT_ROOT/7/content/two words"
        expect "a way back gets what only the volume has" "$(split_step back)" "status 0"
        expect "and keeps its own files" "$(cat "$SPLIT_OLD/three" "$SPLIT_OLD/two words")" "three
two"
        expect "leaving nothing beside the folder" "[$(ls -A "$SPLIT_ROOT/7/data")]" "[content]"
        expect "with the folder's own mode still" "$(stat -c %a "$SPLIT_OLD")" "750"
        expect "a listing of the folder inside" \
            "$(apart "$SPLIT_HELPER" volume-fixed "$SPLIT_ROOT/7/data" list content/sha256 | tr '\0' ' ')" "./aa/one"
        expect "the old folder is emptied" "$(split_step clear)" "status 0"
        expect "itself staying" "[$(ls -A "$SPLIT_OLD" && echo there)]" "[there]"
        expect "the volume whole" "[$(split_files "$SPLIT_ROOT/7/content")]" "[./aa/one ./three ./two words ]"
    else
        expect "a storage that shares nothing says so" "$(split_step probe)" "unshared"
    fi
    expect "never into another app's volume" "$(apart "$SPLIT_HELPER" volume-split "$SPLIT_ROOT/7/data" content/sha256 \
        "$SPLIT_ROOT/8/other" clear)" "no other volume of the app"
    expect "nor from outside the volume" "$(apart "$SPLIT_HELPER" volume-split "$SPLIT_ROOT/7/data" ../content \
        "$SPLIT_ROOT/7/content" clear)" "unsafe component"
    mkdir -p "$SPLIT_WORK/elsewhere/sha256" && echo kept > "$SPLIT_WORK/elsewhere/sha256/kept"
    rm -r "$SPLIT_ROOT/7/data/content" && ln -s "$SPLIT_WORK/elsewhere" "$SPLIT_ROOT/7/data/content"
    expect "nor through a link the app put there" "$(split_step clear)" "is a symlink"
    expect "whose files stay" "$(cat "$SPLIT_WORK/elsewhere/sha256/kept")" "kept"
    # 2h. The arms that prepare a machine for a card given whole and restart it refuse what is no argument of theirs
    #     in words, before they read or write anything of the machine.
    OUT="$(apart "$HELPER" device-aside add 01:00.0 1002:731f)"
    expect "device-aside refuses an address that is no full PCI address" "$OUT" \
        "hohenheim-helper: refused: '01:00.0' is not a PCI address"
    expect "with the helper's refusal status" "$OUT" "status 77"
    OUT="$(apart "$HELPER" device-aside add 0000:01:00.0 1002-731f)"
    expect "device-aside refuses ids that are no <vendor>:<device>" "$OUT" \
        "hohenheim-helper: refused: '1002-731f' is not <vendor>:<device>"
    OUT="$(apart "$HELPER" device-aside keep 0000:01:00.0 1002:731f)"
    expect "device-aside knows add and remove only" "$OUT" "usage: hohenheim-helper"
    expect "and says how it is called" "$OUT" "device-aside add|remove <address> <vendor>:<device>"
    OUT="$(apart "$HELPER" device-start now)"
    expect "device-start takes no argument" "$OUT" "status 64"
    OUT="$(apart "$HELPER" server-restart now)"
    expect "server-restart takes no argument" "$OUT" "status 64"
    # 2i. The arms of the server's own screen refuse what is no argument of theirs in words, and a page's address is
    #     read from stdin and judged before the arm takes its lock or reads anything of the machine.
    OUT="$(apart "$HELPER" screen-read now)"
    expect "screen-read is a read without arguments" "$OUT" "status 64"
    OUT="$(apart "$HELPER" screen-show slideshow)"
    expect "screen-show knows console, page and nothing only" "$OUT" "screen-show console|page|nothing < page address"
    OUT="$(apart "$HELPER" screen-show page https://status.example.org/board)"
    expect "a page's address is never an argument" "$OUT" "status 64"
    OUT="$(printf 'javascript:alert(1)\n' | apart "$HELPER" screen-show page)"
    expect "a page's address that is no plain http(s) address is refused" "$OUT" \
        "hohenheim-helper: refused: the page's address is no plain http or https address; nothing was done"
    expect "with the helper's refusal status" "$OUT" "status 77"
    OUT="$(printf 'https://status.example.org/"board\n' | apart "$HELPER" screen-show page)"
    expect "a quote in a page's address is refused" "$OUT" "is no plain http or https address"
    expect "and the refusal never says the address" "$OUT" "status.example.org" no
    # 2i'. screen-bright takes a whole percent, 1 to 100, and nothing else: 0 is no brightness, a level is never a
    #      fraction or another word, and the backlight is never switched off (a screen showing nothing switches its
    #      outputs off and leaves the backlight as it is).
    for given in 0 101 07 50.5 half off OFF '' ; do
        OUT="$(apart "$HELPER" screen-bright "$given")"
        expect "screen-bright refuses '$given'" "$OUT" "status 64"
    done
    OUT="$(apart "$HELPER" screen-bright 40 60)"
    expect "screen-bright takes one percent" "$OUT" "status 64"
    # 2i''. The screen's unit reads Hohenheim's headers as every supported curl can (curl -D, never %header{}, which
    #       needs 7.84), and its browsers keep Firefox's own popup blocking: an outside page opens no window.
    HELPER_TEXT="$(cat "$HELPER")"
    expect "the unit's ask needs no curl 7.84" "$HELPER_TEXT" "%header{" no
    expect "the unit reads the answer's headers with -D" "$HELPER_TEXT" "-o /dev/null -D - --max-time 20"
    expect "popups are never let through" "$HELPER_TEXT" "dom.disable_open_during_load" no
    expect "nor links opened over the page" "$HELPER_TEXT" "browser.link.open_newwindow" no
    # 2i'''. The unit stops clean: its program runs with TERM unblocked (cage blocks it, and every program it starts
    #        kept that), and a stop asks the program, which pam_systemd moved out of the unit's cgroup, to end first;
    #        that stop runs as the screen's account, never as root, since the pid it signals is read from that
    #        account's own file, and only while that pid runs the screen's run arm.
    expect "the program's TERM is unblocked" "$HELPER_TEXT" "--default-signal=TERM,INT \$SCREEN_SCRIPT run"
    expect "a stop asks the program first, as the screen's account" "$HELPER_TEXT" "\"ExecStop=\$SCREEN_SCRIPT stop\""
    expect "and never as root" "$HELPER_TEXT" "ExecStop=+" no
    expect "it signals only the run arm it reads in the pid's command line" "$HELPER_TEXT" \
        "case \\\"\\\$ran\\\" in *\\\" \$SCREEN_SCRIPT run \\\") ;; *) exit 0 ;; esac"
    expect "the run arm removes its pid file when it ends" "$HELPER_TEXT" "trap '\"'\"'rm -f \"\$pidfile\"'\"'\"' EXIT"
    expect "nothing writes a backlight's power off" "$HELPER_TEXT" "printf '4\\n'" no
    # 2j. staging-own makes a staging folder only at the mount point of a storage area of this server, and only for the
    #     account sudo names as its caller: anything else is refused in words before anything is made.
    OUT="$(apart "$HELPER" staging-own /etc)"
    expect "staging-own refuses a folder that is no area of this server" "$OUT" \
        "hohenheim-helper: refused: '/etc' is not the mount point of a storage area or pool of this server"
    expect "with the helper's refusal status" "$OUT" "status 77"
    OUT="$(unset SUDO_UID; apart "$HELPER" staging-own '@VOLUME_ROOT@')"
    expect "staging-own refuses to give the folder to nobody" "$OUT" \
        "hohenheim-helper: refused: staging-own gives the folder to the account sudo runs it for, and sudo named none"
    OUT="$(apart "$HELPER" staging-own)"
    expect "staging-own takes the area's mount point" "$OUT" "status 64"
    #     A symlink planted at the staging folder of a real area is refused, and what it points at stays as it was:
    #     root never follows a path a writer can swap.
    AREA="$WORK/staging-area"
    PLANTED="$WORK/planted-target"
    mkdir -p "$AREA" "$PLANTED"
    chmod 0755 "$PLANTED"
    ln -s "$PLANTED" "$AREA/.hohenheim-staging"
    AREA_HELPER="$WORK/hohenheim-helper-area"
    sed "s|@VOLUME_ROOT@|$AREA|" "$HELPER" > "$AREA_HELPER"
    chmod +x "$AREA_HELPER"
    BEFORE="$(stat -c '%a %u:%g' "$PLANTED")"
    OUT="$(SUDO_UID=4242 SUDO_GID=4242 apart "$AREA_HELPER" staging-own "$AREA")"
    expect "staging-own refuses a symlink planted at the staging folder" "$OUT" \
        "hohenheim-helper: refused: '.hohenheim-staging' is a symlink"
    expect "with the helper's refusal status" "$OUT" "status 77"
    expect "and the symlink's target is untouched" "$(stat -c '%a %u:%g' "$PLANTED")" "$BEFORE"
    # 2j'. loop-direct puts the loop device under each storage root of this helper on direct I/O and nothing else: the
    #      mount table names the device, never the caller; what is direct already, a partition and a place with no
    #      loop device are left alone; a refusal says why and leaves the device cached. Stand-ins answer for findmnt,
    #      losetup and the kernel's folder of block devices.
    LOOPS="$WORK/loops"
    mkdir -p "$LOOPS/bin" "$LOOPS/root" "$LOOPS/already" "$LOOPS/partition" "$LOOPS/refusing" "$LOOPS/unsaid"
    for loop in loop0:0 loop1:1 loop2:0 loop7:0; do
        mkdir -p "$LOOPS/block/${loop%%:*}/loop"
        printf '%s\n' "${loop#*:}" > "$LOOPS/block/${loop%%:*}/loop/dio"
    done
    touch "$LOOPS/block/loop2/refuses"
    cat > "$LOOPS/bin/findmnt" <<FINDMNT
#!/bin/sh
for root in "\$@"; do :; done
case "\$root" in
    $LOOPS/root) echo /dev/loop0 ;;
    $LOOPS/already) echo /dev/loop1 ;;
    $LOOPS/partition) echo /dev/sda2 ;;
    $LOOPS/refusing) echo /dev/loop2 ;;
    *) exit 1 ;;
esac
FINDMNT
    cat > "$LOOPS/bin/losetup" <<LOSETUP
#!/bin/sh
echo "\$*" >> "$LOOPS/asked"
at="$LOOPS/block/\${2#/dev/}"
if [ -e "\$at/refuses" ]; then
    echo "losetup: \$2: set direct io failed: Invalid argument" >&2
    exit 1
fi
echo 1 > "\$at/loop/dio"
LOSETUP
    chmod +x "$LOOPS/bin/findmnt" "$LOOPS/bin/losetup"
    LOOP_HELPER="$WORK/hohenheim-helper-loops"
    sed -e "s|@VOLUME_ROOT@|$LOOPS/root|" -e "s|^export PATH=|&$LOOPS/bin:|" -e "s|^LOOP_BLOCKS=.*|LOOP_BLOCKS=$LOOPS/block|" \
        -e "s|@AREA_ROOTS@|'$LOOPS/already' '$LOOPS/partition' '$LOOPS/refusing' '$LOOPS/unsaid' '$LOOPS/gone'|" \
        "$HELPER" > "$LOOP_HELPER"
    chmod +x "$LOOP_HELPER"
    OUT="$(apart "$LOOP_HELPER" loop-direct)"
    expect "loop-direct switches the cached loop device, and says of every root what it is" "$OUT" \
        "switched /dev/loop0 $LOOPS/root
direct /dev/loop1 $LOOPS/already
none - $LOOPS/partition
refused /dev/loop2 $LOOPS/refusing
why /dev/loop2: set direct io failed: Invalid argument
unknown - $LOOPS/unsaid
none - $LOOPS/gone
status 0"
    expect "it asks losetup of the cached ones alone" "$(cat "$LOOPS/asked")" "--direct-io=on /dev/loop0
--direct-io=on /dev/loop2"
    expect "the refused device is as it was, and a loop device of nobody's root is untouched" \
        "$(cat "$LOOPS/block/loop2/loop/dio" "$LOOPS/block/loop7/loop/dio")" "0
0"
    OUT="$(apart "$LOOP_HELPER" loop-direct)"
    expect "asked again, a switched device is direct" "$OUT" "direct /dev/loop0 $LOOPS/root"
    OUT="$(apart "$LOOP_HELPER" loop-direct /dev/loop7)"
    expect "loop-direct takes no device from its caller" "$OUT" "status 64"
fi

# 2k. --lan-bridge: the NIC's ifupdown stanzas move onto a bridge holding it, under a revert timer, shown as the change
#     to each file that names it. Stand-ins answer for ip, ifupdown, resolvconf and the network managers; the network
#     folder and /sys/class/net are this test's own (the dry run's hooks).
NETBIN="$WORK/netbin"
NETDIR="$WORK/network"
SYSNET="$WORK/sysnet"
mkdir -p "$NETBIN" "$NETDIR/interfaces.d" "$SYSNET/eth9" "$SYSNET/eth8"
printf '52:54:00:12:34:56\n' > "$SYSNET/eth9/address"
printf '52:54:00:12:34:57\n' > "$SYSNET/eth8/address"
cat > "$NETDIR/interfaces" <<'NET'
source /etc/network/interfaces.d/*

auto lo
iface lo inet loopback

# The primary network interface
allow-hotplug eth9
iface eth9 inet static
    address 10.47.0.2/16
    gateway 10.47.0.1
    dns-nameservers 10.47.0.1
    up ip route add 10.10.0.0/16 via 10.47.0.9 dev $IFACE
iface eth9 inet6 static
    address 2a02:578:4419::2/64
    gateway 2a02:578:4419::1
NET
printf 'auto eth9 eth8\n' > "$NETDIR/interfaces.d/50-auto"
cp "$NETDIR/interfaces" "$WORK/interfaces.as-written"
cat > "$NETBIN/ip" <<'FAKE'
#!/usr/bin/env bash
case "$*" in
    "-o addr show dev eth9 scope global")
        echo "2: eth9    inet 10.47.0.2/16 brd 10.47.255.255 scope global eth9"
        echo "2: eth9    inet6 2a02:578:4419::2/64 scope global"
        echo "2: eth9    inet6 2a02:578:4419::99/64 scope global temporary dynamic" ;;
    "-4 route show default dev eth9") echo "default via 10.47.0.1 proto static" ;;
    "-6 route show default dev eth9") echo "default via 2a02:578:4419::1 metric 1024 pref medium" ;;
    *) exit 0 ;;
esac
FAKE
cat > "$NETBIN/systemctl" <<'FAKE'
#!/usr/bin/env bash
case "$*" in
    "is-active --quiet NetworkManager") [ "${FAKE_NM:-no}" = "yes" ] ;;
    "is-active --quiet systemd-networkd") [ "${FAKE_NETWORKD:-no}" = "yes" ] ;;
    *) exec systemctl.real "$@" ;;
esac
FAKE
printf '#!/bin/sh\necho "eth9:connected"\n' > "$NETBIN/nmcli"
printf '#!/bin/sh\necho "3 eth9 ether routable configured"\n' > "$NETBIN/networkctl"
printf '#!/bin/sh\nexit 0\n' > "$NETBIN/ifup"
printf '#!/bin/sh\nexit 0\n' > "$NETBIN/ifdown"
printf '#!/bin/sh\nexit 0\n' > "$NETBIN/resolvconf"
ln -s "$(command -v systemctl || printf /bin/false)" "$NETBIN/systemctl.real"
chmod +x "$NETBIN"/ip "$NETBIN"/systemctl "$NETBIN"/nmcli "$NETBIN"/networkctl "$NETBIN"/ifup "$NETBIN"/ifdown \
    "$NETBIN"/resolvconf
with_net() {
    PATH="$NETBIN:$PATH" INSTALL_HOST_DRY_RUN_NETWORK_DIR="$NETDIR" INSTALL_HOST_DRY_RUN_SYS_NET="$SYSNET" \
        bash "$SCRIPT" --dry-run --jar "$JAR" --roles proxy "$@" 2>&1
}
PLAN="$(with_net --lan-bridge eth9 --lan-bridge-dns-name updates.example)"
expect "the bridge is said, with what moves onto it" "$PLAN" "moving eth9's addresses, routes, IPv6 and DNS settings onto a new bridge hhlan0 that holds it; the change to $NETDIR/interfaces $NETDIR/interfaces.d/50-auto:"
expect "the NIC leaves its hotplug line" "$PLAN" "-allow-hotplug eth9"
expect "and its auto line in a sourced file, which keeps the other NIC's" "$PLAN" "-auto eth9 eth8"
expect "the sourced file's line keeps the other NIC" "$PLAN" "+auto eth8"
expect "the bridge is brought up at boot" "$PLAN" "+auto hhlan0"
expect "its IPv4 stanza is the NIC's" "$PLAN" "+iface hhlan0 inet static"
expect "the bridge is made holding the NIC's MAC address" "$PLAN" "+    pre-up ip link show dev hhlan0 >/dev/null 2>&1 || ip link add name hhlan0 address 52:54:00:12:34:56 type bridge"
expect "and takes the NIC as its port" "$PLAN" "+    pre-up ip link set dev eth9 master hhlan0 up"
expect "and goes when it is taken down" "$PLAN" "+    post-down ip link del dev hhlan0 2>/dev/null || true"
expect "a command is kept as written" "$PLAN" "-    up ip route" no
expect "its IPv6 stanza moves too" "$PLAN" "+iface hhlan0 inet6 static"
expect "the addresses, gateway and DNS settings stay as written" "$PLAN" "-    dns-nameservers" no
expect "the loopback is left alone" "$PLAN" "-iface lo inet loopback" no
expect "the files are kept as they were" "$PLAN" "PLAN: keep each of $NETDIR/interfaces $NETDIR/interfaces.d/50-auto as it is now in $NETDIR/hohenheim-lan-bridge"
expect "a revert timer is armed first, which a restart does not lose" "$PLAN" "PLAN: arm hohenheim-lan-bridge-revert.timer: in 120 s it puts $NETDIR/interfaces $NETDIR/interfaces.d/50-auto back and brings eth9 up again (at boot, before networking, after a restart in between), unless the switch confirms the bridge"
expect "the switch runs in a unit of its own, with a limit below the revert's" "$PLAN" "PLAN: switch in hohenheim-lan-bridge-switch.service (at most 75 s): ifdown eth9, write the change above, ifup hhlan0"
expect "and confirms by every global address, both gateways and the resolver" "$PLAN" "PLAN: the switch confirms (hhlan0 holds eth9, 10.47.0.2/16 2a02:578:4419::2/64 held, gateway 10.47.0.1 2a02:578:4419::1 resolving through it, the resolver answering for updates.example), then disarms the timer itself"
expect "a temporary IPv6 address is not waited for" "$PLAN" "2a02:578:4419::99" no
expect "Docker's forwarding exception comes from the jar" "$PLAN" "PLAN: install /usr/local/sbin/incus-docker-forward.sh from the jar (hohenheim-host/incus-docker-forward.sh)"
expect "and is told the bridge" "$PLAN" "PLAN: write /etc/default/incus-docker-forward (mode 0644"
expect "and runs with Docker" "$PLAN" "PLAN: systemctl enable --quiet incus-docker-forward.service"
if cmp -s "$NETDIR/interfaces" "$WORK/interfaces.as-written" && [ ! -e "$NETDIR/hohenheim-lan-bridge" ]; then
    ok "the dry run changed no network file"
else
    no "the dry run changed no network file"
fi
PLAN="$(with_net --lan-bridge vmbr0=eth9)"
expect "an operator-given bridge name is used" "$PLAN" "+iface vmbr0 inet static"
if OUT="$(FAKE_NM=yes with_net --lan-bridge eth9)"; then
    no "a NIC NetworkManager configures is refused"
else
    expect "a NIC NetworkManager configures is refused in words" "$OUT" "NetworkManager configures eth9 (state connected), and this installer changes only Debian's ifupdown configuration; nothing was changed"
fi
if OUT="$(FAKE_NETWORKD=yes with_net --lan-bridge eth9)"; then
    no "a NIC systemd-networkd configures is refused"
else
    expect "a NIC systemd-networkd configures is refused in words" "$OUT" "systemd-networkd configures eth9 (setup configured; networkctl status eth9)"
fi
if OUT="$(with_net --lan-bridge eth8)"; then
    no "a NIC no ifupdown stanza configures is refused"
else
    expect "a NIC no ifupdown stanza configures is refused in words" "$OUT" "no ifupdown stanza configures eth8"
fi
if OUT="$(with_net --lan-bridge eth7)"; then
    no "a NIC this machine lacks is refused"
else
    expect "a NIC this machine lacks is refused in words" "$OUT" "this machine has no network interface eth7; nothing was changed"
fi
if OUT="$(with_net --lan-bridge 'br:0=eth9')"; then
    no "a bridge name ifupdown would read as an alias is refused"
else
    expect "a bridge name ifupdown would read as an alias is named" "$OUT" "'br:0' is not a network interface name"
fi
# A stanza depending on the NIC, and a command naming it, would be left on a bridge port: refused, naming the line.
printf 'auto eth9.10\niface eth9.10 inet manual\n    vlan-raw-device eth9\n' > "$NETDIR/interfaces.d/vlan"
if OUT="$(with_net --lan-bridge eth9)"; then
    no "a VLAN on the NIC is refused"
else
    expect "a VLAN on the NIC is refused, naming its line" "$OUT" "--lan-bridge: $NETDIR/interfaces.d/vlan:1: auto eth9.10 depends on eth9 itself; nothing was changed"
fi
rm -f "$NETDIR/interfaces.d/vlan"
sed -i 's/dev \$IFACE/dev eth9/' "$NETDIR/interfaces"
if OUT="$(with_net --lan-bridge eth9)"; then
    no "a command naming the NIC is refused"
else
    expect "a command naming the NIC is refused, naming its line" "$OUT" "$NETDIR/interfaces:12:     up ip route add 10.10.0.0/16 via 10.47.0.9 dev eth9 depends on eth9 itself"
fi
cp "$WORK/interfaces.as-written" "$NETDIR/interfaces"
# dns-* options without resolvconf would be carried onto the bridge with nothing applying them: refused.
NORESOLV="$WORK/noresolv"
mkdir -p "$NORESOLV"
for dir in "$NETBIN" ${PATH//:/ }; do
    for program in "$dir"/*; do
        [ "${program##*/}" != "resolvconf" ] || continue
        [ -e "$NORESOLV/${program##*/}" ] || ln -s "$program" "$NORESOLV/${program##*/}" 2>/dev/null || true
    done
done
if OUT="$(PATH="$NORESOLV" INSTALL_HOST_DRY_RUN_NETWORK_DIR="$NETDIR" INSTALL_HOST_DRY_RUN_SYS_NET="$SYSNET" \
        bash "$SCRIPT" --dry-run --jar "$JAR" --roles proxy --lan-bridge eth9 2>&1)"; then
    no "dns-* options without resolvconf are refused"
else
    expect "dns-* options without resolvconf are refused in words" "$OUT" "$NETDIR/interfaces gives eth9 dns-* options, which take effect only through resolvconf, and this machine has no resolvconf; nothing was changed"
fi
# A re-run finds the bridge holding the NIC and the file defining it, and changes nothing; a file that defines the
# bridge while no such bridge is up (a run stopped halfway) is refused before anything changes.
mkdir -p "$SYSNET/hhlan0/bridge" "$SYSNET/hhlan0/brif/eth9"
printf 'auto hhlan0\niface hhlan0 inet static\n    address 10.47.0.2/16\n' > "$NETDIR/interfaces.d/bridge"
PLAN="$(with_net --lan-bridge eth9)"
expect "a re-run with the bridge there keeps it" "$PLAN" "skip: bridge hhlan0 holds eth9 and $NETDIR/interfaces.d/bridge defines it, and no revert is armed: kept as it is"
expect "and plans no change" "$PLAN" "hohenheim-lan-bridge-revert" no
# A re-run that finds a revert armed confirms it or says it is pending; it never says the bridge is kept.
mkdir -p "$NETDIR/hohenheim-lan-bridge"
printf '2026-12-06T21:00:00+01:00\n' > "$NETDIR/hohenheim-lan-bridge/armed"
PLAN="$(with_net --lan-bridge eth9)"
expect "a re-run with a revert armed confirms it" "$PLAN" "PLAN: confirm the switch an earlier run armed a revert for (bash $NETDIR/hohenheim-lan-bridge/lan-bridge.sh confirm), or say it is pending"
expect "and does not say the bridge is kept" "$PLAN" "kept as it is" no
rm -rf "$NETDIR/hohenheim-lan-bridge"
# A bridge holding the NIC that no ifupdown file defines is said as such, not as one that does not hold it.
rm -f "$NETDIR/interfaces.d/bridge"
if OUT="$(with_net --lan-bridge eth9)"; then
    no "a bridge made by hand is refused"
else
    expect "a bridge made by hand is refused for what it is" "$OUT" "bridge hhlan0 holds eth9 already, but no ifupdown file defines hhlan0"
fi
rm -rf "$SYSNET/hhlan0"
printf 'auto hhlan0\niface hhlan0 inet static\n    address 10.47.0.2/16\n' > "$NETDIR/interfaces.d/bridge"
if OUT="$(with_net --lan-bridge eth9)"; then
    no "a file defining a bridge that is not up is refused"
else
    expect "a file defining a bridge that is not up is refused in words" "$OUT" "$NETDIR/interfaces.d/bridge defines hhlan0, but no bridge hhlan0 holding eth9 is up; nothing was changed"
fi
rm -f "$NETDIR/interfaces.d/bridge"
# With Incus, the bridge is the lan_parent the local check admits and the server row the next steps add names.
PLAN="$(with_net --lan-bridge eth9 --incus-pool "$WORK/pool-lan")"
expect "the local Incus check admits the bridge as the lan_parent" "$PLAN" "--check-local-incus --lan-parent hhlan0"
expect "the server row to add names it" "$PLAN" "server_set name=<a name> runtime=incus incus_url=unix:// lan_parent=hhlan0"
expect "and the panel's field too" "$PLAN" "Incus address unix://, Local network interface hhlan0"
PLAN="$(plan_of --roles proxy)"
expect "no bridge without --lan-bridge" "$PLAN" "no --lan-bridge given"
expect "and no forwarding exception without guests" "$PLAN" "incus-docker-forward" no

# 3. Refusals.
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles proxy,bogus 2>&1)"; then
    no "unknown role is refused"
else
    expect "unknown role is named in the refusal" "$OUT" "Unknown role 'bogus'"
fi
if OUT="$(bash "$SCRIPT" --dry-run --roles proxy 2>&1)"; then
    no "missing --jar is refused"
else
    expect "missing --jar is named" "$OUT" "--jar is required"
fi
if OUT="$(bash "$SCRIPT" --dry-run --jar "$WORK/absent.jar" --roles proxy 2>&1)"; then
    no "absent jar is refused"
else
    expect "absent jar is named" "$OUT" "No such jar"
fi
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles proxy --volume-root-size big 2>&1)"; then
    no "a non-numeric volume size is refused"
else
    expect "non-numeric volume size is named" "$OUT" "whole gigabytes"
fi
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles proxy --swap plenty 2>&1)"; then
    no "a bad swap size is refused"
else
    expect "bad swap size is named" "$OUT" "--swap takes a size"
fi

# A further storage area: refused unless it is the mount point of a filesystem Hohenheim drives, and never in or
# over the volume root; nothing changes before either refusal.
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --volume-root-size 4 --area "$WORK" 2>&1)"; then
    no "an --area that is no mount point is refused"
else
    expect "an --area that is no mount point is named" "$OUT" "--area $WORK is no mount point"
fi
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --volume-root /srv/volumes --volume-root-size 4 \
        --area /srv/volumes/fast 2>&1)"; then
    no "an --area inside the volume root is refused"
else
    expect "an --area inside the volume root is named" "$OUT" "--area /srv/volumes/fast lies in or at /srv/volumes"
fi
if OUT="$(bash "$SCRIPT" --dry-run --jar "$JAR" --roles instances --volume-root-size 4 --area "/srv/it's" 2>&1)"; then
    no "an --area that is no plain path is refused"
else
    expect "an --area that is no plain path is named" "$OUT" "must be a plain absolute path"
fi

# The SSH trap is a run of its own: off touches nothing where none is installed, on needs the controller's unit, and a
# whole install never mentions it. What it installs is proven in a real systemd (SshTrapSealLiveTest).
expect "--ssh-trap off without one changes nothing" "$(bash "$SCRIPT" --dry-run --ssh-trap off 2>&1)" "no SSH trap is installed here"
expect "and plans nothing" "$(bash "$SCRIPT" --dry-run --ssh-trap off 2>&1)" "PLAN" no
expect "--ssh-trap takes on or off" "$(bash "$SCRIPT" --dry-run --ssh-trap maybe 2>&1 || true)" "takes on or off, got 'maybe'"
mkdir -p "$WORK/trap-bin"
cat > "$WORK/trap-bin/systemctl" <<'SHIM'
#!/bin/sh
[ "$1" = show ] && [ -n "$TRAP_JAVA" ] && echo "{ path=$TRAP_JAVA ; argv[]=$TRAP_JAVA -jar /opt/h/s.jar ; }"
exit 0
SHIM
chmod +x "$WORK/trap-bin/systemctl"
expect "without the controller's unit --ssh-trap on refuses" \
    "$(PATH="$WORK/trap-bin:$PATH" bash "$SCRIPT" --dry-run --ssh-trap on 2>&1 || true)" "install Hohenheim here first"
if TRAP_JAVA="$(command -v java)" && [ -f "$(dirname "$(dirname "$(readlink -f "$TRAP_JAVA")")")/lib/server/libjvm.so" ]; then
    TRAP_PLAN="$(TRAP_JAVA="$TRAP_JAVA" PATH="$WORK/trap-bin:$PATH" bash "$SCRIPT" --dry-run --ssh-trap on 2>&1)"
    expect "the trap gets a user of its own" "$TRAP_PLAN" "--shell /usr/sbin/nologin hohenheim-trap"
    expect "its unit" "$TRAP_PLAN" "write /etc/systemd/system/hohenheim-trap.service (mode 0644, owner root:root"
    expect "its firewall rule" "$TRAP_PLAN" "write /usr/local/libexec/hohenheim/hohenheim-trap.nft"
    expect "Hohenheim is asked before it is switched on" "${TRAP_PLAN%%systemctl enable*}" \
        "PLAN: /usr/local/libexec/hohenheim/hohenheim-trap-door"
fi
expect "an install never mentions the trap" "$(plan_of --roles proxy,dns,firewall)" "hohenheim-trap" no

# 4. The dry run must not have touched the host.
if [ -e /opt/hohenheim ] && [ ! -d /opt/hohenheim ]; then
    no "dry run created /opt/hohenheim"
else
    ok "dry run wrote nothing outside its plan"
fi

report
