#!/usr/bin/env bash
#
# deploy-host.sh -- ONE invocation performs the whole Hohenheim deploy lane for one box.
#
# The lane used to be hand-typed shell, one near-identical transcription per
# host, and every transcription was a chance to lose a step: a `stat` under
# `set -e` once aborted a deploy between the `mv` and the `systemctl start`, and
# the health probes carried hardcoded try counts that outlived their boxes.
# This script IS that procedure now; tools/install-host.sh is its install-time
# sibling.
#
# Its main gates are:
#   1. a local jar whose build stamp is DIRTY, unstamped or inconsistent,
#   2. a host without the free space the backup and rehearsal copies need, or
#      without the control database file this lane backs up,
#   3. a migration rehearsal that does not succeed against a byte copy (a live
#      database the jar resolves to anything but a SQLite file fails here),
#   4. a target whose own database says work is under way that the restart would cut off (a backup or dump being sent,
#      an app being copied, a release), or that cannot be asked; --despite-busy "<why>" goes on,
#   5. a health probe that answers but never turns green after the swap: the lane then ROLLS
#      BACK BY ITSELF, jar, settings and database, and says so. A probe that could
#      not be asked (the connection failed, asked again twice) rolls nothing back:
#      it says so and leaves the new jar in place.
# Between the first healthy start and the second restart it brings the host's
# privileged helper level with the new jar (step 9); a failure there is a warning.
# A failed swap restarts the installed jar before returning failure.
#
# A lane removes its own rehearsal copy and uploaded jar on every way out, success or failure, and says what it
# leaves on the host and why. Only a lane that ends healthy and current prunes the host's older preflight
# backups, keeping the target's "keepPreflights" newest, its own included (default 2: a host's disk is its mail's and
# its databases' too, and five of 1.4 GB filled one to 87%, 2026-12-26).
#
# The host, jar path and service name come from the SAME `deployments` config
# `zenit-dev deployed` reads: ~/.config/zenit-dev/config.json, key
# "deployments", overlaid by the project's own .zenit-dev.json.

set -euo pipefail

# --- defaults ---------------------------------------------------------------

TARGET=""
LOCAL_JAR=""
SERVICE_USER="hohenheim"
PREFIX=""
DB_PATH=""
HEALTH_URL="http://127.0.0.1:3000/api/health"
# The health budget. Unless --health-timeout names one, it is derived after step 5
# from the rehearsal's own wall time: the service migrates at BOOT, so the probe must
# outlast a boot that runs the same migrations the rehearsal just timed.
HEALTH_TIMEOUT="120"
HEALTH_TIMEOUT_MIN="120"
HEALTH_TIMEOUT_EXPLICIT="no"
PREFLIGHT_DIR=""
REHEARSE_DIR=""
# Where every lane's preflight backup lives; retention prunes only this pattern.
PREFLIGHT_ROOT="/root"
PREFLIGHT_PREFIX="hohenheim-preflight-"
DEFAULT_KEEP_PREFLIGHTS="2"
KEEP_PREFLIGHTS=""
# Room the free-space gate leaves on every filesystem beyond the lane's own copies:
# the rehearsal JVM extracts native libraries, and the live service keeps writing.
SPACE_HEADROOM_MB="256"
JAVA_BIN="java"
# Nanoseconds too: every name a run writes on the host carries it, and two runs in one second must never share one.
STAMP="$(date -u +%Y%m%d-%H%M%S-%N)"
DRY_RUN="no"
UPLOAD_STREAMS="1"
MODE="deploy"
# Whether --rollback goes on although workloads moved onto Hohenheim folders since its preflight (R14).
ROLLBACK_DESPITE_MOVES="no"
# Why the deploy goes on although the target is busy or could not be asked; empty refuses then.
DESPITE_BUSY=""
ZENIT_DEV="${ZENIT_DEV_BIN:-zenit-dev}"
CONFIG_PATH="${ZENIT_DEV_CONFIG:-$HOME/.config/zenit-dev/config.json}"
REPO_CONFIG="$(cd "$(dirname "$0")/.." && pwd)/.zenit-dev.json"

SSH_TARGET=""
REMOTE_JAR=""
SERVICE=""
SUDO=""
RUN_AS=""

JAR_SHA=""
JAR_SIZE=""
MIGRATIONS_BEFORE=""
MIGRATIONS_AFTER=""
ROLLBACK_JAR=""
# Set once the host holds this lane's scratch, once it holds its preflight backup, and once the swap begins: together
# they decide what a lane removes and what it says it leaves on exit.
SCRATCH_PLACED="no"
PREFLIGHT_PLACED="no"
SWAP_BEGUN="no"
# Set once the scratch is gone, so the exit removes it only once.
SCRATCH_REMOVED="no"
# Set once the lane rolled its own failed deploy back.
ROLLED_BACK="no"
# The local directory holding the jar's upload parts while --upload-streams sends them; removed on every exit.
UPLOAD_PARTS=""

# --- output helpers ---------------------------------------------------------

step() { printf '\n== %s\n' "$*"; }
info() { printf '   %s\n' "$*"; }
warn() { printf '   WARNING: %s\n' "$*"; }
fail() { printf 'REFUSED: %s\n' "$*" >&2; exit 1; }

usage() {
    cat <<'USAGE'
Usage: deploy-host.sh <target> <local-jar> [options]
       deploy-host.sh --rollback <target> --preflight <dir> [options]

<target> is a name in the zenit-dev `deployments` config (starfleet, kuifje,
robbedoes, ...); it supplies the ssh destination, the jar path on the host and
the systemd unit. <local-jar> is the freshly built fat jar.

Options:
  --user <name>          service user on the host (default hohenheim)
  --prefix <dir>         install root (default: the jar's own directory)
  --db <path>            sqlite control plane (default <prefix>/hohenheim.db)
  --health-url <url>     probed after every restart
                         (default http://127.0.0.1:3000/api/health)
  --health-timeout <s>   give up after this many seconds (polled every 2s); on
                         give-up after the swap the lane ROLLS BACK by itself
                         (jar, settings and database). Default: derived from
                         the rehearsal's wall time, 2 x rehearsal + 120 (600
                         when unmeasured; 120 for a rollback, which migrates nothing)
  --preflight <dir>      preflight directory on the host
                         (default /root/hohenheim-preflight-<stamp>)
  --java <path>          local java used for the stamp check (default java)
  --upload-streams <n>   send the jar over <n> connections at once (default 1, at
                         most 64): it is cut into <n> parts, joined on the host and
                         verified by its sha256 as always. For a path that loses
                         packets, where one connection crawls
  --despite-busy "<why>" go on although the target's own database names a backup or
                         database dump being sent, an app being copied or a release
                         under way, or could not be asked; the reason is said again
                         in the runbook entry. Without it the lane refuses, before
                         the upload and again right before the swap. A rollback
                         never asks
  --dry-run              print the plan, execute nothing
  --rollback             swap <preflight>/rollback.jar and settings back in and,
                         when the deploy it undoes reached its swap, the database
                         copy taken there (hohenheim.db.at-swap; the newer one is
                         kept aside, never deleted), then restart; refused,
                         with nothing changed, when an app or database server moved
                         its Docker named volumes onto Hohenheim folders since that
                         preflight: the older build would serve it empty
  --rollback-despite-moves
                         roll back all the same (only for an operator who knows
                         what each moved workload will do on the older build)
  --help                 this text

The deployments entry may declare "keepPreflights" (default 2): after a deploy
that ends healthy and current, only that many of the newest
/root/hohenheim-preflight-* backups stay, this deploy's own always among them.

The lane copies back only a SQLite control database. A server whose live database
the jar resolves to PostgreSQL fails the rehearsal, with nothing swapped; deploy it
by hand: pg_dump the control database before the swap, restore that dump on a rollback.

There is deliberately NO flag to skip the second restart: a jar that survives
one restart and not the next is the failure this lane exists to catch.
USAGE
}

# --- argument parsing -------------------------------------------------------

positional=()
while [ $# -gt 0 ]; do
    case "$1" in
        --user) SERVICE_USER="${2:-}"; shift 2 ;;
        --prefix) PREFIX="${2:-}"; shift 2 ;;
        --db) DB_PATH="${2:-}"; shift 2 ;;
        --health-url) HEALTH_URL="${2:-}"; shift 2 ;;
        --health-timeout) HEALTH_TIMEOUT="${2:-}"; HEALTH_TIMEOUT_EXPLICIT="yes"; shift 2 ;;
        --preflight) PREFLIGHT_DIR="${2:-}"; shift 2 ;;
        --java) JAVA_BIN="${2:-}"; shift 2 ;;
        --upload-streams) UPLOAD_STREAMS="${2:-}"; shift 2 ;;
        --rollback) MODE="rollback"; shift ;;
        --rollback-despite-moves) ROLLBACK_DESPITE_MOVES="yes"; shift ;;
        --despite-busy)
            case "${2:-}" in ''|-*) fail "--despite-busy takes the reason, in words: --despite-busy \"<why>\"" ;; esac
            DESPITE_BUSY="$2"; shift 2 ;;
        --dry-run) DRY_RUN="yes"; shift ;;
        --help|-h) usage; exit 0 ;;
        -*) fail "Unknown option: $1 (--help for usage)" ;;
        *) positional+=("$1"); shift ;;
    esac
done

TARGET="${positional[0]:-}"
LOCAL_JAR="${positional[1]:-}"

[ -n "$TARGET" ] || fail "name a deployment target (--help for usage)"
case "$HEALTH_TIMEOUT" in
    ''|*[!0-9]*) fail "--health-timeout takes whole seconds, got '$HEALTH_TIMEOUT'" ;;
esac
case "$UPLOAD_STREAMS" in
    ''|*[!0-9]*) fail "--upload-streams takes a whole number, got '$UPLOAD_STREAMS'" ;;
esac
[ "$UPLOAD_STREAMS" -ge 1 ] && [ "$UPLOAD_STREAMS" -le 64 ] \
    || fail "--upload-streams takes 1 to 64, got '$UPLOAD_STREAMS'"

if [ "$MODE" = "deploy" ]; then
    [ -n "$LOCAL_JAR" ] || fail "name the local jar to deploy (--help for usage)"
    [ -f "$LOCAL_JAR" ] || fail "No such jar: $LOCAL_JAR"
else
    [ -n "$PREFLIGHT_DIR" ] || fail "--rollback needs --preflight <dir> (where rollback.jar lives)"
fi

# --- the deployments config -------------------------------------------------

