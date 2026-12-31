#!/bin/sh
# hohenheim-backup: backs this computer up into its own place at a Hohenheim, every day.
#
# Hohenheim serves this file with the one line of a place's page (ComputerScript). What differs per place, and every
# sentence it says (SAY_*, in the language of whoever made the line), stands in the settings file beside it.
#
# AIDEV-NOTE: it runs on whatever computer somebody has: dash, and macOS with its bash 3.2 as sh, its LibreSSL and BSD
# tools. So POSIX sh alone, and no GNU option of sed, date, mktemp or stat.
#
# AIDEV-NOTE: Hohenheim never gets the passphrase nor the name of a file: what is told there is counted, never quoted.
set -u
umask 077

# hohenheim-files is this same program on a computer that only gets files back of another one's place: settings of its
# own, no timer, no backup.
PROGRAM=${0##*/}
# What `hohenheim-tell` answers with, beside 0 (ComputerReports).
LATER=75
FULL=76
ENDED=77

if [ "$(id -u)" -eq 0 ]; then
    CONF=/etc/$PROGRAM
    BIN=/usr/local/bin
else
    CONF="$HOME/.config/$PROGRAM"
    BIN="$HOME/.local/bin"
    # Set up for the whole computer: only its administrator reads those settings.
    if [ ! -f "$CONF/settings" ] && [ -d "/etc/$PROGRAM" ] && [ "${1:-}" != setup ]; then
        exec sudo "$0" "$@"
    fi
fi

say() {
    words=$1
    shift
    # shellcheck disable=SC2059 # the sentence is the format: Hohenheim wrote it, each %s one of our own
    printf "$words\n" "$@"
}

stop() {
    say "$@" >&2
    exit 1
}

have() {
    command -v "$1" >/dev/null 2>&1
}

# yes QUESTION...: whether the person says yes; the letters that do are part of the sentence's language.
yes() {
    say "$@"
    printf '> '
    read -r answer || return 1
    case $answer in
        [yYjJ]*) return 0 ;;
    esac
    return 1
}

# ---- The programs it needs -------------------------------------------------------------------------------------------

# Finds a Borg that speaks with Hohenheim's: 1.2 to 1.4. Homebrew is not on the path of what macOS starts by itself.
find_borg() {
    for each in "$(command -v borg 2>/dev/null)" /opt/homebrew/bin/borg /usr/local/bin/borg /usr/bin/borg; do
        if [ -n "$each" ] && [ -x "$each" ]; then
            case $("$each" --version 2>/dev/null) in
                "borg 1.2."* | "borg 1.4."*)
                    BORG=$each
                    return 0 ;;
            esac
        fi
    done
    return 1
}

as_root() {
    if [ "$(id -u)" -eq 0 ]; then
        "$@"
    elif have sudo; then
        sudo "$@"
    else
        stop "$SAY_NEEDS_ROOT" "$*"
    fi
}

programs() {
    missing=
    find_borg || missing=borg
    { have ssh && have ssh-keygen; } || missing="$missing ssh"
    have openssl || missing="$missing openssl"
    [ -n "$missing" ] || return 0
    if [ "$(uname -s)" = Darwin ]; then
        have brew || stop "$SAY_NEEDS_BREW"
        yes "$SAY_INSTALL" "brew install borgbackup" || stop "$SAY_NOTHING_DONE"
        brew install borgbackup || stop "$SAY_INSTALL_FAILED"
    elif have apt-get; then
        packages=$(names borgbackup openssh-client)
        yes "$SAY_INSTALL" "apt-get install$packages" || stop "$SAY_NOTHING_DONE"
        # shellcheck disable=SC2086 # the names are ours, one word each
        { as_root apt-get update -qq && as_root env DEBIAN_FRONTEND=noninteractive apt-get install -y -qq $packages; } \
            >"$WORK/install" 2>&1 || { cat "$WORK/install" >&2; stop "$SAY_INSTALL_FAILED"; }
    elif have dnf; then
        packages=$(names borgbackup openssh-clients)
        yes "$SAY_INSTALL" "dnf install$packages" || stop "$SAY_NOTHING_DONE"
        # shellcheck disable=SC2086
        as_root dnf install -y $packages || stop "$SAY_INSTALL_FAILED"
    elif have pacman; then
        packages=$(names borg openssh)
        yes "$SAY_INSTALL" "pacman -S$packages" || stop "$SAY_NOTHING_DONE"
        # shellcheck disable=SC2086
        as_root pacman -S --noconfirm --needed $packages || stop "$SAY_INSTALL_FAILED"
    elif have zypper; then
        packages=$(names borgbackup openssh-clients)
        yes "$SAY_INSTALL" "zypper install$packages" || stop "$SAY_NOTHING_DONE"
        # shellcheck disable=SC2086
        as_root zypper --non-interactive install $packages || stop "$SAY_INSTALL_FAILED"
    else
        stop "$SAY_NO_INSTALLER"
    fi
    find_borg || stop "$SAY_NO_BORG"
    { have ssh && have ssh-keygen && have openssl; } || stop "$SAY_INSTALL_FAILED"
}

