#!/usr/bin/env bash
#
# deploy-host.test.sh -- drive tools/deploy-host.sh against FAKE ssh/scp/java/zenit-dev.
#
# Every external command the lane uses is a shim in a temp dir on PATH, so the
# ordering of the steps and the refusals (dirty stamp, no room on the host,
# failed rehearsal, health never green) are proven with no host, no jar and no
# network. A real deploy is still the real proof; this is the regression net
# around the script.

set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SCRIPT="$HERE/deploy-host.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

BIN="$WORK/bin"
mkdir -p "$BIN"

JAR="$WORK/hohenheim-server.jar"
printf 'not really a jar\n' > "$JAR"
JAR_SHA="$(sha256sum "$JAR" | cut -d' ' -f1)"

CONFIG="$WORK/config.json"
cat > "$CONFIG" <<CONFIG
{
    "deployments": {
        "testbox": {
            "ssh": "debian@testhost",
            "jar": "/opt/hohenheim/hohenheim-server.jar",
            "service": "hohenheim"
        },
        "rootbox": {
            "ssh": "root@roothost",
            "jar": "/opt/hohenheim/hohenheim-server.jar",
            "service": "hohenheim",
            "keepPreflights": 2
        },
        "badkeep": {
            "ssh": "root@roothost",
            "jar": "/opt/hohenheim/hohenheim-server.jar",
            "service": "hohenheim",
            "keepPreflights": 0
        }
    }
}
CONFIG

SSH_LOG="$WORK/ssh.log"
DEPLOYED_CALLS="$WORK/deployed.calls"

# --- the shims --------------------------------------------------------------

cat > "$BIN/java" <<'SHIM'
#!/usr/bin/env bash
# Only --build-info is ever invoked locally by the lane; --helper-level answers the generated levelling's ask when
# section 13 runs it here.
for arg in "$@"; do
    if [ "$arg" = "--helper-level" ]; then
        printf 'shipped 15\ninstalled 15\n'
        exit 0
    fi
    if [ "$arg" = "--build-info" ]; then
        if [ "${FAKE_STAMP:-clean}" = "dirty" ]; then
            printf 'hohenheim 12345678 master DIRTY 2026-09-02T10:00:00+02:00 [hohenheim-server]\n'
            printf 'zenit 9fd78ec7 master clean 2026-09-01T10:00:00+02:00 [zenit-common, zenit-server]\n'
            exit 0
        fi
        if [ "${FAKE_STAMP:-clean}" = "unstamped" ]; then
            printf 'unstamped: no META-INF/blast/build-info.tsv on the classpath\n'
            exit 0
        fi
        printf 'hohenheim 12345678 master clean 2026-09-02T10:00:00+02:00 [hohenheim-server]\n'
        printf 'zenit 9fd78ec7 master clean 2026-09-01T10:00:00+02:00 [zenit-common, zenit-server]\n'
        exit 0
    fi
done
printf 'fake java: unexpected invocation: %s\n' "$*" >&2
exit 3
SHIM

cat > "$BIN/scp" <<'SHIM'
#!/usr/bin/env bash
printf 'scp %s\n' "$*" >> "$SSH_LOG"
exit 0
SHIM

cat > "$BIN/ssh" <<'SHIM'
#!/usr/bin/env bash
# The remote script is the last argument; answer by what it asks for.
script="${@: -1}"
printf '%s\n' "$script" >> "$REMOTE_SCRIPTS"
log() { printf '%s\n' "$1" >> "$SSH_LOG"; }

case "$script" in
    *"--offline-command-only"*)
        log "offline-command"
        printf '@@installer\n'
        if [ "${FAKE_OFFLINE:-written}" = "fail" ]; then
            printf 'Unknown option: --offline-command-only\n@@rc 1\n'
        else
            printf '@@rc 0\n'
        fi
        ;;
    *"--mount-wait-only"*)
        log "mount-wait"
        printf '@@installer\n@@rc %s\n' "${FAKE_WAIT_RC:-0}"
        ;;
    *"--host-installer"*)
        log "helper-level"
        printf '%s\n' "$script" > "$LEVEL_SCRIPT"
        printf '@@installer\n'
        if [ "${FAKE_HELPER:-level}" = "fail" ]; then
            printf 'E: the helper could not be written\n@@rc 1\n@@level\nshipped 15\ninstalled 3\n@@asked 0\n'
        else
            printf '   the privileged helper and its sudoers grant are level with this installer\n@@rc 0\n'
            printf '@@level\nshipped 15\ninstalled 15\n@@asked 0\n'
        fi
        ;;
    *"--helper-level"*)
        log "helper-ask"
        printf '@@level\n'
        installed=15
        case "${FAKE_HELPER:-level}" in
            unasked) printf 'Unknown option: --helper-level\n@@asked 1\n'; exit 0 ;;
            old|fail) installed=3 ;;
            none) installed=0 ;;
            newer) installed=16 ;;
        esac
        printf 'shipped 15\ninstalled %s\nargument --helper-only\nargument --volume-root\n' "$installed"
        printf "argument /srv/hoh volumes\nargument --area\nargument /mnt/it's\n"
        printf 'command f=$(mktemp) && java -jar /opt/hohenheim/hohenheim-server.jar --host-installer > "$f" && sudo bash "$f" --helper-only --volume-root "/srv/volumes"\n'
        printf '@@asked 0\n'
        ;;
    *"@@moved"*)
        log "moved-check"
        printf '@@moved\n'
        [ -z "${FAKE_MOVED:-}" ] || printf '%s\n' "$FAKE_MOVED"
        printf '@@earlier\n'
        [ -z "${FAKE_EARLIER:-}" ] || printf '%s\n' "$FAKE_EARLIER"
        printf '@@end\n'
        ;;
    *"@@busy"*)
        log "busy"
        printf '%s\n' "$script" > "$BUSY_SCRIPT"
        asks="$(/usr/bin/grep -cx busy "$SSH_LOG")"
        printf '@@busy\n'
        case "${FAKE_BUSY:-quiet}" in
            unreadable) printf 'Error: in prepare, no such table: release_operations\n' >&2; exit 1 ;;
            drop) exit 255 ;;
            sending) printf 'busy backup 7 of merlina shop is being sent, last written 2026-12-29 04:44 UTC\n' ;;
            late) [ "$asks" = 1 ] || printf 'busy release 31 has not finished, last written 2026-12-29 04:44 UTC\n' ;;
            borg) printf 'goes-on backup 8 of mail is being sent, last written 2026-12-29 04:44 UTC\n' ;;
        esac
        printf '@@asked\n'
        ;;
    *"@@space"*)
        log "space"
        root_kib=10000000
        opt_kib=10000000
        case "${FAKE_SPACE:-room}" in
            short) root_kib=500000; opt_kib=500000 ;;
            opt-short) opt_kib=500000 ;;
        esac
        printf '@@space\n'
        printf 'db 600000000\nwal 0\nsettings 100\noldjar 268000000\n'
        printf 'df preflight /dev/vda1 41000000 30000000 %s 80%% /\n' "$root_kib"
        printf 'df rehearse /dev/vdb1 41000000 30000000 %s 80%% /opt\n' "$opt_kib"
        printf 'df staging /dev/vda1 41000000 30000000 %s 80%% /\n' "$root_kib"
        printf 'df install /dev/vdb1 41000000 30000000 %s 80%% /opt\n' "$opt_kib"
        printf 'db-file %s\n' "${FAKE_DBFILE:-present}"
        printf '@@end\n'
        ;;
    *"@@integrity"*)
        log "backup"
        printf '@@integrity\nok\n'
        printf '@@migrations\n001 Initial schema\n002 Managed database failure reason\n'
        printf '@@settings\n4\n'
        printf '@@keyring\nmatch deadbeef\n'
        printf '@@rollback\ncafebabe\n'
        printf '@@end\n'
        ;;
    *"--rehearse-migrations"*)
        log "rehearse"
        printf '%s\n' "$script" > "$REHEARSE_SCRIPT"
        printf '@@java /usr/bin/java\n'
        printf '@@jvm %s\n' "${FAKE_JVM_OPTS--Xms128m -Xmx768m -XX:+UseSerialGC}"
        printf 'Rehearsal complete: 1 applied against /opt/hohenheim-rehearse-x/rehearse.db; the live database was not touched.\n'
        printf '@@seconds %s\n' "${FAKE_REHEARSE_SECONDS:-170}"
        printf '@@rehearse %s\n' "${FAKE_REHEARSE_EXIT:-0}"
        ;;
    *"@@stat"*)
        log "swap"
        printf '%s\n' "$script" > "$SWAP_SCRIPT"
        printf '@@stat\n268192262 hohenheim:hohenheim 644\n'
        printf '@@sha\n%s\n' "$FAKE_JAR_SHA"
        printf '@@start\nrc=0\n'
        printf '@@end\n'
        ;;
    *curl*)
        log "health"
        printf '%s\n' "$script" > "$HEALTH_SCRIPT"
        # Whether this probe answers: "never" never does; "new-jar" answers only once the lane rolled back; "second-start"
        # stops answering after the second restart until then. "drop" loses the connection on every ask, "drop-once"
        # on the first only: no verdict comes back, as when ssh fails mid-probe (exit 255).
        rolled="no"; /usr/bin/grep -qx rollback-swap "$SSH_LOG" && rolled="yes"
        restarted="no"; /usr/bin/grep -qx restart2 "$SSH_LOG" && restarted="yes"
        asks="$(/usr/bin/grep -cx health "$SSH_LOG")"
        healthy="yes"
        case "${FAKE_HEALTH:-green}" in
            never) healthy="no" ;;
            new-jar) healthy="$rolled" ;;
            second-start) [ "$restarted" = "no" ] || [ "$rolled" = "yes" ] || healthy="no" ;;
            drop) printf 'try 0: 000\n'; exit 255 ;;
            drop-once) [ "$asks" != 1 ] || { printf 'try 0: 000\n'; exit 255; } ;;
        esac
        if [ "$healthy" = "no" ]; then
            printf 'try 0: 000\ntry 1: 000\n@@unhealthy\n'
            printf 'Sep 02 10:00:00 host hohenheim[1]: BOOT FAILED: something\n'
        else
            printf 'try 0: 000\ntry 1: 200\n@@healthy\n'
        fi
        ;;
    *"zenit_migrations"*)
        log "migrations-after"
        [ "${FAKE_MIGRATIONS:-ok}" = ok ] || exit 7
        printf '001 Initial schema\n002 Managed database failure reason\n009 Shared database engines\n'
        ;;
    *"systemctl restart"*)
        log "restart2"
        [ "${FAKE_RESTART:-ok}" = ok ] || exit 1
        ;;
    *"rollback.jar"*|*"rollingback"*)
        log "rollback-swap"
        printf '%s\n' "$script" > "$ROLLBACK_SCRIPT"
        case "${FAKE_AT_SWAP:-present}" in
            bad) printf '@@swapped-at 2026-12-06 04:05:12\n@@bad-copy *** in database main ***\n@@unchanged 4\n'; exit 4 ;;
            midway)
                printf '@@swapped-at 2026-12-06 04:05:12\n@@settings restored from the preflight\n'
                printf 'mv: cannot move: Input/output error\n@@left-stopped database-aside\n'; exit 5 ;;
            drop) exit 255 ;;
            absent)
                printf '@@settings restored from the preflight\n@@not-swapped\n' ;;
            *)
                printf '@@swapped-at 2026-12-06 04:05:12\n@@settings restored from the preflight\n'
                printf '@@kept /opt/hohenheim/hohenheim.db.rolled-back-x\n@@kept /opt/hohenheim/hohenheim.db.rolled-back-x-wal\n'
                printf '@@restored\n' ;;
        esac
        printf '@@jar\n/opt/hohenheim/hohenheim-server.jar 267595641 hohenheim:hohenheim 644\n'
        printf 'cafebabe  /opt/hohenheim/hohenheim-server.jar\n'
        printf '@@start 0\n'
        ;;
    *"@@join"*)
        log "join-upload"
        printf '%s\n' "$script" > "$JOIN_SCRIPT"
        ;;
    *sha256sum*)
        log "verify-upload"
        printf '%s\n' "$FAKE_JAR_SHA"
        ;;
    *"@@prune"*)
        log "prune"
        printf '%s\n' "$script" > "$PRUNE_SCRIPT"
        printf '@@prune\nkeep /root/hohenheim-preflight-20261011-120000\n'
        printf 'pruned /root/hohenheim-preflight-20260901-old\n@@end\n'
        ;;
    *"rm -rf"*)
        log "cleanup"
        printf '%s\n' "$script" > "$CLEANUP_SCRIPT"
        ;;
    *)
        log "other"
        ;;
