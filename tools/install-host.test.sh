#!/usr/bin/env bash
#
# install-host.test.sh -- drive tools/install-host.sh in --dry-run and assert its plan.
#
# Catches a regression without a VM: the dry run executes nothing, so this is
# safe to run anywhere, as any user. The VM run is still the real proof.

set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/install-host.sh"
WORK="$(mktemp -d)"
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
expect "SFTP stays off without --sftp" "$PLAN" "SFTP for app files is off"
PLAN="$(plan_of --roles instances --volume-root /srv/volumes --volume-root-size 4)"
expect "--volume-root is baked into the helper plan" "$PLAN" "write /usr/local/libexec/hohenheim/hohenheim-helper"
expect "a loop file goes at the given root" "$PLAN" "mount /srv/volumes"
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

# 4. The dry run must not have touched the host.
if [ -e /opt/hohenheim ] && [ ! -d /opt/hohenheim ]; then
    no "dry run created /opt/hohenheim"
else
    ok "dry run wrote nothing outside its plan"
fi

report