# names BORG SSH: the packages of what is missing, which this system calls so
names() {
    for each in $missing; do
        case $each in
            borg) printf ' %s' "$1" ;;
            ssh) printf ' %s' "$2" ;;
            *) printf ' %s' "$each" ;;
        esac
    done
}

# ---- Speaking with Hohenheim -----------------------------------------------------------------------------------------

# way NAME [LINE...]: writes how ssh gets there. Borg knows the place by one name whichever way is taken, so it never
# asks whether its backups moved.
way() {
    to="$CONF/$1"
    shift
    {
        echo "Host hohenheim-backup"
        echo "  User backup"
        echo "  IdentityFile \"$CONF/key\""
        echo "  IdentitiesOnly yes"
        echo "  IdentityAgent none"
        echo "  HostKeyAlias hohenheim-backup"
        echo "  UserKnownHostsFile \"$CONF/known_hosts\""
        echo "  GlobalKnownHostsFile /dev/null"
        echo "  StrictHostKeyChecking yes"
        echo "  BatchMode yes"
        echo "  ConnectTimeout 10"
        echo "  ServerAliveInterval 30"
        echo "  ServerAliveCountMax 4"
        echo "  LogLevel ERROR"
        for line in "$@"; do
            echo "  $line"
        done
    } >"$to"
}

ways() {
    rm -f "$CONF/way-1" "$CONF/way-2"
    if [ -n "$DIRECT_HOST" ]; then
        way way-1 "HostName $DIRECT_HOST" "Port $DIRECT_PORT"
    fi
    if [ -n "$HTTPS_HOST" ]; then
        # What openssl says of the certificate is dropped: the host key above is what is checked. Without -quiet a line
        # that begins with a Q would end the connection.
        way way-2 "HostName $HTTPS_HOST" "Port $HTTPS_PORT" \
            "ProxyCommand openssl s_client -quiet -alpn hohenheim-backup -servername $HTTPS_HOST -connect $HTTPS_HOST:$HTTPS_PORT 2>/dev/null"
    fi
    echo "hohenheim-backup $HOST_KEY" >"$CONF/known_hosts"
}

# tell WHAT [NAME=VALUE...]: tells Hohenheim what this computer knows alone; its answer is said, its status returned
tell() {
    what=$1
    shift
    for line in "$@"; do
        echo "$line"
    done | ssh -F "$WAY" hohenheim-backup "hohenheim-tell $what" 2>"$WORK/ssh"
}

# heed: does what Hohenheim said with its yes: how many backups are kept, and to forget the place where it was put back
# since. Borg would refuse the older one for an attack, by what it remembers of the newer.
heed() {
    KEEP=$(sed -n 's/^keep=\([0-9]* [0-9]* [0-9]*\)$/\1/p' "$WORK/heard" | head -n 1)
    word=$(sed -n 's/^forget=\([0-9a-f]*\)$/\1/p' "$WORK/heard" | head -n 1)
    if [ -n "$word" ] && [ "$word" != "$(cat "$CONF/forgot" 2>/dev/null)" ]; then
        if [ -s "$CONF/passphrase" ] && [ -d "$CONF/.config/borg/security" ]; then
            say "$SAY_PUT_BACK"
        fi
        rm -rf "$CONF/.cache/borg" "$CONF/.config/borg/security"
        echo "$word" >"$CONF/forgot"
    fi
}