esac
exit 0
SHIM

cat > "$BIN/zenit-dev" <<'SHIM'
#!/usr/bin/env bash
printf 'deployed\n' >> "$DEPLOYED_CALLS"
calls="$(wc -l < "$DEPLOYED_CALLS")"
verdict="current"
upstream="current"
unpushed=0
# The first call is the BEFORE report: the host still runs the old jar, so every repo
# with commits since then reads pushed-ahead, upstream ones included.
if [ "$calls" = "1" ]; then verdict="pushed-ahead"; upstream="pushed-ahead"; fi
if [ "${FAKE_DEPLOYED:-current}" = "stuck" ]; then verdict="deployed-ahead"; fi
if [ "${FAKE_DEPLOYED:-current}" = "upstream-ahead" ]; then upstream="pushed-ahead"; fi
if [ "${FAKE_DEPLOYED:-current}" = "unpushed" ]; then unpushed=2; fi
# hohenheim itself was pushed again after the build: the host runs the jar's commit, which the pushed head is ahead of.
if [ "${FAKE_DEPLOYED:-current}" = "hohenheim-ahead" ]; then verdict="pushed-ahead"; fi
# The host runs another hohenheim commit than the jar this lane deployed.
note=""
# hohenheim's and zenit's histories were rewritten on their origins after the build.
if [ "${FAKE_DEPLOYED:-current}" = "rewritten" ]; then
    verdict="diverged"; upstream="unknown-commit"; note="4 pushed-only and 4 deployed-only commit(s) against origin/master"
fi
# The host's modules of zenit come from several builds, the first of them the jar's.
if [ "${FAKE_DEPLOYED:-current}" = "mixed" ] && [ "$calls" != "1" ]; then upstream="inconsistent"; fi
extra=""
if [ "${FAKE_DEPLOYED:-current}" = "more" ] && [ "$calls" != "1" ]; then
    extra=', {"repo": "plumage", "verdict": "current", "shortSha": "0badcafe", "local": {"unpushed": 0, "behind": 0}}'
fi
running="12345678"
if [ "${FAKE_DEPLOYED:-current}" = "other-jar" ] && [ "$calls" != "1" ]; then running="abcdef01"; fi
cat <<JSON
{
  "target": "testbox",
  "host": "debian@testhost",
  "jar": {"path": "/opt/hohenheim/hohenheim-server.jar"},
  "service": {"name": "hohenheim", "restartPending": false},
  "stamped": true,
  "repos": [
    {"repo": "hohenheim", "verdict": "$verdict", "shortSha": "$running", "note": "$note", "local": {"unpushed": $unpushed, "behind": 0}},
    {"repo": "zenit", "verdict": "$upstream", "shortSha": "9fd78ec7", "local": {"unpushed": 0, "behind": 3}}$extra
  ],
  "verdict": "$verdict",
  "problems": []
}
JSON
SHIM