# Reads one target out of the zenit-dev config, repo declaration overlaid on the
# global one -- the same merge lib/deployed.js performs, so both tools can never
# disagree about which host a name means.
read_target() {
    python3 - "$CONFIG_PATH" "$REPO_CONFIG" "$TARGET" "$DEFAULT_KEEP_PREFLIGHTS" <<'PY'
import json, sys

def deployments(path):
    try:
        with open(path) as handle:
            parsed = json.load(handle)
    except Exception:
        return {}
    got = parsed.get('deployments') if isinstance(parsed, dict) else None
    return got if isinstance(got, dict) else {}

merged = {}
merged.update(deployments(sys.argv[1]))
merged.update(deployments(sys.argv[2]))
name = sys.argv[3]
spec = merged.get(name)
if not isinstance(spec, dict):
    known = ', '.join(sorted(merged)) or '(none configured)'
    sys.exit('unknown deployment target "%s" (known: %s)' % (name, known))
ssh = spec.get('ssh')
jar = spec.get('jar')
service = spec.get('service') or ''
if not isinstance(ssh, str) or not ssh:
    sys.exit('deployment "%s" declares no ssh (user@host)' % name)
if not isinstance(jar, str) or not jar.startswith('/'):
    sys.exit('deployment "%s" must declare an absolute jar path on the host' % name)
keep = spec.get('keepPreflights', int(sys.argv[4]))
if isinstance(keep, bool) or not isinstance(keep, int) or keep < 1:
    sys.exit('deployment "%s": keepPreflights must be a whole number of at least 1, got %r' % (name, keep))
print(ssh)
print(jar)
print(service)
print(keep)
PY
}

TARGET_FACTS="$(read_target 2>&1)" || fail "$TARGET_FACTS"
SSH_TARGET="$(printf '%s\n' "$TARGET_FACTS" | sed -n 1p)"
REMOTE_JAR="$(printf '%s\n' "$TARGET_FACTS" | sed -n 2p)"
SERVICE="$(printf '%s\n' "$TARGET_FACTS" | sed -n 3p)"
KEEP_PREFLIGHTS="$(printf '%s\n' "$TARGET_FACTS" | sed -n 4p)"
[ -n "$SERVICE" ] || fail "deployment \"$TARGET\" declares no systemd service; this lane restarts one"

[ -n "$PREFIX" ] || PREFIX="$(dirname "$REMOTE_JAR")"
[ -n "$DB_PATH" ] || DB_PATH="$PREFIX/hohenheim.db"
[ -n "$PREFLIGHT_DIR" ] || PREFLIGHT_DIR="$PREFLIGHT_ROOT/$PREFLIGHT_PREFIX$STAMP"
PREFLIGHT_DIR="${PREFLIGHT_DIR%/}"
[ -n "$REHEARSE_DIR" ] || REHEARSE_DIR="/opt/hohenheim-rehearse-$STAMP"
SETTINGS_DIR="$PREFIX/settings"
KEYRING="$SETTINGS_DIR/field-encryption.keys"
STAGED_JAR="hohenheim-deploy-$STAMP.jar"
ROLLBACK_JAR="$PREFLIGHT_DIR/rollback.jar"

# Starfleet is root@; kuifje and robbedoes are debian@ with NOPASSWD sudo. The
# whole lane goes through this one prefix, so a box's ssh identity is the only
# thing that decides it.
case "$SSH_TARGET" in
    root@*) SUDO="" ;;
    *) SUDO="sudo -n" ;;
esac
# Running a command AS the service user is a second, separate need: root has no
# sudo prefix but still cannot spell `-u` on its own (the first starfleet run died
# on exactly that), so root drops to the user through runuser.
if [ -z "$SUDO" ]; then
    RUN_AS="runuser -u '$SERVICE_USER' --"
else
    RUN_AS="$SUDO -u '$SERVICE_USER'"
fi