# reach ask|look: takes the first way that answers, and returns whether this computer may back up, or read, now
reach() {
    for WAY in "$CONF/way-1" "$CONF/way-2"; do
        [ -f "$WAY" ] || continue
        tell "$1" >"$WORK/heard"
        status=$?
        case $status in
            0)
                # Borg reads this as a shell would.
                export BORG_RSH="ssh -F '$WAY'"
                heed
                return 0 ;;
            "$FULL")
                export BORG_RSH="ssh -F '$WAY'"
                heed
                grep -v '^keep=\|^forget=' "$WORK/heard" >&2
                return "$FULL" ;;
            "$ENDED")
                cat "$WORK/heard" >&2
                ended
                return "$ENDED" ;;
            255)
                # One refused key is enough: more of them would be counted against whoever's house this is.
                if grep -q 'Permission denied' "$WORK/ssh"; then
                    say "$SAY_KEY_UNKNOWN" >&2
                    ended
                    return "$ENDED"
                fi ;;
            *)
                cat "$WORK/heard" >&2
                return "$LATER" ;;
        esac
    done
    say "$SAY_NO_ANSWER" "$PANEL" >&2
    return "$LATER"
}

# Its key was ended in Hohenheim: it stops asking, until a new line is run here.
ended() {
    : >"$CONF/ended"
    say "$SAY_STOPPED" >&2
}

borg_ready() {
    export BORG_REPO=ssh://hohenheim-backup/./backups
    # Its cache and what it remembers of the place stand beside the settings, and no backup holds them.
    export BORG_BASE_DIR="$CONF"
    export BORG_PASSCOMMAND="cat '$CONF/passphrase'"
    if [ "$(uname -s)" = Darwin ]; then
        export LC_ALL=en_US.UTF-8
    else
        export LC_ALL=C.UTF-8
    fi
}

# ---- One backup ------------------------------------------------------------------------------------------------------

# Whoever sits at it sees how far it is; nobody there, and what Borg says of a file it could not read is kept.
run_borg() {
    set -- create --json --exclude-caches --compression auto,zstd --exclude "pp:$CONF" \
        --exclude "sh:$CONF.before-*"
    if [ -t 2 ]; then
        set -- "$@" --progress
    fi
    set -- "$@" "::$(date +%Y-%m-%d-%H%M%S)"
    case $SCOPE in
        whole)
            if [ "$(uname -s)" = Darwin ]; then
                for each in /Users /Applications /Library /private/etc /usr/local /opt; do
                    [ -d "$each" ] && set -- "$@" "$each"
                done
                set -- "$@" --exclude 'sh:/Users/*/Library/Caches' --exclude 'sh:/Users/*/.Trash' \
                    --exclude pp:/Library/Caches
            else
                set -- "$@" /
                for each in /proc /sys /dev /run /tmp /var/tmp /var/cache /var/run /lost+found /mnt /media /swapfile \
                    /swap.img; do
                    set -- "$@" --exclude "pp:$each"
                done
                set -- "$@" --exclude 'sh:/home/*/.cache' --exclude pp:/root/.cache \
                    --exclude 'sh:/home/*/.local/share/Trash'
            fi ;;
        folders)
            old=$IFS
            IFS='
'
            # A folder's name is that name, whatever * or [ stands in it.
            set -f
            for each in $FOLDERS; do
                set -- "$@" "$(expanded "$each")"
            done
            set +f
            IFS=$old ;;
        *)
            set -- "$@" "$HOME" --exclude "pp:$HOME/.cache" --exclude "pp:$HOME/.local/share/Trash" \
                --exclude "pp:$HOME/Library/Caches" --exclude "pp:$HOME/.Trash" ;;
    esac
    if have caffeinate; then
        # A Mac that nobody touches would sleep in the middle of it.
        set -- caffeinate -i "$BORG" "$@"
    else
        set -- "$BORG" "$@"
    fi
    if [ -t 2 ]; then
        "$@" >"$WORK/told"
    else
        "$@" >"$WORK/told" 2>"$CONF/log"
    fi
}

expanded() {
    case $1 in
        '~') echo "$HOME" ;;
        '~/'*) echo "$HOME/${1#??}" ;;
        *) echo "$1" ;;
    esac
}

# One at a time: whoever runs it by hand while the daily one is at it hears so.
lock() {
    if ! mkdir "$CONF/running" 2>/dev/null; then
        other=$(cat "$CONF/running/pid" 2>/dev/null)
        if [ -n "$other" ] && kill -0 "$other" 2>/dev/null; then
            return 1
        fi
    fi
    echo $$ >"$CONF/running/pid"
    LOCKED=1
}