chmod +x "$BIN"/*
export PATH="$BIN:$PATH"
export SSH_LOG DEPLOYED_CALLS
export REMOTE_SCRIPTS="$WORK/remote-scripts"
export SWAP_SCRIPT="$WORK/swap.sh"
export HEALTH_SCRIPT="$WORK/health.sh"
export PRUNE_SCRIPT="$WORK/prune.sh"
export CLEANUP_SCRIPT="$WORK/cleanup.sh"
export JOIN_SCRIPT="$WORK/join.sh"
export LEVEL_SCRIPT="$WORK/level.sh"
export ROLLBACK_SCRIPT="$WORK/rollback.sh"
export BUSY_SCRIPT="$WORK/busy.sh"
export REHEARSE_SCRIPT="$WORK/rehearse.sh"
export FAKE_JAR_SHA="$JAR_SHA"
export ZENIT_DEV_CONFIG="$CONFIG"

# shellcheck source=test-assert.sh
. "$HERE/test-assert.sh"

reset_logs() { : > "$SSH_LOG"; : > "$DEPLOYED_CALLS"; : > "$REMOTE_SCRIPTS"; rm -f "$PRUNE_SCRIPT" "$CLEANUP_SCRIPT"; }

run_lane() {
    reset_logs
    bash "$SCRIPT" "$@" 2>&1
}

# --- 1. the whole lane, green ------------------------------------------------

OUT="$(run_lane testbox "$JAR")" || no "the green lane exits 0"
ok "the green lane ran to the end"
expect "reads the ssh target out of the deployments config" "$OUT" "ssh=debian@testhost"
expect "a non-root ssh user means sudo -n" "$OUT" "privilege: sudo -n"
expect "step 1 verifies the local stamp" "$OUT" "1. Local build stamp"
expect "counts the clean repos" "$OUT" "2 repos stamped clean"
expect "step 2 asks what runs there now" "$OUT" "2. What runs on testbox right now"
expect "step 3 checks the host has room first" "$OUT" "room for the backup and rehearsal copies"
expect "step 3 names each filesystem's free and needed space" "$OUT" "/opt: 9.5 GB free"
expect "step 3 verifies the uploaded sha256" "$OUT" "sha256 matches on the host"
expect "step 4 checks the backup's integrity" "$OUT" "database backed up, integrity ok"
expect "step 4 compares the keyring" "$OUT" "keyring sha256 matches the copy"
expect "step 4 keeps a rollback jar" "$OUT" "rollback jar: /root/hohenheim-preflight-"
expect "step 5 rehearses" "$OUT" "rehearsal green"
expect "step 7 probes health" "$OUT" "healthy"
expect "step 8 diffs the migration ledger" "$OUT" "zenit_migrations: 2 before, 3 after"
expect "step 8 names what the boot applied" "$OUT" "applied: 009 Shared database engines"
expect "step 8 points at the pin lane" "$OUT" "--migration-checksums"
expect "step 10 restarts a second time" "$OUT" "10. Second restart (mandatory)"
expect "step 11 holds the host to the jar it deployed" "$OUT" "runs this lane's build, no restart pending"
expect "the old jar's class-data archive goes with it, once the new jar is in place" "$(tr '\n' ' ' < "$SWAP_SCRIPT")" \
    "'/opt/hohenheim/hohenheim-server.jar' set +e sudo -n rm -f '/opt/hohenheim/hohenheim-server.jsa'"
expect "a green lane says what it leaves on the host and why" "$OUT" \
    "left on the host: /root/hohenheim-preflight-"
expect "prints a runbook skeleton" "$OUT" "## Deploy"
expect "the skeleton carries the jar sha" "$OUT" "$JAR_SHA"
expect "the skeleton names the rollback command" "$OUT" "--rollback testbox --preflight"
expect "step 12 keeps the default two preflights" "$OUT" "keeping the 2 newest /root/hohenheim-preflight-*"
expect "step 12 names what it pruned" "$OUT" "pruned /root/hohenheim-preflight-20260901-old"
expect "step 9 asks the new jar which helper this server needs" "$OUT" "9. Bring the privileged helper of testbox level"
expect "a level helper is left alone, in one line" "$OUT" "helper level (15), nothing done"
expect "the default retention is two" "$(cat "$PRUNE_SCRIPT")" "keep=2"
expect "the scratch cleanup never touches a preflight" "$(cat "$CLEANUP_SCRIPT")" "hohenheim-preflight-" no

SCRIPTS="$(cat "$REMOTE_SCRIPTS")"
expect "the rehearsal copies the settings directory" "$SCRIPTS" \
    "cp -a '/opt/hohenheim/settings' '/opt/hohenheim-rehearse-"
expect "the rehearsal boots on that copy, never the live settings" "$SCRIPTS" \
    "-Dzenit.settings.root='/opt/hohenheim-rehearse-"
expect "the rehearsal reads the service unit's environment" "$SCRIPTS" \
    "systemctl show 'hohenheim' -p Environment --value"
expect "and runs the JVM with the unit's JAVA_TOOL_OPTIONS" "$SCRIPTS" \
    "env JAVA_TOOL_OPTIONS=\"\$JVM_OPTS\" \"\$JAVA\""
expect "the rehearsal's JVM options are printed" "$OUT" \
    "rehearsal JVM options (the hohenheim unit's JAVA_TOOL_OPTIONS): -Xms128m -Xmx768m -XX:+UseSerialGC"
expect "the rehearsal is timed on the host" "$SCRIPTS" "echo \"@@seconds"
expect "the health budget derives from the rehearsal's wall time and says why" "$OUT" \
    "health budget 460s = 2 x 170s rehearsal + 120s (the boot migrates; no --health-timeout given)"
expect "the probe uses that derived budget" "$(cat "$HEALTH_SCRIPT")" "+ 460))"
expect "step 7 names the derived budget" "$OUT" "7. Health probe (up to 460s"

# The JVM options must survive the unquoting the host applies to systemctl's output.
UNIT_ENV='"JAVA_TOOL_OPTIONS=-Xms128m -Xmx768m -Djava.io.tmpdir=/opt/hohenheim/tmp" TZ=Europe/Brussels'
PARSED="$(printf '%s\n' "$UNIT_ENV" | xargs -n1 printf '%s\n' | sed -n 's/^JAVA_TOOL_OPTIONS=//p' | tail -n 1)"
if [ "$PARSED" = "-Xms128m -Xmx768m -Djava.io.tmpdir=/opt/hohenheim/tmp" ]; then
    ok "a quoted JAVA_TOOL_OPTIONS assignment is read whole"
else
    no "a quoted JAVA_TOOL_OPTIONS assignment is read whole (got '$PARSED')"
fi

LOG="$(cat "$SSH_LOG")"
ORDER="$(/usr/bin/grep -v '^scp ' "$SSH_LOG" | tr '\n' ' ')"
expect "the jar is uploaded before anything is verified on the host" "$LOG" "scp "
expect "backup, rehearsal, swap, helper and second restart happen in that order, pruning only at the very end" \
    "$ORDER" "busy space verify-upload backup rehearse busy swap health migrations-after helper-ask offline-command mount-wait restart2 health cleanup prune"
if [ "$(wc -l < "$DEPLOYED_CALLS")" = "2" ]; then
    ok "zenit-dev deployed is asked before and after"
else
    no "zenit-dev deployed is asked before and after (got $(wc -l < "$DEPLOYED_CALLS") calls)"
fi
STEP2="$(printf '%s\n' "$OUT" | sed -n '/^== 2\./,/^== 3\./p')"
expect "step 2 names the repos the pending deploy replaces" "$STEP2" \
    "the host lacks pushed commits of upstream repos (the deploy is pending): zenit"
expect "step 2 never reads the OLD jar's pushed-ahead as pushed after this build" "$OUT" \
    "were pushed after it fetched them" no

# --- 1b. the jar over several connections -------------------------------------

OUT="$(run_lane testbox "$JAR" --upload-streams 3)" || no "the lane with three upload streams exits 0"
expect "three streams are named" "$OUT" "uploaded over 3 connections"
if [ "$(/usr/bin/grep -c '^scp .*\.part\.00[0-2]' "$SSH_LOG")" = "3" ]; then
    ok "each of the three parts is sent by its own scp"
else
    no "each of the three parts is sent by its own scp (got: $(/usr/bin/grep '^scp ' "$SSH_LOG" | tr '\n' ' '))"
fi
expect "the parts are joined on the host before the sha256 check" \
    "$(/usr/bin/grep -v '^scp ' "$SSH_LOG" | tr '\n' ' ')" "space join-upload verify-upload backup"
expect "the join appends each part and removes it" "$(cat "$JOIN_SCRIPT")" "rm -f \"\$part\""
if OUT="$(run_lane testbox "$JAR" --upload-streams 0 2>&1)"; then
    no "zero upload streams are refused"
else
    expect "zero upload streams are refused by name" "$OUT" "--upload-streams takes 1 to 64"
fi

# An explicit --health-timeout wins over the derived budget; a quick rehearsal still gets the base 120s.
OUT="$(run_lane testbox "$JAR" --health-timeout 900)" || no "the lane with an explicit budget exits 0"
expect "an explicit --health-timeout wins" "$OUT" "health budget 900s, as --health-timeout named"
expect "and the probe uses it" "$(cat "$HEALTH_SCRIPT")" "+ 900))"
OUT="$(FAKE_REHEARSE_SECONDS=0 FAKE_JVM_OPTS= run_lane testbox "$JAR")" || no "the lane with a quick rehearsal exits 0"
expect "a quick rehearsal keeps the base budget" "$OUT" "health budget 120s = 2 x 0s rehearsal + 120s"
expect "a unit without JAVA_TOOL_OPTIONS is warned about" "$OUT" "declares no JAVA_TOOL_OPTIONS"

# --- 2. refusal: a dirty stamp ----------------------------------------------

if OUT="$(FAKE_STAMP=dirty run_lane testbox "$JAR" 2>&1)"; then
    no "a DIRTY stamp is refused"
else
    expect "the dirty stamp refusal names it" "$OUT" "carries a DIRTY stamp"
    expect "nothing was uploaded after a dirty stamp" "$(cat "$SSH_LOG")" "scp " no
    expect "a lane refused before the upload has nothing to clean" "$(cat "$SSH_LOG")" "cleanup" no
fi

if OUT="$(FAKE_STAMP=unstamped run_lane testbox "$JAR" 2>&1)"; then
    no "an unstamped jar is refused"
else
    expect "the unstamped refusal names it" "$OUT" "carries no build stamp"
fi

# --- 3. refusal: the rehearsal fails ----------------------------------------

if OUT="$(FAKE_REHEARSE_EXIT=1 run_lane testbox "$JAR" 2>&1)"; then
    no "a failed migration rehearsal is refused"
else
    expect "the rehearsal refusal names the exit code" "$OUT" "--rehearse-migrations exited 1"
    expect "the rehearsal refusal says the live database is untouched" "$OUT" "the live database was not touched and nothing was swapped"
    expect "no swap happened after a failed rehearsal" "$(cat "$SSH_LOG")" "swap" no
    expect "a refused lane removes its own scratch copies" "$(cat "$SSH_LOG")" "cleanup"
    expect "the scratch it removes is the rehearsal copy" "$(cat "$CLEANUP_SCRIPT")" "rm -rf '/opt/hohenheim-rehearse-"
    expect "and the uploaded jar" "$(cat "$CLEANUP_SCRIPT")" "rm -f 'hohenheim-deploy-"
    expect "a refused lane keeps its preflight backup" "$(cat "$CLEANUP_SCRIPT")" "hohenheim-preflight-" no
    expect "a refused lane prunes no preflight" "$(cat "$SSH_LOG")" "prune" no
fi

# --- 4. health never turns green after the swap: the lane rolls back by itself ---

# 1. The new jar never answers: jar, settings and the database copy taken at the swap go back, the older jar answers,
#    and the lane still ends failed, saying it rolled back and that the never-healthy jar's data is none.
if OUT="$(FAKE_HEALTH=new-jar run_lane testbox "$JAR" --health-timeout 4 2>&1)"; then
    no "a deploy whose new jar never answers ends failed"
else
    expect "the journal lines of the failed boot are shown" "$OUT" "BOOT FAILED"
    expect "it says it rolls back by itself" "$OUT" "never answered 200 within 4s (the journal lines are above); rolling back by itself"
    expect "the rollback follows the failed probe, before any second restart" \
        "$(/usr/bin/grep -v '^scp ' "$SSH_LOG" | tr '\n' ' ')" "swap health moved-check rollback-swap health"
    expect "the rollback puts the preflight's jar back" "$OUT" "Rollback: /root/hohenheim-preflight-"
    expect "and the database copy taken at the swap" "$OUT" "database restored from /root/hohenheim-preflight-"
    expect "naming the moment of that copy" "$OUT" "the state the older jar left at the swap (2026-12-06 04:05:12)"
    expect "the replaced database is kept aside, with its -wal" "$OUT" \
        "kept aside, nothing deleted: /opt/hohenheim/hohenheim.db.rolled-back-x /opt/hohenheim/hohenheim.db.rolled-back-x-wal"
    expect "the older jar answers" "$OUT" "healthy on the older jar"
    expect "what the never-healthy jar wrote is named as kept, not denied" "$OUT" \
        "the newer jar never answered healthy; anything it wrote (its migrations and boot included) is in the"
    expect "naming the kept database" "$OUT" "kept-aside database /opt/hohenheim/hohenheim.db.rolled-back-"
    expect "the lane ends saying it rolled back" "$OUT" "FAILED: the deploy of $JAR_SHA did not come up, and was rolled back"
    expect "no hand-typed rollback is asked of the operator" "$OUT" "run these by hand" no
    expect "it never restarted a second time" "$(cat "$SSH_LOG")" "restart2" no
    expect "a failed deploy prunes no preflight" "$(cat "$SSH_LOG")" "prune" no
fi
# 2. The new jar answers once and not after the second restart: the same rollback, naming what only the kept database holds.
if OUT="$(FAKE_HEALTH=second-start run_lane testbox "$JAR" --health-timeout 4 2>&1)"; then
    no "a deploy that does not survive its second restart ends failed"
else
    expect "the second start's failure rolls back by itself" "$OUT" \
        "did not come back after the SECOND restart (the journal lines are above); rolling back by itself"
    expect "after the second restart" "$(/usr/bin/grep -v '^scp ' "$SSH_LOG" | tr '\n' ' ')" "restart2 health moved-check rollback-swap health"
    expect "it says what only the kept database holds" "$OUT" "is only in /opt/hohenheim/hohenheim.db.rolled-back-"
    expect "it ends saying it rolled back" "$OUT" "was rolled back: testbox runs the previous jar, settings and database again"
    expect "it prunes no preflight" "$(cat "$SSH_LOG")" "prune" no
fi
# 2b. A second restart that itself fails is judged by the probe, and rolls back the same way.
if OUT="$(FAKE_RESTART=fail FAKE_HEALTH=second-start run_lane testbox "$JAR" --health-timeout 4 2>&1)"; then
    no "a failing second restart ends failed"
else
    expect "the failed restart is a warning, the probe decides" "$OUT" "systemctl restart did not report success; the health probe decides"
    expect "and it rolls back by itself" "$(/usr/bin/grep -v '^scp ' "$SSH_LOG" | tr '\n' ' ')" "restart2 health moved-check rollback-swap health"
fi
# 3. The rollback's own probe fails too: it says what the service logged last and keeps every file.
if OUT="$(FAKE_HEALTH=never run_lane testbox "$JAR" --health-timeout 4 2>&1)"; then
    no "a rollback that does not come back ends failed"
else
    REFUSAL="$(printf '%s\n' "$OUT" | sed -n '/^REFUSED/,$p')"
    expect "the failure is the rollback's own probe" "$REFUSAL" "the rollback's health probe never answered 200 within 4s"
    expect "it carries what the service logged last" "$REFUSAL" "BOOT FAILED: something"
    expect "it says everything stays on disk" "$REFUSAL" "Everything stays on disk: /root/hohenheim-preflight-"
    expect "naming the kept database" "$REFUSAL" "the newer one at /opt/hohenheim/hohenheim.db.rolled-back-"
    expect "the staged copies go all the same" "$(cat "$SSH_LOG")" "cleanup"
    expect "but never the preflight it would roll back from" "$(cat "$CLEANUP_SCRIPT")" "hohenheim-preflight-" no
    expect "it names the preflight as the way back" "$OUT" \
        "left on the host: /root/hohenheim-preflight-"
    expect "no rolled-back claim" "$OUT" "FAILED: the deploy" no
fi
# 4. A probe whose connection drops is asked again; a dropped connection alone never rolls back.
OUT="$(FAKE_HEALTH=drop-once run_lane testbox "$JAR" 2>&1)" || no "a probe dropped once is asked again and the lane ends green"
expect "the dropped ask is said" "$OUT" "could not ask debian@testhost for its health (the connection failed, ask 1 of 3); asking again"
expect "a dropped ask is never a rollback" "$(cat "$SSH_LOG")" "rollback-swap" no
if OUT="$(FAKE_HEALTH=drop run_lane testbox "$JAR" 2>&1)"; then
    no "a host that cannot be asked ends failed"
else
    expect "it was asked three times" "$OUT" "ask 2 of 3); asking again"
    expect "it says it could not ask and rolled nothing back" "$OUT" \
        "could not be asked whether hohenheim answers (the connection failed 3 times),"
    expect "naming the jar in place" "$OUT" "so nothing was rolled back: the new jar is in place"
    expect "nothing was rolled back" "$(cat "$SSH_LOG")" "rollback-swap" no
fi
# 5. The automatic rollback refused over moved workloads says the NEW build still runs, and what to do.
if OUT="$(FAKE_HEALTH=new-jar FAKE_MOVED='1 web' run_lane testbox "$JAR" --health-timeout 4 2>&1)"; then
    no "an automatic rollback over moved workloads ends failed"
else
    expect "it says the new build still runs" "$OUT" "hohenheim still runs the NEW build (/opt/hohenheim/hohenheim-server.jar), which did not answer; nothing was rolled back."
    expect "and names both ways on" "$OUT" "--rollback testbox --preflight /root/hohenheim-preflight-"
    expect "nothing was swapped" "$(cat "$SSH_LOG")" "rollback-swap" no
fi
# 6. A rollback that stops midway leaves the service stopped and says what is in place; a dropped one says so.
if OUT="$(FAKE_HEALTH=new-jar FAKE_AT_SWAP=midway run_lane testbox "$JAR" --health-timeout 4 2>&1)"; then
    no "a rollback stopped midway ends failed"
else
    expect "it says the service is left stopped" "$OUT" "the rollback stopped midway; hohenheim is left STOPPED"
    expect "and exactly what is in place" "$OUT" "NO database is in place: the newer one is (partly) at /opt/hohenheim/hohenheim.db.rolled-back-"
    expect "with what the host said" "$OUT" "Input/output error"
    expect "no health was claimed" "$OUT" "healthy on the older jar" no
fi
if OUT="$(FAKE_HEALTH=new-jar FAKE_AT_SWAP=drop run_lane testbox "$JAR" --health-timeout 4 2>&1)"; then
    no "a rollback whose connection drops ends failed"
else
    expect "a dropped rollback says the host goes on alone" "$OUT" "its report never came back. The"
fi

# --- 5. refusal: the host does not report current ---------------------------

# The lane judges what IT deployed: a host running another hohenheim commit than the jar is not finished.
if OUT="$(FAKE_DEPLOYED=other-jar run_lane testbox "$JAR" 2>&1)"; then
    no "a host that runs another jar than the lane deployed is refused"
else
    expect "the refusal names the state" "$OUT" "does not run the jar this lane deployed for every repo"
    expect "it names what runs and what was deployed" "$OUT" "hohenheim runs abcdef01, this lane deployed 12345678"
    expect "a deploy that is not finished prunes no preflight" "$(cat "$SSH_LOG")" "prune" no
    expect "a lane failed after its swap still removes its staged copies" "$(cat "$SSH_LOG")" "cleanup"
    expect "the rehearsal copy among them" "$(cat "$CLEANUP_SCRIPT")" "rm -rf '/opt/hohenheim-rehearse-"
    expect "and says the preflight is its way back" "$OUT" "tools/deploy-host.sh --rollback testbox --preflight"
fi
if OUT="$(FAKE_DEPLOYED=mixed run_lane testbox "$JAR" 2>&1)"; then
    no "a host whose modules of one repo come from several builds is refused"
else
    expect "it names the mixed repo, though its first module is the jar's" "$OUT" "zenit=inconsistent"
fi
if OUT="$(FAKE_DEPLOYED=more run_lane testbox "$JAR" 2>&1)"; then
    no "a host that runs a repo the jar does not hold is refused"
else
    expect "it names the repo the jar lacks" "$OUT" "plumage runs there and is not in the jar this lane deployed"
fi

# How the deployed commit stands to its origin is said, never judged: histories rewritten after the build ended six
# good live deploys as FAILED (2026-12-29), a commit no origin has is one more such word.
for state in rewritten stuck; do
    OUT="$(FAKE_DEPLOYED=$state run_lane testbox "$JAR" 2>&1)" || no "the jar's own build ends green, origin $state"
    STEP11="$(printf '%s\n' "$OUT" | sed -n '/^== 11\./,/^== 12\./p')"
    expect "origin $state: the build is the one deployed" "$STEP11" "runs this lane's build, no restart pending"
    expect "origin $state: and the lane goes on to its end" "$(cat "$SSH_LOG")" "prune"
    case "$state" in
        rewritten)
            expect "a diverged origin is said" "$STEP11" "said and not judged: hohenheim (diverged: 4 pushed-only"
            expect "so is one that no longer knows the commit" "$STEP11" "zenit (unknown-commit" ;;
        stuck) expect "a commit never published is said" "$STEP11" "hohenheim (deployed-ahead" ;;
    esac
done

# hohenheim pushed again between the build and the deploy: the host runs exactly the jar, so the lane ends green with
# a note, removes its staged copies and prunes (Gobelijn, 2026-12-17 04:40, ended FAILED and kept its copies).
OUT="$(FAKE_DEPLOYED=hohenheim-ahead run_lane testbox "$JAR" 2>&1)" || no "a newer hohenheim push after the build exits 0"
STEP11="$(printf '%s\n' "$OUT" | sed -n '/^== 11\./,/^== 12\./p')"
expect "the newer push is a note" "$STEP11" "NOTE: the host runs exactly this build"
expect "naming hohenheim" "$STEP11" "ships them): hohenheim"
expect "and the lane removes its staged copies" "$(/usr/bin/grep -v '^scp ' "$SSH_LOG" | tr '\n' ' ')" "cleanup prune"

# An UPSTREAM repo pushed after the build fetched it is a warning, never a refusal:
# the jar is exactly the pushed heads it was built from. Only step 10, where the host
# runs this build, can say so.
OUT="$(FAKE_DEPLOYED=upstream-ahead run_lane testbox "$JAR" 2>&1)" || no "an upstream pushed-ahead lane exits 0"
STEP11="$(printf '%s\n' "$OUT" | sed -n '/^== 11\./,/^== 12\./p')"
expect "an upstream pushed-ahead after the swap is reported as a note" "$STEP11" \
    "NOTE: the host runs exactly this build"
expect "and names the repo" "$STEP11" "ships them): zenit"
if [ "$(printf '%s\n' "$OUT" | /usr/bin/grep -c 'were pushed after it fetched them')" = "1" ]; then
    ok "the pushed-after-build warning comes from step 11 alone"
else
    no "the pushed-after-build warning comes from step 11 alone"
fi

# Unpushed local commits (hohenheim's own included) are in no deploy of pushed heads:
# a warning naming the count, never a refusal; a lagging checkout is not even that.
OUT="$(FAKE_DEPLOYED=unpushed run_lane testbox "$JAR" 2>&1)" || no "a lane beside unpushed local commits exits 0"
expect "unpushed local commits are a warning" "$OUT" "WARNING: local checkouts hold unpushed commits"
expect "naming repo and count" "$OUT" "pushed heads carries: hohenheim (2)"

# --- 5a. refusal: the target works at something the restart would cut off -----

OUT="$(run_lane testbox "$JAR" 2>&1)" || no "a quiet target is deployed to"
expect "a quiet target is said to be quiet" "$OUT" "nothing there that the restart would cut off"
expect "and what its own database cannot know" "$OUT" "what another server sends through an address served here is not in it"
cp "$BUSY_SCRIPT" "$WORK/busy-quiet.sh"
if OUT="$(FAKE_BUSY=sending run_lane testbox "$JAR" 2>&1)"; then
    no "a target sending a backup is refused"
else
    expect "the refusal names what is busy" "$OUT" "REFUSED: testbox is busy: backup 7 of merlina shop is being sent"
    expect "and says what was changed" "$OUT" "Nothing was uploaded"
    expect "and the way to go on" "$OUT" "--despite-busy"
    expect "nothing was uploaded to it" "$(cat "$SSH_LOG")" "scp " no
fi
if OUT="$(FAKE_BUSY=late run_lane testbox "$JAR" 2>&1)"; then
    no "work begun during the rehearsal is refused right before the swap"
else
    expect "it names the release" "$OUT" "busy: release 31 has not finished"
    expect "before anything was swapped" "$OUT" "Nothing was swapped"
    expect "the rehearsal had run" "$(cat "$SSH_LOG")" "rehearse"
    expect "the swap had not" "$(cat "$SSH_LOG")" "swap" no
    expect "and its staged copies are gone" "$(cat "$SSH_LOG")" "cleanup"
fi
for state in unreadable drop; do
    if OUT="$(FAKE_BUSY=$state run_lane testbox "$JAR" 2>&1)"; then
        no "a target that cannot be asked is never taken for quiet ($state)"
    else
        expect "it says that it is unknown ($state)" "$OUT" "whether it is busy is UNKNOWN"
        expect "and never that it is quiet ($state)" "$OUT" "nothing there that the restart would cut off" no
    fi
done
OUT="$(FAKE_BUSY=sending run_lane testbox "$JAR" --despite-busy "the shop's backup is made anew tonight" 2>&1)" \
    || no "a reason goes on"
expect "the reason is said" "$OUT" "going on although testbox is busy, because: the shop's backup is made anew tonight"
expect "and kept in the runbook entry" "$(printf '%s\n' "$OUT" | sed -n '/^## Deploy/,$p')" \
    "Went on although busy (nothing was uploaded; backup 7 of merlina shop is being sent"
OUT="$(FAKE_BUSY=borg run_lane testbox "$JAR" 2>&1)" || no "a Borg backup never holds a deploy"
expect "it is said to go on by itself" "$OUT" "goes on by itself through the restart: backup 8 of mail"
for reason in "" "--dry-run"; do
    if OUT="$(run_lane testbox "$JAR" --despite-busy "$reason" 2>&1)"; then
        no "--despite-busy without a reason is refused"
    else
        expect "--despite-busy asks for the reason ('$reason')" "$OUT" "takes the reason, in words"
    fi
done

# The question itself, on a real SQLite database of the columns it reads.
BUSY_DB="$WORK/busy.db"
sqlite3 "$BUSY_DB" "
CREATE TABLE instances (id INTEGER, name TEXT, status TEXT, updated_at, deleted_at);
CREATE TABLE backup_targets (id INTEGER, kind TEXT);
CREATE TABLE instance_backups (id INTEGER, instance_id INTEGER, target_id INTEGER, status TEXT, updated_at);
CREATE TABLE database_dumps (id INTEGER, database_name TEXT, target_id INTEGER, status TEXT, updated_at);
CREATE TABLE release_operations (id INTEGER, finished_at, updated_at);
INSERT INTO instances VALUES (3, 'shop', 'running', 1, NULL), (4, 'mail', 'capturing', 1798519440000, NULL),
 (5, 'gone', 'capturing', 1, 5);
INSERT INTO backup_targets VALUES (1, 'hohenheim:s3'), (2, 'hohenheim:borg');
INSERT INTO instance_backups VALUES (7, 3, 1, 'uploading', 1798519440000), (8, 4, 2, 'uploading', NULL),
 (9, 3, 1, 'complete', 1);
INSERT INTO database_dumps VALUES (11, 'orders', 1, 'uploading', '2026-12-29 04:44:00.123'), (12, 'old', 1, 'failed', 1);
INSERT INTO release_operations VALUES (31, NULL, 1798519440000), (30, 1, 1);"
busy_asked() {
    sed "s#/opt/hohenheim/hohenheim.db#$1#" "$WORK/busy-quiet.sh" > "$WORK/busy-run.sh"
    { printf 'sudo() { while [ "$1" = -n ]; do shift; done; "$@"; }\n'; cat "$WORK/busy-run.sh"; } > "$WORK/busy-exec.sh"
    sh "$WORK/busy-exec.sh" 2>&1
}
OUT="$(busy_asked "$BUSY_DB")" || no "the question runs under POSIX sh"
expect "a backup being sent, with its app and its last write" "$OUT" \
    "busy backup 7 of shop is being sent, last written 2026-12-29 04:44 UTC"
expect "a Borg one goes on" "$OUT" "goes-on backup 8 of mail is being sent, last written at an unknown moment"
expect "a dump being sent" "$OUT" "busy dump 11 of database orders is being sent, last written 2026-12-29 04:44 UTC"
expect "an app being copied" "$OUT" "busy app 4 (mail) is being copied"
expect "a release under way" "$OUT" "busy release 31 has not finished"
if [ "$(printf '%s\n' "$OUT" | /usr/bin/grep -cE '^(busy|goes-on) ')" = 5 ]; then ok "nothing else is busy"
else no "nothing else is busy"; fi
expect "and that it was asked" "$OUT" "@@asked"
sqlite3 "$BUSY_DB" "DROP TABLE release_operations;"
OUT="$(busy_asked "$BUSY_DB" || true)"
expect "a database without one of the tables was not asked" "$OUT" "@@asked" no

# --- 5b. refusal: the host lacks room for the copies -------------------------

if OUT="$(FAKE_SPACE=short run_lane testbox "$JAR" 2>&1)"; then
    no "a host without room for the copies is refused"
else
    expect "the space refusal says why" "$OUT" "REFUSED: not enough free space on the host for the backup and rehearsal copies"
    expect "the space refusal names free and needed" "$OUT" "/: 488 MB free, 1.6 GB needed"
    expect "nothing was uploaded without room" "$(cat "$SSH_LOG")" "scp " no
    expect "no backup was started without room" "$(cat "$SSH_LOG")" "backup" no
fi
if OUT="$(FAKE_SPACE=opt-short run_lane testbox "$JAR" 2>&1)"; then
    no "a host whose /opt lacks room is refused"
else
    REFUSAL="$(printf '%s\n' "$OUT" | /usr/bin/grep '^REFUSED')"
    expect "a separate filesystem is judged on its own" "$REFUSAL" "/opt: 488 MB free"
    expect "a filesystem with room is not named short" "$REFUSAL" " /: " no
fi
# --- 5c. refusal: no control database file ----------------------------------

if OUT="$(FAKE_DBFILE=absent run_lane testbox "$JAR" 2>&1)"; then
    no "a missing control database is refused"
else
    expect "the refusal names the missing file" "$OUT" "no control database file at /opt/hohenheim/hohenheim.db"
    expect "nothing was uploaded without it" "$(cat "$SSH_LOG")" "scp " no
fi


# --- 6. argument refusals ---------------------------------------------------

if OUT="$(run_lane nosuchbox "$JAR" 2>&1)"; then
    no "an unknown target is refused"
else
    expect "the unknown target lists the known ones" "$OUT" "unknown deployment target"
    expect "the known root target is named" "$OUT" "rootbox"
    expect "the known sudo target is named" "$OUT" "testbox"
fi

if OUT="$(run_lane badkeep "$JAR" 2>&1)"; then
    no "a retention below one is refused"
else
    expect "the bad retention is named" "$OUT" "keepPreflights must be a whole number of at least 1"
fi

if OUT="$(run_lane testbox "$WORK/absent.jar" 2>&1)"; then
    no "an absent jar is refused"
else
    expect "the absent jar is named" "$OUT" "No such jar"
fi

if OUT="$(run_lane testbox 2>&1)"; then
    no "a missing jar argument is refused"
else
    expect "the missing jar argument is named" "$OUT" "name the local jar"
fi

if OUT="$(run_lane testbox "$JAR" --health-timeout soon 2>&1)"; then
    no "a non-numeric health timeout is refused"
else
    expect "the bad timeout is named" "$OUT" "whole seconds"
fi

if OUT="$(run_lane testbox "$JAR" --skip-second-restart 2>&1)"; then
    no "there is no way to skip the second restart"
else
    expect "an unknown flag is refused" "$OUT" "Unknown option: --skip-second-restart"
fi

# --- 7. root targets skip sudo ----------------------------------------------

OUT="$(run_lane rootbox "$JAR")" || no "the root lane exits 0"
expect "a root ssh user needs no sudo" "$OUT" "privilege: none needed"
expect "a target's own retention is used" "$(cat "$PRUNE_SCRIPT")" "keep=2"
OUT="$(run_lane rootbox "$JAR" --dry-run)" || no "the root dry run exits 0"
expect "root still drops to the service user for the rehearsal" "$OUT" "runuser -u 'hohenheim' -- "
OUT="$(run_lane testbox "$JAR" --dry-run)" || no "the sudo dry run exits 0"
expect "a sudo box runs the rehearsal as the service user through sudo" "$OUT" "sudo -n -u 'hohenheim' "

# --- 8. the dry run executes nothing ----------------------------------------

OUT="$(run_lane testbox "$JAR" --dry-run)" || no "the dry run exits 0"
expect "the dry run prints its plan" "$OUT" "PLAN: ssh debian@testhost"
expect "the dry run plans the rehearsal" "$OUT" "--rehearse-migrations"
expect "the dry run plans the removal of its staged copies" "$OUT" "rm -rf '/opt/hohenheim-rehearse-"
expect "and never says it removed them" "$OUT" "removed the staged copies" no
expect "the dry run plans the helper's ask" "$OUT" "--helper-level"
expect "and says when it would level it" "$OUT" "PLAN: when the installed helper is older than the one the new jar ships"
if [ -s "$SSH_LOG" ]; then
    no "the dry run executed nothing (ssh.log is not empty)"
else
    ok "the dry run executed nothing"
fi

# --- 9. rollback mode -------------------------------------------------------

OUT="$(run_lane --rollback testbox --preflight /root/hohenheim-preflight-20260902-wave4)" \
    || no "rollback mode exits 0"
expect "rollback swaps the preflight jar back" "$OUT" "Rollback: /root/hohenheim-preflight-20260902-wave4/rollback.jar"
expect "rollback probes health too" "$OUT" "Health probe after the rollback (up to 120s"
expect "rollback restores the database the swapped deploy stopped at" "$OUT" \
    "database restored from /root/hohenheim-preflight-20260902-wave4/hohenheim.db.at-swap"
expect "an asked rollback makes no claim about the newer jar's data" "$OUT" "data written by the newer jar" no
expect "rollback keeps a newer helper" "$OUT" "the privileged helper is left as it is"
expect "rollback never asks or levels the helper" "$(cat "$SSH_LOG")" "helper-" no
expect "rollback did the swap" "$(cat "$SSH_LOG")" "rollback-swap"
expect "and the newer jar's class-data archive goes" "$(cat "$REMOTE_SCRIPTS")" \
    "rm -f '/opt/hohenheim/hohenheim-server.jsa'"
expect "rollback stages the settings the older jar read" "$(cat "$REMOTE_SCRIPTS")" \
    "cp -a '/root/hohenheim-preflight-20260902-wave4/settings' '/opt/hohenheim/settings.rollingback-"
expect "rollback keeps the newer settings aside" "$(cat "$REMOTE_SCRIPTS")" \
    "mv -T '/opt/hohenheim/settings' '/opt/hohenheim/settings.rolled-back-"
if [[ "$(cat "$REMOTE_SCRIPTS")" =~ settings\.rolled-back-[0-9]{8}-[0-9]{6}-[0-9]{9} ]]; then
    ok "the stamp carries nanoseconds"
else
    no "the stamp carries nanoseconds"
fi
expect "rollback first reads what moved since the preflight" "$(cat "$SSH_LOG")" "moved-check"
expect "rollback compares against the preflight's database copy" "$(cat "$REMOTE_SCRIPTS")" \
    "pre='/root/hohenheim-preflight-20260902-wave4/hohenheim.db.at-swap'"
expect "rollback says nothing moved" "$OUT" "nothing moved onto Hohenheim folders since the preflight"
OUT="$(FAKE_AT_SWAP=absent run_lane --rollback testbox --preflight /root/test)" || no "a rollback before any swap exits 0"
expect "a deploy that stopped before its swap leaves the database" "$OUT" "the deploy stopped before its swap (no /root/test/hohenheim.db.at-swap)"
expect "and claims no restore" "$OUT" "database restored" no
OUT="$(FAKE_EARLIER=$'20261206-050000-000000001' run_lane --rollback testbox --preflight /root/test)" \
    || no "a second rollback exits 0"
expect "a second rollback says it is the second" "$OUT" "this is rollback 2 from /root/test (earlier: 20261206-050000-000000001)"
expect "and what the database it puts aside is" "$OUT" "the one an earlier rollback restored, with what the older jar wrote since"
expect "a rollback records itself in the preflight" "$(cat "$ROLLBACK_SCRIPT")" "tee -a '/root/test/rollbacks'"

# --- 9b. rollback refused after a volume move (R14) ---------------------------

if OUT="$(FAKE_MOVED=$'1 web\n3 dbengine-mysql-local' run_lane --rollback testbox --preflight /root/test)"; then
    no "a rollback over moved workloads is refused"
else
    expect "the refusal names each moved workload" "$OUT" "instance 1 web"
    expect "the refusal names the moved database server's engine" "$OUT" "instance 3 dbengine-mysql-local"
    expect "the refusal says the way is forward" "$OUT" "The way back is forward"
    expect "the refusal names the override" "$OUT" "--rollback-despite-moves"
    expect "nothing was swapped" "$(cat "$SSH_LOG")" "rollback-swap" no
fi
OUT="$(FAKE_MOVED='1 web' run_lane --rollback testbox --preflight /root/test --rollback-despite-moves)" \
    || no "the override rolls back all the same"
expect "the override says what it serves empty" "$OUT" "rolling back despite these moves"
expect "the override did the swap" "$(cat "$SSH_LOG")" "rollback-swap"

if OUT="$(run_lane --rollback testbox 2>&1)"; then
    no "rollback without --preflight is refused"
else
    expect "rollback names the missing flag" "$OUT" "--rollback needs --preflight"
fi

# --- 10. failed rollback and unreadable migration ledger are not success -----

if OUT="$(FAKE_HEALTH=never run_lane --rollback testbox --preflight /root/test)"; then
    no "an unhealthy rollback fails"
else
    expect "rollback failure says what the service logged" "$OUT" "never answered 200 within 120s. What hohenheim logged last:"
fi
if OUT="$(FAKE_AT_SWAP=bad run_lane --rollback testbox --preflight /root/test 2>&1)"; then
    no "a rollback onto a damaged database copy is refused"
else
    expect "a damaged copy is named with what the check said" "$OUT" "fails its integrity check (*** in database main ***)"
    expect "and nothing was changed" "$OUT" "nothing was changed: hohenheim runs as it ran"
    expect "and no probe followed" "$(tr '\n' ' ' < "$SSH_LOG")" "rollback-swap health" no
fi

if OUT="$(FAKE_MIGRATIONS=unreadable run_lane testbox "$JAR")"; then
    no "an unreadable migration ledger fails"
else
    expect "the ledger failure is unknown, not no migrations" "$OUT" "migration outcome is unknown"
    expect "no false migration success" "$OUT" "no migrations applied by this deploy" no
fi

# --- 11. execute the generated swap under POSIX sh, with failing host tools ---
# These functions replace every mutating command; no host or real service exists.
OUT="$(run_lane testbox "$JAR")" || no "capture the generated swap"
cat > "$WORK/execute-swap.sh" <<'REMOTE'
set -e
sudo() { shift; "$@"; }
install() { :; }
systemctl() { printf 'service %s\n' "$1"; [ "$1" != stop ] || [ "$HUP" != yes ] || kill -HUP $$; }
sqlite3() { [ "$BREAK_AT" != backup ]; }
mv() { [ "$BREAK_AT" != move ]; }
stat() { return 1; }
sha256sum() { printf 'testhash jar\n'; }
. "$SWAP_SCRIPT"
REMOTE
for failure in backup move; do
    if OUT="$(BREAK_AT="$failure" sh "$WORK/execute-swap.sh" 2>&1)"; then
        no "$failure failure propagates"
    else
        expect "$failure failure restarts the installed jar" "$OUT" "service start"
        expect "$failure failure happened after the stop" "$OUT" "service stop"
    fi
done
OUT="$(BREAK_AT=none sh "$WORK/execute-swap.sh" 2>&1)" || no "a failed stat still starts the service"
expect "post-swap inspection failure still starts" "$OUT" "service start"
if [ "$(printf '%s\n' "$OUT" | /usr/bin/grep -c '^service start$')" = 1 ]; then
    ok "a successful swap starts only once"
else
    no "a successful swap starts only once"
fi
OUT="$(HUP=yes BREAK_AT=none sh "$WORK/execute-swap.sh" 2>&1)" || no "a swap hung up on in its window goes on"
expect "a hang-up in the window does not stop it: the new jar starts" "$OUT" "service start"
expect "settings inventory uses the same privilege as the copy" "$(cat "$REMOTE_SCRIPTS")" "sudo -n find "
expect "keyring existence is checked with privilege" "$(cat "$REMOTE_SCRIPTS")" "if sudo -n test -f "
OUT="$(run_lane --rollback testbox --preflight /root/test)" || no "capture the rollback"
expect "rollback can inspect its root-only preflight directory" "$(cat "$REMOTE_SCRIPTS")" "sudo -n test -f '/root/test/rollback.jar'"
expect "health requests have a network timeout" "$(cat "$REMOTE_SCRIPTS")" '--connect-timeout 2 --max-time "$request_timeout"'

# The generated rollback under POSIX sh: everything is staged and checked BEFORE the stop, the stopped window is renames
# only, a failure midway leaves the service stopped naming its phase, and a hang-up never stops the window halfway.
OUT="$(run_lane --rollback testbox --preflight /root/test)" || no "capture the generated rollback"
cat > "$WORK/execute-rollback.sh" <<'REMOTE'
sudo() { shift; "$@"; }
test() {
    case "$*" in
        "-f /root/test/hohenheim.db.at-swap") [ "$AT_SWAP" = yes ] ;;
        "-e /opt/hohenheim/hohenheim.db"|"-e /opt/hohenheim/hohenheim.db-wal") return 0 ;;
        "-e "*) return 1 ;;
        *) return 0 ;;
    esac
}
stat() { printf '2026-12-06 04:05:12.123456789 +0100\n'; }
sqlite3() { if [ "$BAD" = yes ]; then printf 'page 3 is never used\n'; else printf 'ok\n'; fi; }
for verb in chown chmod install; do eval "$verb() { printf '$verb %s\n' \"\$*\"; }"; done
tee() { printf 'tee %s\n' "$*" >&2; }
rm() { printf 'rm %s\n' "$*"; case "$*" in *"/tmp."*|*"/tmp/"*) command rm "$@" ;; esac; }
cp() { printf 'cp %s\n' "$*"; case "$*" in *"$BREAK_CP"*) return 1 ;; esac; }
mv() { printf 'mv %s\n' "$*"; case "$*" in *"$BREAK_MV"*) return 1 ;; esac; }
systemctl() { printf 'service %s\n' "$1"; [ "$1" != stop ] || [ "$HUP" != yes ] || kill -HUP $$; }
sha256sum() { :; }
. "$ROLLBACK_SCRIPT"
REMOTE
run_rollback() { BREAK_CP="${BREAK_CP:-no-such}" BREAK_MV="${BREAK_MV:-no-such}" sh "$WORK/execute-rollback.sh" 2>&1; }
order() { printf '%s\n' "$1" | /usr/bin/grep -E '^(cp |chown|service|mv |rm |@@(unchanged|left-stopped|start))' \
    | sed 's/-[0-9]\{8\}-[0-9]\{6\}-[0-9]\{9\}/-S/g' | tr '\n' '|'; }
OUT="$(AT_SWAP=yes BAD=no run_rollback)" || no "the rollback script runs under POSIX sh"
expect "copy, check, owner and staging before the stop; renames after it; one start" "$(order "$OUT")" \
"cp /root/test/hohenheim.db.at-swap /opt/hohenheim/hohenheim.db.restoring-S|\
chown --reference=/opt/hohenheim/hohenheim.db /opt/hohenheim/hohenheim.db.restoring-S|\
cp -a /root/test/settings /opt/hohenheim/settings.rollingback-S|service stop|\
mv -T /opt/hohenheim/settings /opt/hohenheim/settings.rolled-back-S|\
mv -T /opt/hohenheim/settings.rollingback-S /opt/hohenheim/settings|\
mv -T /opt/hohenheim/hohenheim.db /opt/hohenheim/hohenheim.db.rolled-back-S|\
mv -T /opt/hohenheim/hohenheim.db-wal /opt/hohenheim/hohenheim.db.rolled-back-S-wal|\
mv -T /opt/hohenheim/hohenheim.db.restoring-S /opt/hohenheim/hohenheim.db|\
mv -T /opt/hohenheim/hohenheim-server.jar.rollingback-S /opt/hohenheim/hohenheim-server.jar|\
rm -f /opt/hohenheim/hohenheim-server.jsa|service start|@@start 0|"
expect "the copy is checked read-only" "$(cat "$ROLLBACK_SCRIPT")" \
    "sqlite3 'file:/opt/hohenheim/hohenheim.db.restoring-"
expect "the swap moment is reported" "$OUT" "@@swapped-at 2026-12-06 04:05:12"
expect "the rollback records itself" "$OUT" "tee -a /root/test/rollbacks"
OUT="$(HUP=yes AT_SWAP=yes BAD=no run_rollback)" || no "a rollback hung up on in its window goes on"
expect "a hang-up in the window does not stop it" "$(order "$OUT")" "rm -f /opt/hohenheim/hohenheim-server.jsa|service start|@@start 0|"
if OUT="$(AT_SWAP=yes BAD=yes run_rollback)"; then
    no "a damaged copy fails the rollback script"
else
    expect "a damaged copy is removed and nothing stopped" "$(order "$OUT")" \
        "cp /root/test/hohenheim.db.at-swap /opt/hohenheim/hohenheim.db.restoring-S|rm -f /opt/hohenheim/hohenheim.db.restoring-S|@@unchanged 4|"
    expect "it says what the check said" "$OUT" "@@bad-copy page 3 is never used"
fi
if OUT="$(BREAK_CP='-a /root/test/settings' AT_SWAP=yes BAD=no run_rollback)"; then
    no "a failed settings staging fails the rollback script"
else
    expect "a failed staging stops nothing" "$(order "$OUT")" "service" no
    expect "and says nothing changed" "$OUT" "@@unchanged"
fi
if OUT="$(BREAK_MV='hohenheim.db.restoring-' AT_SWAP=yes BAD=no run_rollback)"; then
    no "a failed database rename fails the rollback script"
else
    expect "a failure midway never starts the older jar on no database" "$(order "$OUT")" "service start" no
    expect "it names the phase it stopped in" "$OUT" "@@left-stopped database-aside"
fi
if OUT="$(BREAK_MV='/opt/hohenheim/settings /opt/hohenheim/settings.rolled-back' AT_SWAP=yes BAD=no run_rollback)"; then
    no "a failed first rename fails the rollback script"
else
    expect "a failure before anything moved restarts the service as it was" "$OUT" "@@unchanged-restarted"
    expect "with one start" "$(order "$OUT")" "service stop|mv -T /opt/hohenheim/settings /opt/hohenheim/settings.rolled-back-S|service start|"
fi
OUT="$(AT_SWAP=no BAD=no run_rollback)" || no "the rollback script without a swap runs"
expect "no swap reached: the database is never moved" "$(order "$OUT")" "hohenheim.db" no
expect "and that is said" "$OUT" "@@not-swapped"

# The generated rehearsal under POSIX sh runs the jar in the running service's own environment, so the jar resolves the
# live database (ZENIT__DATABASE__URL included) as the service does.
OUT="$(run_lane testbox "$JAR")" || no "capture the generated rehearsal"
cat > "$WORK/execute-rehearse.sh" <<'REMOTE'
sudo() { while :; do case "$1" in -n) shift ;; -u) shift 2 ;; *) break ;; esac; done; "$@"; }
for verb in install sqlite3 chown cp; do eval "$verb() { :; }"; done
cd() { :; }
systemctl() {
    case "$*" in
        *MainPID*) printf '%s\n' "${PID:-42}" ;;
        *ExecStart*) printf '{ path=/nonexistent/java ; argv[]=java }\n' ;;
        *Environment*) printf 'JAVA_TOOL_OPTIONS=-Xmx1g ZENIT__DATABASE__URL=jdbc:sqlite:/declared.db\n' ;;
    esac
}
cat() { printf 'HOME=/root\000ZENIT__DATABASE__URL=jdbc:postgresql://db/hoh\000'; }
env() { while :; do case "$1" in *=*) export "$1"; shift ;; *) break ;; esac; done; "$@"; }
java() { printf 'java saw %s\n' "$ZENIT__DATABASE__URL"; }
. "$REHEARSE_SCRIPT"
REMOTE
OUT="$(sh "$WORK/execute-rehearse.sh" 2>&1)" || no "the rehearsal script runs under POSIX sh"
expect "the jar sees the running service's database url" "$OUT" "java saw jdbc:postgresql://db/hoh"
expect "and says whose environment it is" "$OUT" "@@environment of the running service (pid 42)"
OUT="$(PID=0 sh "$WORK/execute-rehearse.sh" 2>&1)" || no "the rehearsal script runs with the service stopped"
expect "a stopped service's declared environment is used" "$OUT" "java saw jdbc:sqlite:/declared.db"

# A responding server that never finishes its request must still exhaust the
# wall-clock budget. Exercise the emitted POSIX shell with a timeout-aware curl.
OUT="$(run_lane testbox "$JAR" --health-timeout 1)" || no "capture a one-second probe"
cat > "$WORK/execute-health.sh" <<'REMOTE'
sudo() { shift; "$@"; }
journalctl() { printf 'test journal\n'; }
curl() {
    while [ "$#" -gt 0 ]; do
        if [ "$1" = --max-time ]; then sleep "$2"; printf 000; return 28; fi
        shift
    done
    return 2
}
. "$HEALTH_SCRIPT"
REMOTE
START_SECONDS=$SECONDS
OUT="$(sh "$WORK/execute-health.sh")"
expect "a timed-out request is reported unhealthy" "$OUT" "@@unhealthy"
expect "a curl failure does not duplicate its 000 status" "$OUT" "000000" no
if [ "$((SECONDS - START_SECONDS))" -le 2 ]; then
    ok "one-second health budget bounds a hanging request"
else
    no "one-second health budget bounds a hanging request"
fi

# --- 12. execute the generated prune: the N newest stay, the current always ----
# The current preflight carries the OLDEST mtime here, so only its name keeps it.
OUT="$(run_lane testbox "$JAR" --preflight /root/hohenheim-preflight-20261012-040000)" || no "capture the prune"
cat > "$WORK/execute-prune.sh" <<'REMOTE'
sudo() { shift; "$@"; }
find() {
    printf '%s\n' '1000.5 /root/hohenheim-preflight-20261012-040000' \
        '9500.0 /root/not-a-preflight' \
        '9000.0 /root/hohenheim-preflight-20261011-a' '8000.0 /root/hohenheim-preflight-20261010-b' \
        '4000.0 /root/hohenheim-preflight-20261006-f' '7000.0 /root/hohenheim-preflight-20261009-c' \
        '6000.0 /root/hohenheim-preflight-20261008-d' '5000.0 /root/hohenheim-preflight-20261007-e'
}
rm() { printf 'rm %s\n' "$*"; }
. "$PRUNE_SCRIPT"
REMOTE
OUT="$(sh "$WORK/execute-prune.sh" 2>&1)" || no "the prune script runs under POSIX sh"
expect "the oldest is pruned" "$OUT" "rm -rf -- /root/hohenheim-preflight-20261006-f"
expect "the next oldest is pruned" "$OUT" "rm -rf -- /root/hohenheim-preflight-20261007-e"
expect "the second newest other is pruned" "$OUT" "rm -rf -- /root/hohenheim-preflight-20261010-b"
expect "the newest other is kept" "$OUT" "rm -rf -- /root/hohenheim-preflight-20261011-a" no
expect "the current preflight is never pruned" "$OUT" "rm -rf -- /root/hohenheim-preflight-20261012-040000" no
expect "a directory outside the pattern is never pruned" "$OUT" "not-a-preflight" no
if [ "$(printf '%s\n' "$OUT" | /usr/bin/grep -c '^rm ')" = 5 ]; then
    ok "exactly five preflights are pruned"
else
    no "exactly five preflights are pruned"
fi
expect "a pruned path is reported" "$OUT" "pruned /root/hohenheim-preflight-20261006-f"

# --- 13. the privileged helper is brought level between the two restarts ----

# An older helper: the installer the NEW jar carries runs in --helper-only mode with exactly the arguments
# --helper-level printed, each one a quoted word, and the step says what it did in one line.
OUT="$(FAKE_HELPER=old run_lane testbox "$JAR")" || no "the lane levelling an older helper exits 0"
expect "an older helper is levelled, in one line" "$OUT" "   helper 3 -> 15"
expect "the helper is levelled before the second restart" "$(/usr/bin/grep -v '^scp ' "$SSH_LOG" | tr '\n' ' ')" \
    "migrations-after helper-ask helper-level offline-command mount-wait restart2"
expect "the installer comes from the new jar in place" "$(cat "$LEVEL_SCRIPT")" \
    "-jar '/opt/hohenheim/hohenheim-server.jar' --host-installer > \"\$f\""
expect "it runs as root with exactly the printed arguments" "$(cat "$LEVEL_SCRIPT")" \
    "sudo -n bash \"\$f\" '--helper-only' '--volume-root' '/srv/hoh volumes' '--area' '/mnt/it'\\''s' 2>&1"
OUT="$(FAKE_HELPER=none run_lane testbox "$JAR")" || no "the lane installing a missing helper exits 0"
expect "a missing helper is installed, in one line" "$OUT" "   no helper -> 15"

# A helper that cannot be levelled is a warning with the page's command, never a failed deploy or a rollback.
OUT="$(FAKE_HELPER=fail run_lane testbox "$JAR")" || no "a failed levelling still ends the deploy green"
expect "the failure is a warning naming what the installer said" "$OUT" \
    "WARNING: the helper could not be brought level (helper 3, this jar ships 15; the installer said: E: the helper could not be written)"
expect "and the command to run by hand" "$OUT" "Run this as root on debian@testhost: f=\$(mktemp) && java -jar"
expect "the deploy goes on to its second restart and its end" "$(cat "$SSH_LOG")" "prune"
expect "nothing is rolled back" "$OUT" "ROLLBACK (run these by hand" no
OUT="$(FAKE_HELPER=unasked run_lane testbox "$JAR")" || no "a jar that cannot answer still ends the deploy green"
expect "a jar that cannot say is a warning" "$OUT" "WARNING: the new jar did not say which helper testbox needs (Unknown option: --helper-level)"
expect "and nothing is levelled" "$(cat "$SSH_LOG")" "helper-level" no
OUT="$(FAKE_HELPER=newer run_lane testbox "$JAR")" || no "a newer helper leaves the deploy green"
expect "a newer helper is never taken back" "$OUT" "helper 16 is newer than the 15 this jar ships; left as it is"
expect "so nothing is levelled" "$(cat "$SSH_LOG")" "helper-level" no

# The offline command a person restores with comes with every deploy; failing to write it is a warning.
OUT="$(run_lane testbox "$JAR")" || no "the lane writing the offline command exits 0"
expect "the offline command is this jar's" "$OUT" "hohenheim-offline is the one this jar ships"
OUT="$(FAKE_OFFLINE=fail run_lane testbox "$JAR")" || no "an unwritten offline command still ends the deploy green"
expect "that is a warning naming why" "$OUT" \
    "WARNING: hohenheim-offline could not be written (Unknown option: --offline-command-only)"
expect "the deploy goes on to its end" "$(cat "$SSH_LOG")" "prune"

# The wait for the volume root's mount comes with every deploy too, for the root the jar names.
OUT="$(run_lane testbox "$JAR")" || no "the lane writing the wait exits 0"
expect "the service waits for its volume root" "$OUT" "starts after the mount of /srv/hoh volumes"
OUT="$(FAKE_WAIT_RC=1 run_lane testbox "$JAR")" || no "an unwritten wait still ends the deploy green"
expect "that is a warning" "$OUT" "WARNING: that "
expect "and the deploy goes on" "$(cat "$SSH_LOG")" "prune"

# The generated levelling under POSIX sh: the installer the jar printed receives the arguments as separate words, and
# an installer the jar could not print is never run.
OUT="$(FAKE_HELPER=old run_lane testbox "$JAR")" || no "capture the generated levelling"
cat > "$WORK/execute-level.sh" <<'REMOTE'
sudo() { while :; do case "$1" in -n) shift ;; -u) shift 2 ;; *) break ;; esac; done; "$@"; }
systemctl() { :; }
cd() { :; }
java() {
    case "$*" in
        *--host-installer*) [ "$BREAK_AT" != print ] || return 1; printf 'printf "installer-ran:%%s|" "$@"\n' ;;
    esac
}
. "$LEVEL_SCRIPT"
REMOTE
OUT="$(BREAK_AT=none sh "$WORK/execute-level.sh" 2>&1)" || no "the levelling script runs under POSIX sh"
expect "each argument arrives whole" "$OUT" \
    "installer-ran:--helper-only|installer-ran:--volume-root|installer-ran:/srv/hoh volumes|installer-ran:--area|installer-ran:/mnt/it's|"
expect "the installer's status is reported" "$OUT" "@@rc 0"
expect "the helper is asked again after" "$OUT" "installed 15"
OUT="$(BREAK_AT=print sh "$WORK/execute-level.sh" 2>&1)" || no "the levelling script runs when printing fails"
expect "an installer the jar did not print is never run" "$OUT" "installer-ran" no
expect "and that is said" "$OUT" "the new jar did not print its installer"
expect "with a failing status" "$OUT" "@@rc 1"
report