# Remote sh lines setting JAVA and JVM_OPTS to the service unit's java and its JAVA_TOOL_OPTIONS (heap, metaspace, GC,
# tmpdir), read the way the unit declares them: systemctl show quotes an assignment holding spaces, which xargs
# unquotes. Every JVM the lane starts on the host as the service would (the rehearsal, the helper's ask) uses them.
SERVICE_JVM="JAVA=\$($SUDO systemctl show '$SERVICE' -p ExecStart --value 2>/dev/null | sed -n 's/.*path=\\([^ ;]*\\).*/\\1/p')
[ -x \"\$JAVA\" ] || JAVA=\$(command -v java)
JVM_OPTS=\$($SUDO systemctl show '$SERVICE' -p Environment --value 2>/dev/null | xargs -n1 printf '%s\\n' | sed -n 's/^JAVA_TOOL_OPTIONS=//p' | tail -n 1)"

[ "$HEALTH_TIMEOUT" -gt 0 ] || fail "--health-timeout must be greater than zero"

# --- remote plumbing --------------------------------------------------------

# Runs a POSIX sh script on the host; the boxes' remote shell is sh, so nothing
# here may be a bashism.
remote() {
    if [ "$DRY_RUN" = "yes" ]; then
        # To stderr: most call sites capture stdout, and a plan nobody sees is
        # not a plan.
        printf '   PLAN: ssh %s <<sh\n%s\n   sh\n' "$SSH_TARGET" "$1" >&2
        return 0
    fi
    ssh -o BatchMode=yes -o ConnectTimeout=15 "$SSH_TARGET" "$1"
}

# The output of one @@-delimited section of a remote report.
section() {
    printf '%s\n' "$1" | awk -v want="@@$2" '
        $0 == want { grab = 1; next }
        /^@@/ { grab = 0 }
        grab { print }'
}

# One argument as a single-quoted sh word.
sh_quote() {
    printf "'%s'" "$(printf '%s' "$1" | sed "s/'/'\\\\''/g")"
}

# Removes this lane's uploaded jar, its upload parts and rehearsal copy; a preflight backup is never scratch.
remove_scratch() {
    remote "$SUDO rm -rf '$REHEARSE_DIR'; rm -f '$STAGED_JAR' '$STAGED_JAR'.part.*"
}

# Uploads the jar over --upload-streams connections: cut into that many parts, each sent on its own connection,
# joined on the host one part at a time (so the host never holds the jar twice) and judged whole by the sha256
# check that follows. The starts are a second apart: sshd drops connections past its MaxStartups of 10 that have
# not signed in yet.
upload_in_parts() {
    local part pid pids="" failed="no"
    UPLOAD_PARTS="$(mktemp -d)" || fail "could not make a directory for the upload parts"
    split -n "$UPLOAD_STREAMS" -d -a 3 "$LOCAL_JAR" "$UPLOAD_PARTS/$STAGED_JAR.part." \
        || fail "could not cut the jar into $UPLOAD_STREAMS parts"
    for part in "$UPLOAD_PARTS"/*; do
        scp -q -o BatchMode=yes "$part" "$SSH_TARGET:$(basename "$part")" &
        pids="$pids $!"
        sleep 1
    done
    for pid in $pids; do
        wait "$pid" || failed="yes"
    done
    rm -rf "$UPLOAD_PARTS"
    UPLOAD_PARTS=""
    [ "$failed" = "no" ] || fail "upload failed: a part did not arrive"
    remote "set -e
echo '@@join'
: > '$STAGED_JAR'
for part in '$STAGED_JAR'.part.*; do
  cat \"\$part\" >> '$STAGED_JAR'
  rm -f \"\$part\"
done" > /dev/null || fail "could not join the uploaded parts on the host"
}

# Removes the lane's scratch once and says so; a removal that fails is a warning naming what to remove by hand.
remove_staged_copies() {
    [ "$SCRATCH_REMOVED" = "no" ] || return 0
    if [ "$DRY_RUN" = "yes" ]; then
        remove_scratch
        return 0
    fi
    if remove_scratch > /dev/null 2>&1; then
        SCRATCH_REMOVED="yes"
        info "removed the staged copies: $REHEARSE_DIR and ~/$STAGED_JAR"
    else
        warn "could not remove the staged copies $REHEARSE_DIR and ~/$STAGED_JAR; remove them by hand"
    fi
}

# On every way out, success or failure: removes the lane's scratch and says what stays on the host and why.
# AIDEV-NOTE: until 2026-12-17 only a lane refused BEFORE its swap removed its scratch, so a lane that ended failed
# after it (Gobelijn 04:40: step 11 read a newer push) left /opt/hohenheim-rehearse-<stamp> behind, a byte copy of
# the database, the settings and the jar. Nothing past the swap reads it: the swap installs the jar out of it, and a
# rollback reads only the preflight backup, which is never scratch and is never removed here.
clean_lane() {
    local rc=$?
    [ -z "$UPLOAD_PARTS" ] || rm -rf "$UPLOAD_PARTS"
    [ "$DRY_RUN" = "no" ] && [ "$SCRATCH_PLACED" = "yes" ] || return 0
    remove_staged_copies
    [ "$PREFLIGHT_PLACED" = "yes" ] || return 0
    if [ "$rc" -eq 0 ]; then
        info "left on the host: $PREFLIGHT_DIR, this deploy's backup and its way back, kept among the newest"
        info "$KEEP_PREFLIGHTS preflights"
    elif [ "$ROLLED_BACK" = "yes" ]; then
        info "left on the host: $PREFLIGHT_DIR, the backup this lane rolled back to; what the newer jar left is kept"
        info "aside, as the rollback said"
    elif [ "$SWAP_BEGUN" = "yes" ]; then
        info "left on the host: $PREFLIGHT_DIR, the jar, settings and database from before this deploy, its way back:"
        info "tools/deploy-host.sh --rollback $TARGET --preflight $PREFLIGHT_DIR"
    else
        info "left on the host: $PREFLIGHT_DIR, this lane's backup (nothing was swapped), pruned by a later healthy deploy"
    fi
}
trap clean_lane EXIT

# Judges a space report against what the lane is about to write, per filesystem:
# two database copies, the settings and the old jar into the preflight; a database
# copy, the settings and the new jar into the rehearsal; the uploaded jar; the new
# jar staged beside the live one; plus the headroom on each. Prints one ok/short line
# per filesystem.
# @return 1 when a filesystem lacks room, 2 when the report is unreadable
judge_space() {
    python3 - "$1" "$JAR_SIZE" "$SPACE_HEADROOM_MB" <<'PY'
import sys

report, new_jar, headroom = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]) * 1024 * 1024
sizes, places = {}, {}
for line in report.splitlines():
    parts = line.split()
    if len(parts) == 2 and parts[0] in ('db', 'wal', 'settings', 'oldjar') and parts[1].isdigit():
        sizes[parts[0]] = int(parts[1]) * (1024 if parts[0] == 'settings' else 1)
    elif len(parts) >= 8 and parts[0] == 'df' and parts[5].isdigit():
        # df -Pk columns: filesystem, 1024-blocks, used, available, capacity, mounted on.
        places[parts[1]] = (' '.join(parts[7:]), int(parts[5]) * 1024)

missing = [k for k in ('db', 'wal', 'settings', 'oldjar') if k not in sizes] \
    + [k for k in ('preflight', 'rehearse', 'staging', 'install') if k not in places]
if missing:
    print('the space report lacks: %s' % ', '.join(missing))
    sys.exit(2)

db = sizes['db'] + sizes['wal']
writes = {
    'preflight': [('preflight databases', 2 * db), ('preflight settings', sizes['settings']),
                  ('rollback jar', sizes['oldjar'])],
    'rehearse': [('rehearsal database', db), ('rehearsal settings', sizes['settings']), ('rehearsal jar', new_jar)],
    'staging': [('uploaded jar', new_jar)],
    'install': [('new jar beside the live one', new_jar)],
}
mounts = {}
for place, parts in writes.items():
    mount, free = places[place]
    entry = mounts.setdefault(mount, {'free': free, 'need': headroom, 'parts': []})
    entry['need'] += sum(size for _, size in parts)
    entry['parts'] += [label for label, _ in parts]

def human(n):
    return '%.1f GB' % (n / 1024 ** 3) if n >= 1024 ** 3 else '%.0f MB' % (n / 1024 ** 2)

short = False
for mount, entry in mounts.items():
    lacking = entry['free'] < entry['need']
    short = short or lacking
    print('%s %s: %s free, %s needed (%s, %s headroom)' % ('short' if lacking else 'ok', mount,
        human(entry['free']), human(entry['need']), ', '.join(entry['parts']), human(headroom)))
sys.exit(1 if short else 0)
PY
}

deployed_json() {
    if [ "$DRY_RUN" = "yes" ]; then
        printf '   PLAN: %s deployed %s --json\n' "$ZENIT_DEV" "$TARGET" >&2
        return 0
    fi
    "$ZENIT_DEV" deployed "$TARGET" --json
}

# Prints the per-repo verdicts of a `deployed --json` report and exits non-zero
# when it is not the finished state: hohenheim itself current, no restart pending,
# and no repo diverged/deployed-ahead/unknown/undiffable/inconsistent. Verdicts
# compare the host against the PUSHED head each checkout tracks, so a local
# checkout that lags its remote or holds unpushed commits never refuses; its
# unpushed commits are a warning (no deploy of pushed heads can carry them).
# $2 is the phase, before or after the swap; $3, after it, is the jar's --build-info.
# AFTER the swap the lane judges what IT deployed: every repo's running stamp must be
# the jar's, no more and no fewer. Where the host runs the jar's commit, how that commit
# stands to its origin is said and never judged: pushed-ahead is a push made after the
# build fetched it, which the next deploy ships; the rest is a history rewritten since,
# or a clone here that cannot tell.
# AIDEV-NOTE: BEFORE the swap the stamps are the OLD jar's, so pushed-ahead there
# says nothing about this build; reading it as "pushed after this build" flagged
# every repo the deploy was about to ship (daystrom/starfleet, 2026-10-13).
# AIDEV-NOTE: until 2026-12-17 hohenheim's own pushed-ahead failed the lane after the
# swap, though the host ran exactly the jar it was given (Gobelijn, 04:40); until
# 2026-12-29 a rewritten history ("diverged") did, on six live servers in one evening.
judge_deployed() {
    python3 - "$1" "$2" "${3:-}" <<'PY'
import json, re, sys
report = json.loads(sys.argv[1])
phase = sys.argv[2]
if phase not in ('before', 'after'):
    print('judge_deployed: unknown phase %r' % phase)
    sys.exit(2)
# What this lane deployed: per repo, the short sha of the jar's clean --build-info row.
deployed = {}
for line in sys.argv[3].splitlines():
    match = re.match(r'(\S+) ([0-9a-f]{8}) .*\bclean\b', line)
    if match:
        deployed[match.group(1)] = match.group(2)
service = report.get('service') or {}
print('   verdict: %s   jar %s' % (report.get('verdict'), (report.get('jar') or {}).get('path')))
bad = []
pending = []
unpushed = []
elsewhere = []
running = {}
for repo in report.get('repos') or []:
    verdict = repo.get('verdict')
    name = repo.get('repo')
    running[name] = (repo.get('sha') or repo.get('shortSha') or '')[:8]
    print('   %-22s %s %s' % (name, verdict, repo.get('shortSha') or ''))
    count = (repo.get('local') or {}).get('unpushed') or 0
    if count:
        unpushed.append('%s (%d)' % (name, count))
    if verdict == 'current':
        continue
    # Only the verdicts that say how a commit stands to its origin: a dirty stamp, or one mixed from several builds, is
    # not the clean one the jar names whatever its first sha, and a verdict not known here is judged.
    ours = phase == 'after' and deployed.get(name) == running[name] and verdict in (
        'pushed-ahead', 'diverged', 'deployed-ahead', 'unknown-commit', 'no-upstream', 'unknown-repo')
    if verdict == 'pushed-ahead' and (name != 'hohenheim' or ours):
        pending.append(name)
        continue
    if ours:
        elsewhere.append('%s (%s%s)' % (name, verdict, ': ' + repo['note'] if repo.get('note') else ''))
        continue
    bad.append('%s=%s' % (name, verdict))
if phase == 'after':
    if not deployed:
        bad.append('the jar this lane deployed names no clean stamp to hold the host to')
    for name, sha in sorted(deployed.items()):
        if running.get(name) != sha:
            bad.append('%s runs %s, this lane deployed %s' % (name, running.get(name) or 'no stamp', sha))
    for name in sorted(set(running) - set(deployed)) if deployed else []:
        bad.append('%s runs there and is not in the jar this lane deployed' % name)
if unpushed:
    print('   WARNING: local checkouts hold unpushed commits that no deploy of the pushed heads carries: '
          + ', '.join(unpushed))
if pending and phase == 'after':
    print('   NOTE: the host runs exactly this build; these repos were pushed after it fetched them (the next deploy '
          'ships them): ' + ', '.join(pending))
elif pending:
    print('   the host lacks pushed commits of upstream repos (the deploy is pending): ' + ', '.join(pending))
if elsewhere:
    print('   NOTE: the host runs the commit this lane deployed; how it stands to its origin, said and not judged: '
          + ', '.join(elsewhere))
if service.get('restartPending'):
    bad.append('RESTART PENDING (the jar on disk is newer than the running process)')
for problem in report.get('problems') or []:
    print('   problem: %s' % problem)
    bad.append(problem)
if bad:
    print('NOT-FINISHED: ' + '; '.join(bad))
    sys.exit(1)
PY
}

# Refuses while the target works at something its restart would cut off, naming it; --despite-busy goes on, saying so.
# Asked before the upload, where a refusal costs nothing, and again right before the swap, minutes later.
# AIDEV-NOTE: a backup or dump being sent refuses too, though a backup survives five minutes without its STORAGE
# (UploadLedger): here the restart ends the SENDER, since a Hohenheim sends its own artifacts itself, so what was sent
# is lost and the backup is made anew. Only Borg's goes on, in a helper the next process follows, and is only said.
# A row a killed process left "uploading" reads busy as well; its last write is said, and a person judges it.
# AIDEV-NOTE: Kumulus was restarted while Merlina's backup was read back through its proxy (2026-12-29 05:44). What
# another server sends through an address served here stands in THAT server's database, so every answer says so.
# AIDEV-NOTE: the words 'uploading', 'capturing', 'hohenheim:borg' and the columns are the models';
# DeployBusyCheckDriftTest holds them here.
# @param $1 when, as the refusal says it: what was changed so far
refuse_busy() {
    local report="" busy="" goes_on="" written="strftime('%Y-%m-%d %H:%M UTC', x.updated_at / 1000, 'unixepoch')"
    written="coalesce(case typeof(x.updated_at) when 'integer' then $written
 else strftime('%Y-%m-%d %H:%M UTC', x.updated_at) end, 'at an unknown moment')"
    report="$(remote "echo '@@busy'
$SUDO sqlite3 -readonly -cmd '.timeout 10000' '$DB_PATH' \"
SELECT CASE WHEN t.kind = 'hohenheim:borg' THEN 'goes-on ' ELSE 'busy ' END || 'backup ' || x.id || ' of '
 || coalesce(replace(n.name, char(10), ' '), 'an app that is gone') || ' is being sent, last written ' || $written
 FROM instance_backups AS x LEFT JOIN instances AS n ON n.id = x.instance_id
 LEFT JOIN backup_targets AS t ON t.id = x.target_id WHERE x.status = 'uploading'
UNION ALL SELECT CASE WHEN t.kind = 'hohenheim:borg' THEN 'goes-on ' ELSE 'busy ' END || 'dump ' || x.id
 || ' of database ' || coalesce(replace(x.database_name, char(10), ' '), 'without a name')
 || ' is being sent, last written ' || $written
 FROM database_dumps AS x LEFT JOIN backup_targets AS t ON t.id = x.target_id WHERE x.status = 'uploading'
UNION ALL SELECT 'busy app ' || x.id || ' (' || coalesce(replace(x.name, char(10), ' '), 'without a name')
 || ') is being copied, last written ' || $written
 FROM instances AS x WHERE x.status = 'capturing' AND x.deleted_at IS NULL
UNION ALL SELECT 'busy release ' || x.id || ' has not finished, last written ' || $written
 FROM release_operations AS x WHERE x.finished_at IS NULL;\" && echo '@@asked'")" || report=""
    [ "$DRY_RUN" = "no" ] || return 0
    if printf '%s\n' "$report" | /usr/bin/grep -qx '@@asked'; then
        busy="$(section "$report" busy | sed -n 's/^busy //p')"
        goes_on="$(section "$report" busy | sed -n 's/^goes-on //p')"
        [ -z "$goes_on" ] || printf '%s\n' "$goes_on" | sed 's/^/   goes on by itself through the restart: /'
    else
        busy="whether it is busy is UNKNOWN: its database $DB_PATH could not be asked"
    fi
    info "asked of $TARGET's own database only: what another server sends through an address served here is not in it"
    if [ -z "$busy" ]; then
        info "nothing there that the restart would cut off: no backup, dump, copy of an app or release"
        return 0
    fi
    printf '%s\n' "$busy" | sed 's/^/   BUSY: /'
    [ -n "$DESPITE_BUSY" ] || fail "$TARGET is busy: $(printf '%s\n' "$busy" | paste -sd ';' - | sed 's/;/; /g'). $1.
   Wait until it is done, or go on with a reason: tools/deploy-host.sh $TARGET $LOCAL_JAR --despite-busy \"<why>\""
    warn "going on although $TARGET is busy, because: $DESPITE_BUSY"
    WENT_ON="$WENT_ON
Went on although busy (${1,}; $(printf '%s\n' "$busy" | paste -sd ';' - | sed 's/;/; /g')): $DESPITE_BUSY"
}
# What the runbook entry says of a deploy that went on although the target was busy.
WENT_ON=""

printf 'Hohenheim deploy lane%s\n' "$([ "$DRY_RUN" = yes ] && printf ' (dry run)' || true)"
info "target=$TARGET ssh=$SSH_TARGET service=$SERVICE"
info "jar=$REMOTE_JAR prefix=$PREFIX db=$DB_PATH user=$SERVICE_USER"
if [ "$HEALTH_TIMEOUT_EXPLICIT" = "yes" ]; then
    info "preflight=$PREFLIGHT_DIR health=$HEALTH_URL (up to ${HEALTH_TIMEOUT}s, --health-timeout)"
else
    info "preflight=$PREFLIGHT_DIR health=$HEALTH_URL (budget derived from the step 5 rehearsal)"
fi
[ -n "$SUDO" ] && info "privilege: $SUDO (the ssh user is not root)" || info "privilege: none needed (root over ssh)"

probe_health() {
    remote "i=0
deadline=\$((\$(date +%s) + $HEALTH_TIMEOUT))
while :; do
  remaining=\$((deadline - \$(date +%s)))
  [ \$remaining -gt 0 ] || break
  request_timeout=2
  [ \$remaining -ge 2 ] || request_timeout=\$remaining
  code=\$(curl --connect-timeout 2 --max-time \"\$request_timeout\" -s -o /dev/null -w '%{http_code}' '$HEALTH_URL' 2>/dev/null || true)
  echo \"try \$i: \$code\"
  if [ \"\$code\" = 200 ]; then echo '@@healthy'; exit 0; fi
  i=\$((i+1))
  remaining=\$((deadline - \$(date +%s)))
  [ \$remaining -gt 0 ] || break
  pause=2
  [ \$remaining -ge 2 ] || pause=\$remaining
  sleep \$pause
done
echo '@@unhealthy'
$SUDO journalctl -u '$SERVICE' -n 40 --no-pager 2>&1 | tail -40"
}

# How many times a health ask whose connection failed is asked again before the lane says it could not ask.
HEALTH_ASKS="3"

# Asks the host whether the service answers (probe_health), asking again when the connection failed; sets HEALTH to
# what the last ask printed and HEALTH_VERDICT to healthy, unhealthy (asked, never 200) or unreachable (no ask came
# back whole). A dry run asks once, for the plan.
# AIDEV-NOTE: a dropped ssh used to read as unhealthy; now that unhealthy rolls back by itself, that would roll a
# healthy jar back. Only a probe that reported its own end (@@healthy or @@unhealthy) is a verdict.
ask_health() {
    local asked=1
    HEALTH_VERDICT="unreachable"
    while :; do
        HEALTH="$(probe_health || true)"
        [ "$DRY_RUN" = "no" ] || return 0
        if printf '%s\n' "$HEALTH" | /usr/bin/grep -qx '@@healthy'; then HEALTH_VERDICT="healthy"; return 0; fi
        if printf '%s\n' "$HEALTH" | /usr/bin/grep -qx '@@unhealthy'; then HEALTH_VERDICT="unhealthy"; return 0; fi
        [ "$asked" -lt "$HEALTH_ASKS" ] || return 0
        warn "could not ask $SSH_TARGET for its health (the connection failed, ask $asked of $HEALTH_ASKS); asking again"
        asked=$((asked + 1))
        sleep 2
    done
}

# --- rollback ---------------------------------------------------------------

# --- rollback ---------------------------------------------------------------

# The database copy a deploy takes at its swap; it exists exactly when the deploy reached the swap.
AT_SWAP="$PREFLIGHT_DIR/hohenheim.db.at-swap"
# Where a rollback keeps the database it replaces (with its -wal, -shm and -journal under the same name plus suffix).
KEPT_DB="$DB_PATH.rolled-back-$STAMP"
# What a rollback stages beside the live files before it stops the service, and where it keeps the newer settings.
DB_STAGED="$DB_PATH.restoring-$STAMP"
SETTINGS_STAGED="$SETTINGS_DIR.rollingback-$STAMP"
SETTINGS_KEPT="$SETTINGS_DIR.rolled-back-$STAMP"
JAR_STAGED="$PREFIX/hohenheim-server.jar.rollingback-$STAMP"

# Says, in words, what is in place when a rollback stopped midway at phase $1 (the remote script's phases).
left_stopped_state() {
    case "$1" in
        settings-aside) printf 'NO settings directory is in place: the newer one is at %s, the older one staged at %s; the newer database and jar are still in place' \
            "$SETTINGS_KEPT" "$SETTINGS_STAGED" ;;
        settings) printf 'the older settings are in place; the newer database and jar are still in place (the older jar staged at %s, a database copy, if any, at %s)' \
            "$JAR_STAGED" "$DB_STAGED" ;;
        database-aside) printf 'the older settings are in place; NO database is in place: the newer one is (partly) at %s*, the copy taken at the swap staged at %s; the newer jar is still in place, the older one staged at %s' \
            "$KEPT_DB" "$DB_STAGED" "$JAR_STAGED" ;;
        database) printf 'the older settings and database are in place (the newer database at %s*); the newer jar is still in place, the older one staged at %s' \
            "$KEPT_DB" "$JAR_STAGED" ;;
        *) printf 'an unknown phase "%s"' "$1" ;;
    esac
}

# Puts $ROLLBACK_JAR, the preflight's settings and, when the deploy it undoes reached its swap, the database that
# deploy stopped at back in place, then probes health; fails (exits) on anything short of healthy, deleting nothing.
# @param $1 why: "asked" for --rollback, "never-healthy" or "second-start" for the lane's own rollback after step 7 or 10
# AIDEV-NOTE: the database always comes back with the jar once the swap was reached: the newer jar migrates at boot, the
# older one then refuses that schema (Kuifje 2026-12-06 04:06: a restart loop on "Refused to reconcile an unpublished
# migration ... table certificate_hand_overs exists"), and no ledger comparison can tell, because a block added to the
# OPEN migration keeps its version. The replaced files are kept aside under $KEPT_DB, never deleted.
roll_back() {
    local why="$1" still="" outcome="" phase=""
    if [ "$why" != "asked" ]; then
        still="$SERVICE still runs the NEW build ($REMOTE_JAR), which did not answer; nothing was rolled back. "
    fi
    # A workload moved onto Hohenheim folders since the preflight is one the older build cannot serve: its database
    # copy still says named volume, so its next deploy there mounts a new, empty one while the files sit in the folder
    # (R14). The moved ones are those whose settings named a named volume in the preflight's database copy taken at the
    # swap (hohenheim.db.at-swap, the state the older build left; hohenheim.db.pre where the lane stopped before its
    # swap) and no longer do: only a move (or a restore of a backup made before one) takes those keys away.
    # AIDEV-NOTE: the two keys are NamedVolumeSettings.KEY and DatabaseContainerKind.LEGACY_DATA_VOLUME, the settings
    # a move takes away (InstanceKindHandler.withoutNamedVolumes); InstanceKindNamedVolumesDriftTest holds them here.
    step "Rollback check: what moved onto Hohenheim folders since $PREFLIGHT_DIR"
    MOVED_REPORT="$(remote "set -e
pre='$AT_SWAP'
$SUDO test -f \"\$pre\" || pre='$PREFLIGHT_DIR/hohenheim.db.pre'
$SUDO test -f \"\$pre\"
echo '@@moved'
$SUDO sqlite3 -readonly '$DB_PATH' \"ATTACH DATABASE '\$pre' AS pre; SELECT n.id || ' ' || coalesce(n.name, '')
 FROM main.instances AS n JOIN pre.instances AS p ON p.id = n.id WHERE n.deleted_at IS NULL
 AND (json_type(p.settings, '\$.volumes') IS NOT NULL OR json_type(p.settings, '\$.data_volume') IS NOT NULL)
 AND json_type(n.settings, '\$.volumes') IS NULL AND json_type(n.settings, '\$.data_volume') IS NULL
 ORDER BY n.id;\"
echo '@@earlier'
$SUDO cat '$PREFLIGHT_DIR/rollbacks' 2>/dev/null || true
echo '@@end'")" \
        || fail "could not read what moved since $PREFLIGHT_DIR (its database copy and $DB_PATH); nothing was changed.
   ${still}Retry: tools/deploy-host.sh --rollback $TARGET --preflight $PREFLIGHT_DIR"
    MOVED="$(section "$MOVED_REPORT" moved)"
    if [ -z "$MOVED" ]; then
        info "nothing moved onto Hohenheim folders since the preflight"
    elif [ "$ROLLBACK_DESPITE_MOVES" = "yes" ]; then
        warn "rolling back despite these moves (--rollback-despite-moves); the older build serves them empty:"
        printf '%s\n' "$MOVED" | sed 's/^/     instance /'
    elif [ -n "$still" ]; then
        fail "since $PREFLIGHT_DIR these apps and database servers moved their Docker named volumes onto Hohenheim folders:
$(printf '%s\n' "$MOVED" | sed 's/^/     instance /')
   The build in $ROLLBACK_JAR would serve them empty. ${still}
   Either deploy a fixed build, or roll back all the same, knowing what each one will do:
   tools/deploy-host.sh --rollback $TARGET --preflight $PREFLIGHT_DIR --rollback-despite-moves"
    else
        fail "since $PREFLIGHT_DIR these apps and database servers moved their Docker named volumes onto Hohenheim folders:
$(printf '%s\n' "$MOVED" | sed 's/^/     instance /')
   The build in $ROLLBACK_JAR keeps their data on named volumes: its next deploy of each mounts a new, empty one,
   so it serves them empty while their files sit in their folders. Nothing was changed. The way back is forward:
   fix and deploy the newer build. Only an operator who knows what each one will do: --rollback-despite-moves"
    fi
    EARLIER="$(section "$MOVED_REPORT" earlier | /usr/bin/grep . || true)"
    if [ -n "$EARLIER" ]; then
        warn "this is rollback $(( $(printf '%s\n' "$EARLIER" | wc -l) + 1 )) from $PREFLIGHT_DIR (earlier: $(printf '%s\n' \
            "$EARLIER" | paste -sd ' ' -)): the database it puts aside is the one an earlier rollback restored, with what the older jar wrote since"
    fi
    step "Rollback: $ROLLBACK_JAR -> $REMOTE_JAR"
    # Everything is staged beside the live files while the service still runs: the at-swap copy (checked, with the
    # live file's owner and mode), the older settings and the older jar. A failure there changes nothing. The stopped
    # window is renames only, each step recorded in `phase`: the exit trap starts the service only on a consistent
    # state (nothing moved yet, or everything in place) and otherwise leaves it STOPPED and names the phase, so the
    # older jar never starts on the newer database or on none. The window ignores HUP, INT, TERM and PIPE and writes
    # its report to a file it prints at the end, so a dropped connection never stops it halfway; immutable=1 reads the
    # quiet copy without creating a -wal or -shm beside it.
    RC=0
    OUT="$(remote "set -e
log=\$(mktemp)
exec 3>&1 >\"\$log\" 2>&1
phase=staging
finish() {
  rc=\$?
  set +e
  trap '' 0
  case \"\$phase\" in
    staging) echo \"@@unchanged \$rc\" ;;
    stopped) $SUDO systemctl start '$SERVICE'; echo \"@@unchanged-restarted \$rc\" ;;
    done) $SUDO systemctl start '$SERVICE'; echo \"@@start \$?\" ;;
    *) echo \"@@left-stopped \$phase\" ;;
  esac
  cat \"\$log\" >&3 && rm -f \"\$log\"
  [ \"\$phase\" != done ] || exit 0
  [ \"\$rc\" -ne 0 ] || rc=1
  exit \"\$rc\"
}
trap finish 0
trap '' HUP INT TERM PIPE
for taken in '$KEPT_DB' '$SETTINGS_KEPT' '$SETTINGS_STAGED' '$DB_STAGED' '$JAR_STAGED'; do
  if $SUDO test -e \"\$taken\"; then echo \"@@taken \$taken\"; exit 3; fi
done
$SUDO test -f '$ROLLBACK_JAR' || { echo '@@missing'; exit 3; }
$SUDO test -d '$PREFLIGHT_DIR/settings' || { echo '@@missing'; exit 3; }
restore=no
if $SUDO test -f '$AT_SWAP'; then
  restore=yes
  echo \"@@swapped-at \$($SUDO stat -c %y '$AT_SWAP' | cut -d. -f1)\"
  $SUDO cp '$AT_SWAP' '$DB_STAGED'
  checked=\$($SUDO sqlite3 'file:$DB_STAGED?immutable=1' 'PRAGMA integrity_check;' 2>&1 || true)
  if [ \"\$checked\" != ok ]; then
    $SUDO rm -f '$DB_STAGED'
    echo \"@@bad-copy \$checked\"
    exit 4
  fi
  if $SUDO test -f '$DB_PATH'; then
    $SUDO chown --reference='$DB_PATH' '$DB_STAGED'
    $SUDO chmod --reference='$DB_PATH' '$DB_STAGED'
  else
    $SUDO chown '$SERVICE_USER:$SERVICE_USER' '$DB_STAGED'
    $SUDO chmod 0640 '$DB_STAGED'
  fi
fi
$SUDO cp -a '$PREFLIGHT_DIR/settings' '$SETTINGS_STAGED'
$SUDO install -o '$SERVICE_USER' -g '$SERVICE_USER' -m 0644 '$ROLLBACK_JAR' '$JAR_STAGED'
$SUDO systemctl stop '$SERVICE'
phase=stopped
$SUDO mv -T '$SETTINGS_DIR' '$SETTINGS_KEPT'
phase=settings-aside
$SUDO mv -T '$SETTINGS_STAGED' '$SETTINGS_DIR'
phase=settings
echo '@@settings restored from $PREFLIGHT_DIR/settings; the newer layout is kept at $SETTINGS_KEPT'
if [ \"\$restore\" = yes ]; then
  for part in '' -wal -shm -journal; do
    if $SUDO test -e '$DB_PATH'\"\$part\"; then
      $SUDO mv -T '$DB_PATH'\"\$part\" '$KEPT_DB'\"\$part\"
      phase=database-aside
      echo \"@@kept $KEPT_DB\$part\"
    fi
  done
  phase=database-aside
  $SUDO mv -T '$DB_STAGED' '$DB_PATH'
  phase=database
  echo '@@restored'
else
  echo '@@not-swapped'
fi
$SUDO mv -T '$JAR_STAGED' '$REMOTE_JAR'
phase=done
$SUDO rm -f '${REMOTE_JAR%.jar}.jsa' || true
echo '$STAMP' | $SUDO tee -a '$PREFLIGHT_DIR/rollbacks' > /dev/null || true
echo '@@jar'
$SUDO stat -c '%n %s %U:%G %a' '$REMOTE_JAR' || true
$SUDO sha256sum '$REMOTE_JAR' || true")" || RC=$?
    if [ "$DRY_RUN" = "no" ]; then
        # The first marker in this order decides: a refusal's own marker comes before the trap's @@unchanged after it.
        for marker in @@bad-copy @@missing @@taken @@left-stopped @@unchanged-restarted @@unchanged @@start; do
            if printf '%s\n' "$OUT" | /usr/bin/grep -q "^$marker\( \|$\)"; then outcome="$marker"; break; fi
        done
        case "$outcome" in
            @@start) ;;
            @@bad-copy) fail "the database copy $AT_SWAP fails its integrity check ($(printf '%s\n' "$OUT" \
                | sed -n 's/^@@bad-copy //p' | head -n 3 | paste -sd ' ' -)); nothing was changed: $SERVICE runs as it ran. ${still}" ;;
            @@missing) fail "$PREFLIGHT_DIR lacks rollback.jar or settings/; nothing was changed. ${still}" ;;
            @@taken) fail "a name this rollback writes is taken: $(printf '%s\n' "$OUT" | sed -n 's/^@@taken //p');
   nothing was changed. ${still}" ;;
            @@unchanged|@@unchanged-restarted) fail "staging the rollback failed before anything live moved; $SERVICE runs as it
   ran (the newer build). What the host said: $(printf '%s\n' "$OUT" | /usr/bin/grep -v '^@@' | tail -n 3 | paste -sd ' ' -)
   Retry: tools/deploy-host.sh --rollback $TARGET --preflight $PREFLIGHT_DIR" ;;
            @@left-stopped)
                phase="$(printf '%s\n' "$OUT" | sed -n 's/^@@left-stopped //p' | tail -n 1)"
                fail "the rollback stopped midway; $SERVICE is left STOPPED, so it never starts on a mixed state:
   $(left_stopped_state "$phase").
   Finish the renames by hand (older jar, settings and database in place), then: $SUDO systemctl start $SERVICE.
   What the host said: $(printf '%s\n' "$OUT" | /usr/bin/grep -v '^@@' | tail -n 3 | paste -sd ' ' -)" ;;
            *) fail "the connection to $SSH_TARGET failed during the rollback (exit $RC); its report never came back. The
   host goes on with it alone (a dropped connection does not stop it) and keeps its report in a /tmp/tmp.* file.
   Check: $SUDO systemctl status $SERVICE, then $HEALTH_URL" ;;
        esac
        printf '%s\n' "$OUT" | /usr/bin/grep -v -e '^@@kept ' -e '^@@restored$' -e '^@@not-swapped$' \
            -e '^@@swapped-at ' | sed 's/^/   /'
        if printf '%s\n' "$OUT" | /usr/bin/grep -qx '@@restored'; then
            info "database restored from $AT_SWAP, the state the older jar left at the swap ($(printf '%s\n' "$OUT" \
                | sed -n 's/^@@swapped-at //p'))"
            info "the database it replaced is kept aside, nothing deleted: $(printf '%s\n' "$OUT" \
                | sed -n 's/^@@kept //p' | paste -sd ' ' -)"
        else
            info "the deploy stopped before its swap (no $AT_SWAP): no newer jar ever ran on the database, which stays"
        fi
    fi
    # The older jar migrates nothing, so its probe needs only the base budget.
    [ "$HEALTH_TIMEOUT_EXPLICIT" = "yes" ] || HEALTH_TIMEOUT="$HEALTH_TIMEOUT_MIN"
    step "Health probe after the rollback (up to ${HEALTH_TIMEOUT}s, every 2s)"
    ask_health
    if [ "$DRY_RUN" = "no" ]; then
        printf '%s\n' "$HEALTH" | sed 's/^/   /'
        case "$HEALTH_VERDICT" in
            healthy) info "healthy on the older jar" ;;
            unreachable) fail "the rollback is in place, but $SSH_TARGET could not be asked whether $SERVICE answers (the
   connection failed $HEALTH_ASKS times). Check: $SUDO systemctl status $SERVICE, then $HEALTH_URL" ;;
            *) fail "the rollback's health probe never answered 200 within ${HEALTH_TIMEOUT}s. What $SERVICE logged last:
$(section "$HEALTH" unhealthy | tail -n 10 | sed 's/^/     /')
   Everything stays on disk: $PREFLIGHT_DIR (rollback.jar, settings/, the database copies), the newer settings at
   $SETTINGS_KEPT and, when the database was restored, the newer one at $KEPT_DB.
   Inspect $SERVICE before changing anything" ;;
        esac
    fi
    case "$why" in
        never-healthy)
            info "the newer jar never answered healthy; anything it wrote (its migrations and boot included) is in the"
            info "kept-aside database $KEPT_DB, not in the restored one" ;;
        second-start)
            info "the newer jar answered healthy once (step 7): what it wrote between then and its failed second start"
            info "is only in $KEPT_DB" ;;
    esac
    # AIDEV-NOTE: the privileged helper is never taken back: an older Hohenheim asks of it only that it is at least
    # each verb's version (PrivilegedHelper.Verb.since), which a newer helper is, as long as no helper version drops
    # a verb an older Hohenheim still calls.
    info "the privileged helper is left as it is: a newer one does what the older jar asks of it"
}

if [ "$MODE" = "rollback" ]; then
    roll_back asked
    exit 0
fi

# --- 1. the local jar's build stamp -----------------------------------------

step "1. Local build stamp ($LOCAL_JAR)"
JAR_SHA="$(sha256sum "$LOCAL_JAR" | cut -d' ' -f1)"
JAR_SIZE="$(stat -c %s "$LOCAL_JAR")"
info "sha256 $JAR_SHA"
info "size   $JAR_SIZE bytes"

BUILD_INFO="$("$JAVA_BIN" -jar "$LOCAL_JAR" --build-info 2>&1)" \
    || fail "java -jar $LOCAL_JAR --build-info failed:
$BUILD_INFO"
printf '%s\n' "$BUILD_INFO" | sed 's/^/   /'

if printf '%s\n' "$BUILD_INFO" | /usr/bin/grep -q '^unstamped:'; then
    fail "the jar carries no build stamp; a build nobody can identify is never deployed"
fi
if printf '%s\n' "$BUILD_INFO" | /usr/bin/grep -q 'INCONSISTENT'; then
    fail "the jar mixes builds of one repo; rebuild from a single clean worktree"
fi
if printf '%s\n' "$BUILD_INFO" | /usr/bin/grep -q ' DIRTY'; then
    fail "the jar carries a DIRTY stamp: it was built from an uncommitted worktree, so its sha describes nothing. Commit, rebuild, retry."
fi
CLEAN_ROWS="$(printf '%s\n' "$BUILD_INFO" | /usr/bin/grep -c ' clean ' || true)"
[ "$CLEAN_ROWS" -gt 0 ] || fail "no clean stamp rows found in --build-info output"
info "$CLEAN_ROWS repos stamped clean"

# --- 2. what runs there now -------------------------------------------------

step "2. What runs on $TARGET right now"
BEFORE_JSON="$(deployed_json)" || warn "zenit-dev deployed could not answer; recording that and continuing"
if [ "$DRY_RUN" = "no" ] && [ -n "$BEFORE_JSON" ]; then
    judge_deployed "$BEFORE_JSON" before || info "(that is the state BEFORE the deploy; pushed-ahead is what a pending deploy looks like)"
fi

step "2b. What $TARGET is busy with"
refuse_busy "Nothing was uploaded"

# --- 3. free space, then upload ---------------------------------------------

step "3. Check the host has room for the backup and rehearsal copies, upload the jar, verify its sha256"
# Refusing here costs nothing; running out midway once left a refused lane's copies
# behind on a full disk, its rehearsal unable even to extract the SQLite library.
SPACE="$(remote "echo '@@space'
echo \"db \$($SUDO stat -c %s '$DB_PATH')\"
echo \"wal \$($SUDO stat -c %s '$DB_PATH-wal' 2>/dev/null || echo 0)\"
echo \"settings \$($SUDO du -sk '$SETTINGS_DIR' | cut -f1)\"
echo \"oldjar \$($SUDO stat -c %s '$REMOTE_JAR')\"
echo \"df preflight \$($SUDO df -Pk '$(dirname "$PREFLIGHT_DIR")' | tail -n 1)\"
echo \"df rehearse \$($SUDO df -Pk '$(dirname "$REHEARSE_DIR")' | tail -n 1)\"
echo \"df staging \$(df -Pk . | tail -n 1)\"
echo \"df install \$($SUDO df -Pk '$PREFIX' | tail -n 1)\"
if $SUDO test -f '$DB_PATH'; then echo 'db-file present'; else echo 'db-file absent'; fi
echo '@@end'")" || fail "could not read the host's free space; nothing was uploaded"
if [ "$DRY_RUN" = "no" ]; then
    # AIDEV-NOTE: which database is live is the JAR's answer (HohenheimDatabase.resolution: zenit's database.url, its
    # ZENIT__DATABASE__URL environment, the deprecated hohenheim keys), never re-read here. The step 5 rehearsal asks it
    # in the running service's own environment, and a live database that is no SQLite file fails there, before the
    # swap: every copy this lane takes and puts back is a SQLite file, so it never reaches a swap it could not undo.
    case "$(section "$SPACE" space | sed -n 's/^db-file //p')" in
        present) ;;
        *) fail "no control database file at $DB_PATH (--db names another); nothing was uploaded" ;;
    esac
    SPACE_VERDICT="$(judge_space "$(section "$SPACE" space)" 2>&1)" && SPACE_RC=0 || SPACE_RC=$?
    printf '%s\n' "$SPACE_VERDICT" | sed 's/^ok /   /; s/^short /   SHORT /'
    case "$SPACE_RC" in
        0) ;;
        1) fail "not enough free space on the host for the backup and rehearsal copies: $(printf '%s\n' \
            "$SPACE_VERDICT" | sed -n 's/^short //p' | paste -sd ';' - | sed 's/;/; /g'); nothing was uploaded.\
 Free room first (older $PREFLIGHT_ROOT/$PREFLIGHT_PREFIX* backups, leftover /opt/hohenheim-rehearse-* copies)" ;;
        *) fail "could not judge the host's free space: $SPACE_VERDICT" ;;
    esac
fi

SCRATCH_PLACED="yes"
if [ "$DRY_RUN" = "yes" ]; then
    info "PLAN: scp $LOCAL_JAR $SSH_TARGET:$STAGED_JAR (over $UPLOAD_STREAMS connection(s))"
elif [ "$UPLOAD_STREAMS" -gt 1 ]; then
    upload_in_parts
    info "uploaded over $UPLOAD_STREAMS connections"
else
    scp -q -o BatchMode=yes "$LOCAL_JAR" "$SSH_TARGET:$STAGED_JAR" || fail "upload failed"
fi
UPLOAD="$(remote "sha256sum '$STAGED_JAR' | cut -d' ' -f1")"
if [ "$DRY_RUN" = "no" ]; then
    REMOTE_SHA="$(printf '%s\n' "$UPLOAD" | tr -d '[:space:]')"
    [ "$REMOTE_SHA" = "$JAR_SHA" ] \
        || fail "the uploaded jar hashes $REMOTE_SHA, expected $JAR_SHA -- the transfer is corrupt"
    info "sha256 matches on the host"
fi

# --- 4. backups into the preflight directory --------------------------------

step "4. Preflight backups into $PREFLIGHT_DIR"
PREFLIGHT_PLACED="yes"
BACKUP="$(remote "set -e
$SUDO mkdir -p '$PREFLIGHT_DIR'
$SUDO chmod 0700 '$PREFLIGHT_DIR'
$SUDO sqlite3 '$DB_PATH' \".backup '$PREFLIGHT_DIR/hohenheim.db.pre'\"
echo '@@integrity'
$SUDO sqlite3 '$PREFLIGHT_DIR/hohenheim.db.pre' 'PRAGMA integrity_check;'
echo '@@migrations'
$SUDO sqlite3 '$PREFLIGHT_DIR/hohenheim.db.pre' \"select version || ' ' || name from zenit_migrations order by version;\"
echo '@@settings'
$SUDO rm -rf '$PREFLIGHT_DIR/settings'
$SUDO cp -a '$SETTINGS_DIR' '$PREFLIGHT_DIR/settings'
settings_files=\$($SUDO find '$PREFLIGHT_DIR/settings' -type f -printf '.\\n')
printf '%s\\n' \"\$settings_files\" | /usr/bin/grep -c '^\\.$' || true
echo '@@keyring'
if $SUDO test -f '$KEYRING'; then
  a=\$($SUDO sha256sum '$KEYRING' | cut -d' ' -f1)
  b=\$($SUDO sha256sum '$PREFLIGHT_DIR/settings/field-encryption.keys' | cut -d' ' -f1)
  if [ \"\$a\" = \"\$b\" ]; then echo \"match \$a\"; else echo \"MISMATCH \$a \$b\"; fi
else
  echo 'absent'
fi
echo '@@rollback'
$SUDO cp -p '$REMOTE_JAR' '$ROLLBACK_JAR'
$SUDO sha256sum '$ROLLBACK_JAR' | cut -d' ' -f1
echo '@@end'")" || fail "the preflight backup failed on the host; nothing has been swapped"

if [ "$DRY_RUN" = "no" ]; then
    INTEGRITY="$(section "$BACKUP" integrity | tr -d '[:space:]')"
    [ "$INTEGRITY" = "ok" ] || fail "PRAGMA integrity_check on the backup says '$INTEGRITY', not ok"
    info "database backed up, integrity ok"
    MIGRATIONS_BEFORE="$(section "$BACKUP" migrations)"
    info "$(printf '%s\n' "$MIGRATIONS_BEFORE" | /usr/bin/grep -c . || true) migrations applied before the swap"
    info "settings: $(section "$BACKUP" settings | tr -d '[:space:]') files copied"
    KEYRING_STATE="$(section "$BACKUP" keyring)"
    case "$KEYRING_STATE" in
        match*) info "keyring sha256 matches the copy" ;;
        absent) warn "no keyring at $KEYRING; this install has no encrypted columns yet" ;;
        *) fail "the keyring copy does not match the original: $KEYRING_STATE" ;;
    esac
    info "rollback jar: $ROLLBACK_JAR ($(section "$BACKUP" rollback | tr -d '[:space:]'))"
fi

# --- 5. migration rehearsal on a byte copy ----------------------------------

step "5. Rehearse the migrations against a byte copy (never the live file)"
# The rehearsal dir lives under /opt, NOT under the preflight dir: the service
# user cannot traverse /root, and `Unable to access jarfile` there reads like a
# jar problem while it is a permission one.
# The rehearsal boots the settings chain, and a newer jar ADOPTS retired settings
# files (hohenheim.dry, auth.dry, comms.dry) into local.dry on that boot. It must
# do so on a COPY: adopting the live files here would rewrite them under the old,
# still-running jar, and a later rollback would boot that jar without them. So the
# settings root is a copy under the rehearsal dir; the working directory stays the
# prefix so the shipped defaults resolve as they do for the service.
#
# The rehearsal JVM gets the service unit's JAVA_TOOL_OPTIONS (heap, metaspace, GC,
# tmpdir), read the way ExecStart's java path is: without them it ran on the JVM
# default heap, a quarter of RAM, so a rehearsal could pass on a heap the migrating
# boot never gets. systemctl show quotes an assignment holding spaces, which xargs
# unquotes. Its wall time is measured too: it sets the health budget below.
# It also runs in the service's own environment (the running process's, else the unit's
# declared one), so the jar resolves the live database exactly as the service does: a
# ZENIT__DATABASE__URL the service carries naming a server database is refused by the
# rehearsal (it takes only a SQLite file copy), before anything is swapped.
REHEARSAL="$(remote "set -e
$SUDO install -d -o '$SERVICE_USER' -g '$SERVICE_USER' -m 0755 '$REHEARSE_DIR'
$SUDO install -o '$SERVICE_USER' -g '$SERVICE_USER' -m 0644 '$STAGED_JAR' '$REHEARSE_DIR/new.jar'
$SUDO sqlite3 '$DB_PATH' \".backup '$REHEARSE_DIR/rehearse.db'\"
$SUDO chown '$SERVICE_USER:$SERVICE_USER' '$REHEARSE_DIR/rehearse.db'
$SUDO cp -a '$SETTINGS_DIR' '$REHEARSE_DIR/settings'
$SUDO chown -R '$SERVICE_USER:$SERVICE_USER' '$REHEARSE_DIR/settings'
$SERVICE_JVM
pid=\$($SUDO systemctl show '$SERVICE' -p MainPID --value 2>/dev/null || true)
if [ -n \"\$pid\" ] && [ \"\$pid\" != 0 ]; then
  environment=\$($SUDO cat /proc/\$pid/environ 2>/dev/null | tr '\\000' '\\n' || true)
  echo \"@@environment of the running service (pid \$pid)\"
else
  environment=\$($SUDO systemctl show '$SERVICE' -p Environment --value 2>/dev/null | xargs -n1 printf '%s\\n' || true)
  echo '@@environment the unit declares (the service is not running)'
fi
set --
while IFS= read -r assignment; do
  case \"\$assignment\" in [A-Za-z_]*=*) set -- \"\$@\" \"\$assignment\" ;; esac
done <<ENVIRONMENT
\$environment
ENVIRONMENT
echo \"@@java \$JAVA\"
echo \"@@jvm \$JVM_OPTS\"
set +e
started=\$(date +%s)
cd '$PREFIX' && $RUN_AS env \"\$@\" JAVA_TOOL_OPTIONS=\"\$JVM_OPTS\" \"\$JAVA\" -Dzenit.settings.root='$REHEARSE_DIR' -jar '$REHEARSE_DIR/new.jar' --rehearse-migrations '$REHEARSE_DIR/rehearse.db' 2>&1
rc=\$?
echo \"@@seconds \$((\$(date +%s) - started))\"
echo \"@@rehearse \$rc\"")" || fail "the rehearsal could not run on the host"

if [ "$DRY_RUN" = "no" ]; then
    printf '%s\n' "$REHEARSAL" | /usr/bin/grep -v '^@@' | sed 's/^/   /'
    JVM_OPTS="$(printf '%s\n' "$REHEARSAL" | sed -n 's/^@@jvm //p' | tail -1)"
    if [ -n "$JVM_OPTS" ]; then
        info "rehearsal JVM options (the $SERVICE unit's JAVA_TOOL_OPTIONS): $JVM_OPTS"
    else
        warn "the $SERVICE unit declares no JAVA_TOOL_OPTIONS; the rehearsal ran on the JVM default heap"
    fi
    REHEARSE_EXIT="$(printf '%s\n' "$REHEARSAL" | sed -n 's/^@@rehearse //p' | tail -1)"
    [ "$REHEARSE_EXIT" = "0" ] \
        || fail "--rehearse-migrations exited $REHEARSE_EXIT against the copy; the live database was not touched and nothing was swapped"
    REHEARSE_SECONDS="$(printf '%s\n' "$REHEARSAL" | sed -n 's/^@@seconds //p' | tail -1)"
    info "rehearsal green in ${REHEARSE_SECONDS:-?}s"
    if [ "$HEALTH_TIMEOUT_EXPLICIT" = "yes" ]; then
        info "health budget ${HEALTH_TIMEOUT}s, as --health-timeout named"
    else
        case "$REHEARSE_SECONDS" in
            ''|*[!0-9]*)
                HEALTH_TIMEOUT=600
                warn "the rehearsal's wall time was not reported; health budget ${HEALTH_TIMEOUT}s" ;;
            *)
                # The boot runs the migrations the rehearsal timed, and then boots: twice that plus
                # the base budget covers a host slower under the live service's own load.
                HEALTH_TIMEOUT=$((2 * REHEARSE_SECONDS + HEALTH_TIMEOUT_MIN))
                info "health budget ${HEALTH_TIMEOUT}s = 2 x ${REHEARSE_SECONDS}s rehearsal + ${HEALTH_TIMEOUT_MIN}s (the boot migrates; no --health-timeout given)" ;;
        esac
    fi
fi

# --- 6. the swap ------------------------------------------------------------

step "6. Swap the jar and restart $SERVICE"
refuse_busy "Nothing was swapped"
# Arm restart recovery before stopping: a failed backup or move must not leave
# the installed jar stopped. After the move, inspection failures are reported
# without preventing the explicit start; health is judged by the caller. The
# window ignores HUP, INT, TERM and PIPE and writes its report to a file it prints
# at the end, so a dropped connection never leaves the service stopped.
# The class-data archive beside the jar was written for the jar before it: Java refuses it and writes no other while
# it lies there, so it goes with the old jar and the second restart's stop writes the new one's (install-host.sh).
SWAP_BEGUN="yes"
SWAP="$(remote "set -e
log=\$(mktemp)
exec 3>&1 >\"\$log\" 2>&1
started=no
trap 'rc=\$?; [ \"\$started\" = yes ] || $SUDO systemctl start \"$SERVICE\"; cat \"\$log\" >&3 && rm -f \"\$log\"; exit \$rc' 0
trap '' HUP INT TERM PIPE
$SUDO install -o '$SERVICE_USER' -g '$SERVICE_USER' -m 0644 '$REHEARSE_DIR/new.jar' '$PREFIX/hohenheim-server.jar.new'
$SUDO systemctl stop '$SERVICE'
$SUDO sqlite3 '$DB_PATH' \".backup '$PREFLIGHT_DIR/hohenheim.db.at-swap'\"
$SUDO mv '$PREFIX/hohenheim-server.jar.new' '$REMOTE_JAR'
set +e
$SUDO rm -f '${REMOTE_JAR%.jar}.jsa'
echo '@@stat'
$SUDO stat -c '%s %U:%G %a' '$REMOTE_JAR'
echo '@@sha'
$SUDO sha256sum '$REMOTE_JAR' | cut -d' ' -f1
echo '@@start'
$SUDO systemctl start '$SERVICE'
echo \"rc=\$?\"
started=yes
echo '@@end'")" || fail "the swap failed on the host; check $SERVICE and $PREFLIGHT_DIR before retrying"

if [ "$DRY_RUN" = "no" ]; then
    info "in place: $(section "$SWAP" stat)"
    SWAPPED_SHA="$(section "$SWAP" sha | tr -d '[:space:]')"
    [ "$SWAPPED_SHA" = "$JAR_SHA" ] || warn "the jar in place hashes $SWAPPED_SHA, expected $JAR_SHA"
    START_RC="$(section "$SWAP" start | sed -n 's/^rc=//p')"
    [ "$START_RC" = "0" ] || warn "systemctl start exited $START_RC; the health probe decides"
fi

# --- 7. health probe --------------------------------------------------------

# Rolls back after a health probe past the swap never turned green, then ends the lane failed; a rollback that does not
# come back healthy fails inside roll_back, keeping everything on disk.
# @param $1 why, as roll_back takes it
roll_back_failed_deploy() {
    roll_back "$1"
    ROLLED_BACK="yes"
    printf 'FAILED: the deploy of %s did not come up, and was rolled back: %s runs the previous jar, settings and database again\n' \
        "$JAR_SHA" "$TARGET" >&2
    exit 1
}

step "7. Health probe (up to ${HEALTH_TIMEOUT}s, every 2s)"
ask_health
if [ "$DRY_RUN" = "no" ]; then
    printf '%s\n' "$HEALTH" | sed 's/^/   /'
    case "$HEALTH_VERDICT" in
        healthy) info "healthy" ;;
        unreachable) fail "$SSH_TARGET could not be asked whether $SERVICE answers (the connection failed $HEALTH_ASKS times),
   so nothing was rolled back: the new jar is in place. Check $HEALTH_URL on the host; if it does not answer:
   tools/deploy-host.sh --rollback $TARGET --preflight $PREFLIGHT_DIR" ;;
        *)
            warn "$HEALTH_URL never answered 200 within ${HEALTH_TIMEOUT}s (the journal lines are above); rolling back by itself"
            roll_back_failed_deploy never-healthy ;;
    esac
fi

# --- 8. what the boot migrated ----------------------------------------------

step "8. Migrations the boot applied"
# There is no --run-migrations step: the service migrates at boot. What this
# lane owes is proof of WHAT it applied, read out of the ledger either side.
# Read-only URI: the service is running again by now, and a read that opens the
# file read-write would leave a -wal behind under the service user's nose.
AFTER="$(remote "$SUDO sqlite3 \"file:$DB_PATH?mode=ro\" \"select version || ' ' || name from zenit_migrations order by version;\"")" \
    || fail "could not read zenit_migrations after the boot; migration outcome is unknown"
if [ "$DRY_RUN" = "no" ]; then
    MIGRATIONS_AFTER="$AFTER"
    BEFORE_COUNT="$(printf '%s\n' "$MIGRATIONS_BEFORE" | /usr/bin/grep -c . || true)"
    AFTER_COUNT="$(printf '%s\n' "$MIGRATIONS_AFTER" | /usr/bin/grep -c . || true)"
    info "zenit_migrations: $BEFORE_COUNT before, $AFTER_COUNT after"
    APPLIED="$(comm -13 <(printf '%s\n' "$MIGRATIONS_BEFORE" | sort) <(printf '%s\n' "$MIGRATIONS_AFTER" | sort) | /usr/bin/grep . || true)"
    if [ -n "$APPLIED" ]; then
        printf '%s\n' "$APPLIED" | sed 's/^/   applied: /'
        info "a PRODUCTION install that applied hohenheim migrations pins them (java -jar <new jar>"
        info "--migration-checksums); a test install never does"
    else
        info "no migrations applied by this deploy"
    fi
fi

# --- 9. the privileged helper level with this build -------------------------

step "9. Bring the privileged helper of $TARGET level with the new jar"
# AIDEV-NOTE: the helper is root's own file, which the service can never replace, so a deploy used to leave it behind
# until someone ran the command the server's page prints (live servers ran helper 3, none and 8 under a Hohenheim that
# ships 15, 2026-12-05). The lane is root on the host, so it levels it here: after the first healthy start, so the new
# jar's --helper-level reads the database its boot migrated, through the service's own settings, and names the
# installer's --helper-only arguments with the builder the page's command uses; before the second restart, so that
# boot's first heartbeat (PrivilegedHelperCheck.askLocal, then every heartbeat) reads through the level helper. A
# helper that cannot be levelled is a WARNING with the page's command, never a failed deploy: the site is up, and an
# older helper only withholds what the page says it withholds. A NEWER helper than the jar's is never taken back
# (the same reason --rollback keeps it).
# AIDEV-NOTE: asked as the user the UNIT runs as, read from the unit, never as the deploy's --user default: an
# install whose service runs as root keeps its settings root-only, and the ask as "hohenheim" was refused there
# (Daystrom, 2026-12-05: AccessDeniedException on settings/local.dry, so the helper stayed as it was).
if [ -z "$SUDO" ]; then
    RUN_AS_UNIT="runuser -u \"\$UNIT_USER\" --"
else
    RUN_AS_UNIT="$SUDO -u \"\$UNIT_USER\""
fi
HELPER_ASK="UNIT_USER=\$($SUDO systemctl show '$SERVICE' -p User --value 2>/dev/null)
[ -n \"\$UNIT_USER\" ] || UNIT_USER=root
cd '$PREFIX' && $RUN_AS_UNIT env JAVA_TOOL_OPTIONS=\"\$JVM_OPTS\" \"\$JAVA\" -jar '$REMOTE_JAR' --helper-level 2>&1
echo \"@@asked \$?\""
ASKED="$(remote "$SERVICE_JVM
echo '@@level'
$HELPER_ASK")" || ASKED=""

# The value of each "<key> <value>" line --helper-level printed for that key.
helper_fact() {
    printf '%s\n' "$1" | sed -n "s/^$2 //p"
}

# Remote sh lines running the installer the new jar carries, as root with these quoted words: its last lines in the
# section "installer", then its status.
installer_run() {
    printf '%s' "f=\$(mktemp)
trap 'rm -f \"\$f\"' 0
$SERVICE_JVM
if cd '$PREFIX' && $RUN_AS \"\$JAVA\" -jar '$REMOTE_JAR' --host-installer > \"\$f\"; then
  said=\$($SUDO bash \"\$f\"$1 2>&1)
  rc=\$?
else
  said='the new jar did not print its installer'
  rc=1
fi
echo '@@installer'
printf '%s\\n' \"\$said\" | tail -n 5
echo \"@@rc \$rc\""
}

helper_named() {
    if [ "$1" = "0" ]; then printf 'no helper'; else printf 'helper %s' "$1"; fi
}

if [ "$DRY_RUN" = "yes" ]; then
    info "PLAN: when the installed helper is older than the one the new jar ships, or none is installed: java -jar"
    info "  $REMOTE_JAR --host-installer > <file>; $SUDO bash <file> <the arguments --helper-level printed>"
else
    LEVEL="$(section "$ASKED" level)"
    SHIPPED="$(helper_fact "$LEVEL" shipped)"
    INSTALLED="$(helper_fact "$LEVEL" installed)"
    BY_HAND="$(helper_fact "$LEVEL" command)"
    ASK_RC="$(printf '%s\n' "$ASKED" | sed -n 's/^@@asked //p')"
    case "$ASK_RC:$SHIPPED:$INSTALLED" in
        *:*[!0-9]*:*|*:*:*[!0-9]*) ASKED_WELL="no" ;;
        0:[0-9]*:[0-9]*) ASKED_WELL="yes" ;;
        *) ASKED_WELL="no" ;;
    esac
    if [ "$ASKED_WELL" = "no" ]; then
        warn "the new jar did not say which helper $TARGET needs ($(printf '%s\n' "$LEVEL" | tail -n 3 | paste -sd ' ' -)); the helper was left as it is. The server's page names the command that brings it level"
    elif [ "$INSTALLED" = "$SHIPPED" ]; then
        info "helper level ($SHIPPED), nothing done"
    elif [ "$INSTALLED" -gt "$SHIPPED" ]; then
        info "helper $INSTALLED is newer than the $SHIPPED this jar ships; left as it is"
    else
        WORDS=""
        while IFS= read -r argument; do
            WORDS="$WORDS $(sh_quote "$argument")"
        done < <(helper_fact "$LEVEL" argument)
        LEVELLED="$(remote "$(installer_run "$WORDS")
echo '@@level'
$HELPER_ASK")" || LEVELLED=""
        INSTALLER_RC="$(printf '%s\n' "$LEVELLED" | sed -n 's/^@@rc //p')"
        HELPER_AFTER="$(helper_fact "$(section "$LEVELLED" level)" installed)"
        if [ "$INSTALLER_RC" = "0" ] && [ "$HELPER_AFTER" = "$SHIPPED" ]; then
            info "$(helper_named "$INSTALLED") -> $SHIPPED"
        else
            warn "the helper could not be brought level ($(helper_named "$INSTALLED"), this jar ships $SHIPPED; the installer said: $(section "$LEVELLED" installer | paste -sd ' ' -)); the deploy goes on. Run this as root on $SSH_TARGET: $BY_HAND"
        fi
    fi

    # The command a person runs the jar's offline commands with (the recovery sheet names it), written by the one
    # installer that holds its text; a failure is a warning, as the helper's is.
    OFFLINE="$(remote "$(installer_run " --offline-command-only")")" || OFFLINE=""
    if [ "$(printf '%s\n' "$OFFLINE" | sed -n 's/^@@rc //p')" = "0" ]; then
        info "hohenheim-offline is the one this jar ships"
    else
        warn "hohenheim-offline could not be written ($(section "$OFFLINE" installer | paste -sd ' ' -)); the deploy goes on, and a recovery sheet's restore command needs it"
    fi

    # The unit's drop-in that starts the service after the mount of its volume root: order alone, never a requirement,
    # so it cannot keep the service from starting; a failure is a warning.
    ROOT_NAMED="$(helper_fact "$LEVEL" argument | sed -n '/^--volume-root$/{n;p;q;}')"
    if [ -z "$ROOT_NAMED" ]; then
        warn "the new jar did not name the volume root, so whether $SERVICE starts after its mount was left as it is"
    else
        WAIT="$(remote "$(installer_run " --mount-wait-only $(sh_quote "$SERVICE") --volume-root $(sh_quote "$ROOT_NAMED")")")" || WAIT=""
        if [ "$(printf '%s\n' "$WAIT" | sed -n 's/^@@rc //p')" = "0" ]; then
            info "$SERVICE starts after the mount of $ROOT_NAMED"
        else
            warn "that $SERVICE starts after the mount of $ROOT_NAMED could not be written ($(section "$WAIT" installer | paste -sd ' ' -)); the deploy goes on, and an app still waits for its data"
        fi
    fi
fi

# --- 10. second restart -----------------------------------------------------

step "10. Second restart (mandatory) and second health probe"
# A restart that fails here (or whose connection drops) is judged by the probe like any other: unhealthy rolls back.
remote "$SUDO systemctl restart '$SERVICE'" || warn "systemctl restart did not report success; the health probe decides"
ask_health
if [ "$DRY_RUN" = "no" ]; then
    printf '%s\n' "$HEALTH" | sed 's/^/   /'
    case "$HEALTH_VERDICT" in
        healthy) info "healthy after the second restart" ;;
        unreachable) fail "$SSH_TARGET could not be asked whether $SERVICE answers after the second restart (the connection
   failed $HEALTH_ASKS times), so nothing was rolled back: the new jar is in place. Check $HEALTH_URL on the host; if it
   does not answer: tools/deploy-host.sh --rollback $TARGET --preflight $PREFLIGHT_DIR" ;;
        *)
            warn "the service did not come back after the SECOND restart (the journal lines are above); rolling back by itself"
            roll_back_failed_deploy second-start ;;
    esac
fi

# --- 11. the deploy is finished only when the stamp says so -----------------

step "11. zenit-dev deployed $TARGET must run the jar this lane deployed"
AFTER_JSON="$(deployed_json)" || fail "zenit-dev deployed could not answer after the deploy"
if [ "$DRY_RUN" = "no" ]; then
    judge_deployed "$AFTER_JSON" after "$BUILD_INFO" || fail "the host does not run the jar this lane deployed for every repo (or a restart is pending); the deploy is not finished"
    info "runs this lane's build, no restart pending"
fi

# --- 12. cleanup, retention and the runbook entry ---------------------------

step "12. Clean up the staged copies and prune older preflights"
remove_staged_copies
# Only here, after a healthy and current deploy whose own backup verified: every
# failing path exited above, so a failure always keeps every backup. Newest by mtime;
# this deploy's directory counts as one kept whatever its mtime says.
info "keeping the $KEEP_PREFLIGHTS newest $PREFLIGHT_ROOT/$PREFLIGHT_PREFIX* (this deploy's among them)"
PRUNE="$(remote "echo '@@prune'
keep=$KEEP_PREFLIGHTS
kept=1
for dir in \$($SUDO find '$PREFLIGHT_ROOT' -mindepth 1 -maxdepth 1 -type d -name '$PREFLIGHT_PREFIX*' -printf '%T@ %p\\n' | sort -rn | cut -d' ' -f2-); do
  case \"\$dir\" in '$PREFLIGHT_ROOT/$PREFLIGHT_PREFIX'?*) ;; *) continue ;; esac
  [ \"\$dir\" = '$PREFLIGHT_DIR' ] && continue
  if [ \"\$kept\" -lt \"\$keep\" ]; then kept=\$((kept + 1)); echo \"keep \$dir\"; continue; fi
  if $SUDO rm -rf -- \"\$dir\"; then echo \"pruned \$dir\"; else echo \"failed \$dir\"; fi
done
echo '@@end'")" || warn "could not prune the older preflights; the deploy itself is done"
if [ "$DRY_RUN" = "no" ]; then
    PRUNED="$(section "$PRUNE" prune)"
    printf '%s\n' "$PRUNED" | sed -n 's/^pruned /   pruned /p'
    printf '%s\n' "$PRUNED" | sed -n 's/^failed //p' | while read -r left; do warn "could not prune $left"; done
fi

step "Runbook entry (paste into the host's deploy log)"
cat <<ENTRY
## Deploy $(date -u +%Y-%m-%d) ($TARGET): <commit>, <what shipped>

Swapped to hohenheim \`<commit>\` (jar sha256 \`$JAR_SHA\`, $JAR_SIZE bytes,
stamp $CLEAN_ROWS/$CLEAN_ROWS \`dirty=false\`). Deployed with
\`tools/deploy-host.sh $TARGET <jar>\`. Preflight \`$PREFLIGHT_DIR/\`
(\`hohenheim.db.pre\` integrity ok, \`hohenheim.db.at-swap\`, \`settings/\`,
keyring: ${KEYRING_STATE:-unknown}, rollback jar \`rollback.jar\`). Migrations rehearsed
against a byte copy through \`--rehearse-migrations\`, then applied at boot:
$(printf '%s' "${APPLIED:-none}" | sed 's/^/  /'). Healthy after both restarts;
\`zenit-dev deployed $TARGET\` runs this build.
ROLLBACK: \`tools/deploy-host.sh --rollback $TARGET --preflight $PREFLIGHT_DIR\`
(jar, settings and \`hohenheim.db.at-swap\`; the replaced database is kept aside).$WENT_ON
ENTRY