back_up() {
    lock || { say "$SAY_BUSY" >&2; return "$LATER"; }
    borg_ready
    reach ask
    status=$?
    if [ "$status" -eq "$FULL" ]; then
        # Whoever chose to keep fewer in the panel makes room this way; the next hour asks again.
        thin
        return "$LATER"
    fi
    [ "$status" -eq 0 ] || return "$status"
    began=$(date +%s)
    run_borg
    status=$?
    seconds=$(($(date +%s) - began))
    # Borg ends with 1, or a number from 100 on, where it made the backup and could not read some of the files.
    if [ "$status" -eq 0 ]; then
        word=finished
    elif [ "$status" -eq 1 ] || { [ "$status" -ge 100 ] && [ "$status" -le 127 ]; }; then
        word=unread
    else
        word=failed
    fi
    files=$(sed -n 's/.*"nfiles": *\([0-9][0-9]*\).*/\1/p' "$WORK/told" | head -n 1)
    tell "$word" "files=$files" "seconds=$seconds" "code=$status"
    heard=$?
    # Told without seen is no backup: it is made again.
    [ "$word" = failed ] || [ "$heard" -eq 0 ] || word=unseen
    echo "$(date +%s) $word ${files:-0}" >"$CONF/result"
    if [ "$word" = failed ]; then
        say "$SAY_FAILED" "$status" >&2
        return 1
    fi
    if [ "$word" = unseen ]; then
        say "$SAY_NOT_SEEN" >&2
        return 1
    fi
    date +%s >"$CONF/last"
    if [ "$word" = unread ]; then
        say "$SAY_UNREAD" "$files"
    else
        say "$SAY_FINISHED" "$files"
    fi
    thin
    look_back
    return 0
}

# thin: marks the old backups its keep rules let go of as removed. It frees nothing: Hohenheim does, days later.
thin() {
    [ -n "$KEEP" ] && [ "$KEEP" != "0 0 0" ] || return 0
    # shellcheck disable=SC2086 # three numbers
    set -- $KEEP
    "$BORG" prune --list --glob-archives '[0-9][0-9][0-9][0-9]-[0-9][0-9]-*' --keep-daily "$1" --keep-weekly "$2" \
        --keep-monthly "$3" 2>"$WORK/thinned" || { cat "$WORK/thinned" >&2; return 1; }
    tell thinned "removed=$(grep -c '^Pruning archive' "$WORK/thinned")"
}

# look_back: once a month, whether the newest backup still opens: its whole list of files is read
look_back() {
    at=$(cat "$CONF/looked" 2>/dev/null)
    [ $(($(date +%s) - ${at:-0})) -ge 2592000 ] || return 0
    newest=$("$BORG" list --short --last 1 2>/dev/null) || return 0
    if [ -n "$newest" ] && "$BORG" list "::$newest" >/dev/null 2>&1; then
        date +%s >"$CONF/looked"
        tell opened </dev/null
    fi
}

# due: whether none was made since the last DAILY_AT (seconds into the day) that has been. Asked every hour, so a
# computer that was off, and one whose backup failed, makes it up.
due() {
    [ ! -f "$CONF/ended" ] || return 1
    last=$(cat "$CONF/last" 2>/dev/null)
    # shellcheck disable=SC2046 # four numbers
    set -- $(date '+%s 1%H 1%M 1%S')
    at=$(($1 - ($2 - 100) * 3600 - ($3 - 100) * 60 - ($4 - 100) + DAILY_AT))
    [ "$1" -ge "$at" ] || at=$((at - 86400))
    [ "${last:-0}" -lt "$at" ]
}

# ---- What runs it ----------------------------------------------------------------------------------------------------

timer() {
    if [ "$(uname -s)" = Darwin ]; then
        launchd_timer
    elif [ "$(id -u)" -eq 0 ] && [ -d /run/systemd/system ]; then
        systemd_timer /etc/systemd/system
    elif [ "$(id -u)" -ne 0 ] && systemctl --user show-environment >/dev/null 2>&1; then
        systemd_timer "$HOME/.config/systemd/user" --user
        # So that it runs while nobody is signed in, too; not every system lets a person say that of himself.
        if ! loginctl --no-ask-password enable-linger "$(id -un)" >/dev/null 2>&1; then
            { have sudo && yes "$SAY_ALWAYS" && sudo loginctl enable-linger "$(id -un)"; } || say "$SAY_SIGNED_IN_ONLY"
        fi
    elif have crontab; then
        { crontab -l 2>/dev/null | grep -v "$PROGRAM"; echo "30 * * * * \"$BIN/$PROGRAM\" due"; } | crontab - \
            || say "$SAY_NO_TIMER" "$BIN/$PROGRAM due"
    else
        say "$SAY_NO_TIMER" "$BIN/$PROGRAM due"
    fi
}

systemd_timer() {
    units=$1
    shift
    mkdir -p "$units"
    cat >"$units/$PROGRAM.service" <<END
[Unit]
Description=Back up this computer into Hohenheim

[Service]
Type=oneshot
ExecStart="$BIN/$PROGRAM" due
Nice=10
IOSchedulingClass=idle
END
    cat >"$units/$PROGRAM.timer" <<END
[Unit]
Description=Back up this computer into Hohenheim

[Timer]
OnCalendar=*-*-* *:30:00
Persistent=true

[Install]
WantedBy=timers.target
END
    chmod 644 "$units/$PROGRAM.service" "$units/$PROGRAM.timer"
    { systemctl "$@" daemon-reload && systemctl "$@" enable --quiet "$PROGRAM.timer" \
        && systemctl "$@" restart "$PROGRAM.timer"; } || say "$SAY_NO_TIMER" "$BIN/$PROGRAM due"
}

launchd_timer() {
    if [ "$(id -u)" -eq 0 ]; then
        agents=/Library/LaunchDaemons
        domain=system
    else
        agents="$HOME/Library/LaunchAgents"
        domain="gui/$(id -u)"
    fi
    label=be.elevenways.hohenheim-backup
    mkdir -p "$agents"
    cat >"$agents/$label.plist" <<END
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key><string>$label</string>
    <key>ProgramArguments</key><array><string>$BIN/$PROGRAM</string><string>due</string></array>
    <key>RunAtLoad</key><true/>
    <key>StartCalendarInterval</key><dict><key>Minute</key><integer>30</integer></dict>
    <key>ProcessType</key><string>Background</string>
</dict>
</plist>
END
    chmod 644 "$agents/$label.plist"
    launchctl bootout "$domain/$label" >/dev/null 2>&1
    launchctl bootstrap "$domain" "$agents/$label.plist" 2>/dev/null \
        || launchctl load -w "$agents/$label.plist" || say "$SAY_NO_TIMER" "$BIN/$PROGRAM due"
}

# ---- Connecting this computer ----------------------------------------------------------------------------------------

# setup SETTINGS: what the line of the page runs, the terminal as its input
setup() {
    given=$1
    # shellcheck source=/dev/null
    . "$given"
    say "$SAY_HELLO" "$NAME"
    programs
    if [ "$ONLY_FILES" -eq 0 ] && [ "$SCOPE" = whole ] && [ "$(id -u)" -ne 0 ]; then
        have sudo || stop "$SAY_NEEDS_ROOT" "sh"
        say "$SAY_ASKS_ROOT"
        sudo sh "$0" setup "$given"
        exit
    fi
    if [ "$ONLY_FILES" -eq 0 ] && [ "$SCOPE" = folders ]; then
        old=$IFS
        IFS='
'
        set -f
        for each in $FOLDERS; do
            [ -e "$(expanded "$each")" ] || stop "$SAY_NO_FOLDER" "$each"
        done
        set +f
        IFS=$old
    fi
    if [ -f "$CONF/settings" ] && ! grep -qxF "PLACE='$PLACE'" "$CONF/settings"; then
        yes "$SAY_OTHER_PLACE" || stop "$SAY_NOTHING_DONE"
        # Another place, another passphrase: this one is kept, nobody could open those backups without it.
        mv "$CONF" "$CONF.before-$(date +%Y%m%d%H%M%S)" || exit 1
    fi

    mkdir -p "$CONF"
    (umask 022 && mkdir -p "$BIN")
    rm -f "$WORK/key" "$WORK/key.pub"
    ssh-keygen -q -t ed25519 -N '' -C "hohenheim-backup" -f "$WORK/key" || exit 1
    printf '%s' "$CLAIM" >"$WORK/claim"
    answered=$(curl -sS -o /dev/null -w '%{http_code}' --data-urlencode "claim@$WORK/claim" \
        --data-urlencode "public_key@$WORK/key.pub" "$PANEL/connect")
    case $answered in
        200) ;;
        403) stop "$SAY_KEY_REFUSED" ;;
        # It may have the key or not: a new line ends whichever the place has.
        *) stop "$SAY_KEY_UNSURE" ;;
    esac
    mv "$WORK/key" "$CONF/key"
    mv "$WORK/key.pub" "$CONF/key.pub"
    rm -f "$CONF/ended"
    # What the claim opened is over; everything else is what each run reads.
    { grep -v '^CLAIM=' "$given"; echo "BORG='$BORG'"; } >"$CONF/settings"
    cp "$0" "$BIN/$PROGRAM" && chmod 755 "$BIN/$PROGRAM" || exit 1
    ways
    borg_ready
    reach look || exit
    say "$SAY_KEY_GIVEN"

    if [ "$BEGUN" -eq 1 ]; then
        open_with_passphrase
    else
        [ -s "$CONF/passphrase" ] || make_passphrase
        show_passphrase
        "$BORG" init --encryption=repokey 2>"$WORK/init" || { cat "$WORK/init" >&2; exit 1; }
    fi
    tell saved || exit 1
    if [ "$ONLY_FILES" -eq 1 ]; then
        say "$SAY_FILES_READY"
        say "$SAY_HELP_BACK" "$(called)" "$(called)"
        return
    fi

    timer
    say "$SAY_FIRST"
    back_up
    status=$?
    [ -t 2 ] && echo >&2
    [ "$status" -eq 0 ] || stop "$SAY_FIRST_FAILED"
    say "$SAY_DONE"
    say "$SAY_COMMANDS" "$(called)"
}

# called: what a person types to run this, from now on
called() {
    # Where Homebrew lies on the path, a person's own programs often do not.
    if ! have "$PROGRAM" && have brew && [ -w "$(brew --prefix)/bin" ]; then
        ln -sf "$BIN/$PROGRAM" "$(brew --prefix)/bin/$PROGRAM"
    fi
    if have "$PROGRAM"; then echo "$PROGRAM"; else echo "$BIN/$PROGRAM"; fi
}

# 25 letters of 31, none that is taken for another: 123 bits, made here and known to nobody else.
make_passphrase() {
    letters=$(LC_ALL=C tr -dc 'abcdefghjkmnpqrstuvwxyz23456789' </dev/urandom 2>/dev/null | head -c 25)
    [ "${#letters}" -eq 25 ] || stop "$SAY_NOTHING_DONE"
    echo "$letters" | sed 's/...../&-/g; s/-$//' >"$CONF/passphrase"
}

# Shown once, and nothing goes on before the person says where it ends: whoever only presses Enter saved nothing.
show_passphrase() {
    passphrase=$(cat "$CONF/passphrase")
    say "$SAY_PASSPHRASE"
    printf '\n    %s\n\n' "$passphrase"
    say "$SAY_PASSPHRASE_SAVE"
    while :; do
        say "$SAY_PASSPHRASE_CONFIRM"
        printf '> '
        read -r answer || stop "$SAY_NOTHING_DONE"
        [ "$answer" = "${passphrase##*-}" ] && break
    done
}

# The place holds backups already: this computer takes over, with the passphrase they were made with.
open_with_passphrase() {
    tried=0
    while :; do
        if [ -s "$CONF/passphrase" ]; then
            "$BORG" list --last 1 >/dev/null 2>"$WORK/open" && return 0
            grep -qi passphrase "$WORK/open" || { cat "$WORK/open" >&2; exit 1; }
            say "$SAY_PASSPHRASE_WRONG"
        fi
        tried=$((tried + 1))
        [ "$tried" -le 5 ] || { rm -f "$CONF/passphrase"; exit 1; }
        say "$SAY_PASSPHRASE_ASK"
        printf '> '
        stty -echo 2>/dev/null
        read -r answer
        heard=$?
        stty echo 2>/dev/null
        echo
        [ "$heard" -eq 0 ] || { rm -f "$CONF/passphrase"; exit 1; }
        echo "$answer" >"$CONF/passphrase"
    done
}

# ---- What a person asks ----------------------------------------------------------------------------------------------

settings() {
    [ -f "$CONF/settings" ] || { echo "$PROGRAM: not connected here" >&2; exit 1; }
    # shellcheck source=/dev/null
    . "$CONF/settings"
}

# backup_of DAY: the newest backup that begins so, a day or a day and a time as `list` shows them
backup_of() {
    [ -n "$1" ] || { say "$SAY_WHICH" "$PROGRAM list" >&2; return 1; }
    FOUND=$("$BORG" list --short --glob-archives "$(echo "$1" | tr -d ':' | tr ' ' '-')*" | tail -n 1)
    [ -n "$FOUND" ] || { say "$SAY_NO_SUCH" "$1" >&2; return 1; }
}

# open_backup DAY: the whole backup as a folder to copy from, nothing of it written to this computer
open_backup() {
    backup_of "$1" || return
    folder="$HOME/$FOUND"
    mkdir -p "$folder"
    if ! "$BORG" mount "::$FOUND" "$folder" 2>"$WORK/open"; then
        rmdir "$folder"
        say "$SAY_NO_MOUNT" "$PROGRAM restore $1" >&2
        return 1
    fi
    say "$SAY_OPENED" "$folder" "umount '$folder'"
}

# restore DAY [PATH...]: puts files back in a folder of their own beside the ones that are there, over none of them
restore() {
    backup_of "${1:-}" || return
    shift
    folder="$PWD/restored-$FOUND"
    mkdir "$folder" && cd "$folder" || return 1
    count=$#
    while [ "$count" -gt 0 ]; do
        case $1 in
            /*) set -- "$@" "${1#/}" ;;
            *) set -- "$@" "${HOME#/}/$1" ;;
        esac
        shift
        count=$((count - 1))
    done
    "$BORG" extract "::$FOUND" "$@" || { say "$SAY_NOT_RESTORED" "$folder" >&2; return 1; }
    say "$SAY_RESTORED" "$folder"
}

status_now() {
    if [ -f "$CONF/ended" ]; then
        say "$SAY_STOPPED"
    elif [ -s "$CONF/result" ]; then
        read -r at word files <"$CONF/result"
        # GNU and BSD spell a moment's date differently.
        at=$(date -d "@$at" '+%Y-%m-%d %H:%M' 2>/dev/null || date -r "$at" '+%Y-%m-%d %H:%M')
        case $word in
            finished) say "$SAY_LAST_FINISHED" "$at" "$files" ;;
            unread) say "$SAY_LAST_UNREAD" "$at" "$files" ;;
            unseen) say "$SAY_NOT_SEEN" ;;
            *) say "$SAY_LAST_FAILED" "$at"; cat "$CONF/log" 2>/dev/null ;;
        esac
    else
        say "$SAY_NONE_YET"
    fi
}

WORK=$(mktemp -d "${TMPDIR:-/tmp}/hohenheim-backup.XXXXXX") || exit 1
LOCKED=
KEEP=
leave() {
    rm -rf "$WORK"
    [ -z "$LOCKED" ] || rm -rf "$CONF/running"
}
trap leave EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

case ${1:-help} in
    setup)
        setup "$2" ;;
    run | due)
        settings
        if [ "$ONLY_FILES" -eq 1 ]; then
            say "$SAY_HELP_BACK" "$PROGRAM" "$PROGRAM"
            exit 1
        fi
        if [ "$1" = due ]; then
            due || exit 0
            back_up
            status=$?
            # Not now is no failure of this computer's: the next hour asks again.
            [ "$status" -ne "$LATER" ] || exit 0
            exit "$status"
        fi
        back_up ;;
    status)
        settings
        status_now ;;
    list | open | restore)
        settings
        borg_ready
        reach look || exit
        what=$1
        shift
        case $what in
            list) "$BORG" list --format '{time:%Y-%m-%d %H:%M}{NL}' ;;
            open) open_backup "${1:-}" ;;
            restore) restore "$@" ;;
        esac ;;
    *)
        settings
        [ "$ONLY_FILES" -eq 1 ] || say "$SAY_HELP" "$PROGRAM" "$PROGRAM"
        say "$SAY_HELP_BACK" "$PROGRAM" "$PROGRAM" ;;
esac
