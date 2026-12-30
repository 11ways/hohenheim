package be.elevenways.hohenheim.server.trap;

import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.common.time.Pace;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * The commands the pretend shell answers, each from memory; any other is not found.
 *
 * AIDEV-NOTE: what an attacker writes is only ever compared, counted and cut here, never used as a pattern, a path, an
 * address or a program. A command that would fetch or connect notes where to ({@link TrapEvent.Wanted}) and pretends.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class PretendCommands {

    private static final int NOT_FOUND = 127;
    private static final int CANNOT_RUN = 126;
    private static final Duration LONGEST_SLEEP = Duration.ofSeconds(5);
    private static final int LINES = 10;

    /** One command: reads its words and what is sent to it, answers, and returns its exit status. */
    @FunctionalInterface
    private interface Command {
        int run(@NonNull Call call) throws IOException;
    }

    /** One call of a command. */
    private record Call(@NonNull PretendShell shell, @NonNull String name, @NonNull List<String> words,
                        @NonNull PretendInput in, PretendShell.@NonNull Bounded out,
                        PretendShell.@NonNull Bounded err) {

        void say(@NonNull String line) {
            this.out.add(line + "\n");
        }

        int fail(@NonNull String words) {
            this.err.add(this.name + ": " + words + "\n");
            return 1;
        }

        boolean flag(char letter) {
            for (String word : this.words) {
                if (word.length() > 1 && word.charAt(0) == '-' && word.charAt(1) != '-' && word.indexOf(letter) > 0) {
                    return true;
                }
            }
            return false;
        }

        /** @return the words that are no options */
        @NonNull List<String> plain() {
            return this.words.stream().filter(word -> word.length() < 2 || word.charAt(0) != '-').toList();
        }

        @NonNull String path(@NonNull String word) {
            return this.shell.files().resolve(this.shell.folder(), word);
        }

        PretendFiles.@Nullable Node at(@NonNull String word) {
            return this.shell.files().at(this.path(word));
        }

        /** @return the text of the named files together, or what is sent; null when a file is not there, said */
        @Nullable String read(@NonNull List<String> files) throws IOException {
            if (files.isEmpty() || files.equals(List.of("-"))) {
                return this.in.all();
            }
            PretendShell.Bounded text = new PretendShell.Bounded();
            boolean missing = false;
            for (String file : files) {
                PretendFiles.Node node = this.at(file);
                if (node == null || node.folder()) {
                    this.fail(file + (node == null ? ": No such file or directory" : ": Is a directory"));
                    missing = true;
                } else if (file.equals("/etc/shadow") && !this.shell.root()) {
                    this.fail(file + ": Permission denied");
                    missing = true;
                } else {
                    text.add(node.content());
                }
            }
            return missing && text.toString().isEmpty() ? null : text.toString();
        }
    }

    private static final Map<String, Command> COMMANDS = commands();

    private PretendCommands() {
    }

    /** Answers one command, its name the first word. */
    static int run(@NonNull PretendShell shell, @NonNull List<String> words, @NonNull PretendInput in,
                   PretendShell.@NonNull Bounded out, PretendShell.@NonNull Bounded err) throws IOException {
        String name = words.getFirst();
        List<String> rest = List.copyOf(words.subList(1, words.size()));
        String base = name.substring(name.lastIndexOf('/') + 1);
        if (name.indexOf('/') >= 0) {
            String path = shell.files().resolve(shell.folder(), name);
            PretendFiles.Node node = shell.files().at(path);
            if (node != null) {
                return dropped(new Call(shell, name, rest, in, out, err), node);
            }
            if (!isProgramPath(path) || !COMMANDS.containsKey(base)) {
                err.add("-bash: " + name + ": No such file or directory\n");
                return NOT_FOUND;
            }
        }
        Command command = COMMANDS.get(base);
        if (command == null) {
            err.add("-bash: " + name + ": command not found\n");
            return NOT_FOUND;
        }
        return command.run(new Call(shell, base, rest, in, out, err));
    }

    private static boolean isProgramPath(@NonNull String path) {
        return path.startsWith("/bin/") || path.startsWith("/sbin/") || path.startsWith("/usr/bin/")
            || path.startsWith("/usr/sbin/");
    }

    /** Pretends to run a file of the session's: nothing of it is ever run. */
    private static int dropped(@NonNull Call call, PretendFiles.@NonNull Node node) throws IOException {
        if (node.folder() || !node.runs()) {
            call.err().add("-bash: " + call.name() + (node.folder() ? ": Is a directory\n" : ": Permission denied\n"));
            return CANNOT_RUN;
        }
        if (node.content().startsWith("#!")) {
            return call.shell().nested(node.content(), PretendInput.NONE, call.out(), call.err());
        }
        call.err().add("-bash: " + call.name() + ": cannot execute binary file: Exec format error\n");
        return CANNOT_RUN;
    }

    private static @NonNull Map<String, Command> commands() {
        Map<String, Command> all = new TreeMap<>();
        // The shell's own.
        all.put("cd", PretendCommands::cd);
        all.put("pwd", call -> say(call, call.shell().folder()));
        all.put("echo", PretendCommands::echo);
        all.put("printf", call -> {
            call.out().add(call.words().isEmpty() ? "" : unescape(call.words().getFirst()));
            return 0;
        });
        all.put("export", PretendCommands::export);
        all.put("unset", call -> {
            call.plain().forEach(call.shell().variables()::remove);
            return 0;
        });
        all.put("env", call -> {
            call.shell().variables().forEach((name, value) -> call.say(name + "=" + value));
            return 0;
        });
        all.put("exit", PretendCommands::leave);
        all.put("logout", PretendCommands::leave);
        all.put("true", call -> 0);
        all.put("false", call -> 1);
        all.put("test", call -> 1);
        for (String quiet : new String[] {"set", "ulimit", "history", "umask", "alias", "clear", "sync", "chattr",
            "chown", "kill", "pkill", "killall", "iptables", "ufw", "setenforce", "swapoff", "mount", "umount",
            "disown", "wait", "trap"}) {
            all.put(quiet, call -> 0);
        }
        all.put("touch", call -> {
            int status = 0;
            for (String word : call.plain()) {
                if (call.at(word) == null) {
                    call.shell().write(word, false, "", null, call.err());
                    status = Math.max(status, call.shell().status());
                }
            }
            return status;
        });
        // Who and where.
        all.put("whoami", call -> say(call, call.shell().session().name()));
        all.put("id", PretendCommands::id);
        all.put("hostname", call -> say(call, call.flag('I') ? PretendHost.ADDRESS : PretendHost.NAME));
        all.put("uname", PretendCommands::uname);
        all.put("arch", call -> say(call, "x86_64"));
        all.put("nproc", call -> say(call, String.valueOf(PretendHost.PROCESSORS)));
        all.put("lscpu", call -> say(call, "Architecture:            x86_64\n  CPU op-mode(s):        32-bit, 64-bit\n"
            + "CPU(s):                  " + PretendHost.PROCESSORS + "\nVendor ID:               GenuineIntel\n"
            + "  Model name:            Intel(R) Xeon(R) CPU E5-2670 v3 @ 2.30GHz"));
        all.put("date", PretendCommands::date);
        all.put("uptime", call -> say(call, uptime()));
        all.put("w", call -> say(call, uptime()
            + "\nUSER     TTY      FROM             LOGIN@   IDLE   JCPU   PCPU WHAT"));
        all.put("who", call -> 0);
        all.put("last", call -> say(call, "\nwtmp begins Sun Dec  1 06:25:01 2024"));
        all.put("free", call -> say(call,
            "               total        used        free      shared  buff/cache   available\n"
            + "Mem:         4018212     1217944     1204876        9148     1595392     2790144\n"
            + "Swap:         998396           0      998396"));
        all.put("df", call -> say(call, "Filesystem     1K-blocks     Used Available Use% Mounted on\n"
            + "/dev/sda1       61668140 18324416  40178740  32% /\n"
            + "tmpfs            2009104        0   2009104   0% /tmp"));
        all.put("ps", call -> say(call, "    PID TTY          TIME CMD\n      1 ?        00:01:12 systemd\n"
            + "    412 ?        00:00:03 cron\n    498 ?        00:00:41 sshd\n    533 ?        00:02:07 smbd\n"
            + "  21734 pts/0    00:00:00 bash\n  21790 pts/0    00:00:00 ps"));
        all.put("top", call -> say(call, "top - " + uptime() + "\nTasks:  91 total,   1 running,  90 sleeping"));
        all.put("ip", PretendCommands::addresses);
        all.put("ifconfig", PretendCommands::addresses);
        all.put("netstat", PretendCommands::ports);
        all.put("ss", PretendCommands::ports);
        all.put("lspci", call -> say(call, "00:00.0 Host bridge: Intel Corporation 440FX - 82441FX PMC [Natoma]\n"
            + "00:02.0 VGA compatible controller: Device 1234:1111"));
        all.put("dmesg", call -> call.fail("read kernel buffer failed: Operation not permitted"));
        // Files.
        all.put("ls", PretendCommands::ls);
        all.put("cat", PretendCommands::cat);
        all.put("head", call -> lines(call, true));
        all.put("tail", call -> lines(call, false));
        all.put("grep", PretendCommands::grep);
        all.put("wc", PretendCommands::wc);
        all.put("awk", PretendCommands::awk);
        all.put("sort", call -> {
            String text = call.read(call.plain());
            text = text == null ? "" : text;
            text.lines().sorted().forEach(call::say);
            return 0;
        });
        all.put("uniq", PretendCommands::cat);
        all.put("base64", PretendCommands::base64);
        all.put("tee", PretendCommands::tee);
        all.put("mkdir", call -> {
            for (String word : call.plain()) {
                call.shell().files().folder(call.path(word));
            }
            return 0;
        });
        all.put("rm", call -> {
            for (String word : call.plain()) {
                call.shell().files().remove(call.path(word));
            }
            return 0;
        });
        all.put("chmod", call -> {
            call.plain().stream().skip(1).forEach(word -> call.shell().files().runnable(call.path(word)));
            return 0;
        });
        all.put("cp", call -> copy(call, false));
        all.put("mv", call -> copy(call, true));
        all.put("which", PretendCommands::which);
        // Programs that run, start or change something.
        all.put("sh", PretendCommands::sh);
        all.put("bash", PretendCommands::sh);
        for (String carrier : new String[] {"sudo", "nohup", "exec", "eval", "time", "setsid"}) {
            all.put(carrier, PretendCommands::carry);
        }
        all.put("busybox", PretendCommands::busybox);
        all.put("sleep", PretendCommands::sleep);
        all.put("passwd", call -> {
            call.in().all();
            return say(call, "passwd: password updated successfully");
        });
        all.put("chpasswd", call -> {
            call.in().all();
            return 0;
        });
        all.put("useradd", call -> 0);
        all.put("usermod", call -> 0);
        all.put("crontab", call -> {
            if (call.flag('l')) {
                return call.fail("no crontab for " + call.shell().session().name());
            }
            if (!call.flag('r')) {
                call.read(call.plain());
            }
            return 0;
        });
        all.put("systemctl", call -> 0);
        all.put("service", call -> 0);
        for (String packages : new String[] {"apt", "apt-get", "dpkg"}) {
            all.put(packages, call -> {
                call.err().add("E: Could not get lock /var/lib/dpkg/lock-frontend. It is held by process 1892\n");
                return 100;
            });
        }
        // What would reach another machine.
        all.put("wget", PretendCommands::fetch);
        all.put("curl", PretendCommands::fetch);
        all.put("tftp", PretendCommands::fetch);
        all.put("ftpget", PretendCommands::fetch);
        for (String program : new String[] {"ssh", "nc", "telnet", "ftp", "git", "ping"}) {
            all.put(program, PretendCommands::reach);
        }
        all.put("scp", PretendCommands::scp);
        return Map.copyOf(all);
    }

    private static int say(@NonNull Call call, @NonNull String line) {
        call.say(line);
        return 0;
    }

    private static int cd(@NonNull Call call) {
        String target = call.plain().isEmpty() ? "~" : call.plain().getFirst();
        PretendFiles.Node node = call.at(target);
        if (node == null || !node.folder()) {
            call.err().add("-bash: cd: " + target + (node == null ? ": No such file or directory\n"
                : ": Not a directory\n"));
            return 1;
        }
        call.shell().folder(call.path(target));
        return 0;
    }

    private static int echo(@NonNull Call call) {
        int from = 0;
        boolean line = true;
        boolean escapes = false;
        while (from < call.words().size()) {
            String word = call.words().get(from);
            if (!word.equals("-n") && !word.equals("-e") && !word.equals("-ne") && !word.equals("-en")) {
                break;
            }
            line &= word.indexOf('n') < 0;
            escapes |= word.indexOf('e') >= 0;
            from++;
        }
        String text = String.join(" ", call.words().subList(from, call.words().size()));
        call.out().add((escapes ? unescape(text) : text) + (line ? "\n" : ""));
        return 0;
    }

    /** @return the text with a shell's backslash escapes filled in, each at most one character */
    private static @NonNull String unescape(@NonNull String text) {
        StringBuilder plain = new StringBuilder(text.length());
        int at = 0;
        while (at < text.length()) {
            char c = text.charAt(at++);
            if (c != '\\' || at == text.length()) {
                plain.append(c);
                continue;
            }
            char escape = text.charAt(at++);
            switch (escape) {
                case 'n' -> plain.append('\n');
                case 't' -> plain.append('\t');
                case 'r' -> plain.append('\r');
                case '\\' -> plain.append('\\');
                case 'x' -> {
                    int end = digits(text, at, 2, 16);
                    plain.append(end == at ? "\\x"
                        : String.valueOf((char) Integer.parseInt(text.substring(at, end), 16)));
                    at = end;
                }
                case '0', '1', '2', '3', '4', '5', '6', '7' -> {
                    int start = escape == '0' ? at : at - 1;
                    int end = digits(text, start, 3, 8);
                    plain.append(end == start ? '\0'
                        : (char) (Integer.parseInt(text.substring(start, end), 8) & 0xFF));
                    at = end;
                }
                default -> plain.append('\\').append(escape);
            }
        }
        return plain.toString();
    }

    private static int digits(@NonNull String text, int from, int most, int radix) {
        int end = from;
        while (end < text.length() && end < from + most && text.charAt(end) < 128
                && Character.digit(text.charAt(end), radix) >= 0) {
            end++;
        }
        return end;
    }

    private static int export(@NonNull Call call) {
        for (String word : call.plain()) {
            int equals = word.indexOf('=');
            if (equals > 0) {
                call.shell().set(word.substring(0, equals), word.substring(equals + 1));
            }
        }
        return 0;
    }

    private static int leave(@NonNull Call call) {
        call.shell().leave();
        return call.words().isEmpty() ? 0 : number(call.words().getFirst(), 0) & 0xFF;
    }

    private static int number(@NonNull String text, int otherwise) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException none) {
            return otherwise;
        }
    }

    private static int id(@NonNull Call call) {
        String name = call.shell().session().name();
        String number = call.shell().root() ? "0" : "1000";
        return say(call, call.flag('u') ? number
            : "uid=" + number + "(" + name + ") gid=" + number + "(" + name + ") groups=" + number + "(" + name + ")");
    }

    private static int uname(@NonNull Call call) {
        if (call.words().isEmpty()) {
            return say(call, "Linux");
        }
        if (call.flag('a') || call.words().contains("--all")) {
            return say(call, "Linux " + PretendHost.NAME + " " + PretendHost.KERNEL + " " + PretendHost.BUILD
                + " x86_64 GNU/Linux");
        }
        List<String> parts = new ArrayList<>();
        if (call.flag('s')) {
            parts.add("Linux");
        }
        if (call.flag('n')) {
            parts.add(PretendHost.NAME);
        }
        if (call.flag('r')) {
            parts.add(PretendHost.KERNEL);
        }
        if (call.flag('v')) {
            parts.add(PretendHost.BUILD);
        }
        if (call.flag('m') || call.flag('p')) {
            parts.add("x86_64");
        }
        if (call.flag('o')) {
            parts.add("GNU/Linux");
        }
        return say(call, String.join(" ", parts));
    }

    private static @NonNull String two(int number) {
        return number < 10 ? "0" + number : String.valueOf(number);
    }

    private static int date(@NonNull Call call) {
        ZonedDateTime now = Now.instant().atZone(ZoneOffset.UTC);
        if (call.words().contains("+%s")) {
            return say(call, String.valueOf(now.toEpochSecond()));
        }
        return say(call, three(now.getDayOfWeek().name()) + " " + three(now.getMonth().name()) + " "
            + (now.getDayOfMonth() < 10 ? " " : "") + now.getDayOfMonth() + " " + two(now.getHour()) + ":"
            + two(now.getMinute()) + ":" + two(now.getSecond()) + " UTC " + now.getYear());
    }

    /** @return a day or month as the pretend machine's programs shorten it, whatever the reader's language */
    private static @NonNull String three(@NonNull String name) {
        return name.charAt(0) + lower(name.substring(1, 3), true);
    }

    private static @NonNull String uptime() {
        ZonedDateTime now = Now.instant().atZone(ZoneOffset.UTC);
        Duration up = PretendHost.up();
        return " " + two(now.getHour()) + ":" + two(now.getMinute()) + ":" + two(now.getSecond()) + " up " + up.toDays()
            + " days, " + up.toHoursPart() + ":" + two(up.toMinutesPart())
            + ",  1 user,  load average: 0.04, 0.09, 0.05";
    }

    private static int addresses(@NonNull Call call) {
        return say(call, "1: lo: <LOOPBACK,UP,LOWER_UP> mtu 65536 state UNKNOWN\n    inet 127.0.0.1/8 scope host lo\n"
            + "2: eth0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 state UP\n    inet " + PretendHost.ADDRESS
            + "/24 brd 10.0.2.255 scope global eth0");
    }

    private static int ports(@NonNull Call call) {
        return say(call, "State   Recv-Q  Send-Q   Local Address:Port   Peer Address:Port\n"
            + "LISTEN  0       128            0.0.0.0:22          0.0.0.0:*\n"
            + "LISTEN  0       50             0.0.0.0:445         0.0.0.0:*");
    }

    private static int ls(@NonNull Call call) {
        List<String> targets = call.plain().isEmpty() ? List.of(".") : call.plain();
        int status = 0;
        for (String target : targets) {
            PretendFiles.Node node = call.at(target);
            if (node == null) {
                call.err().add("ls: cannot access '" + target + "': No such file or directory\n");
                status = 2;
                continue;
            }
            Map<String, PretendFiles.Node> shown = node.folder() ? call.shell().files().in(call.path(target))
                : Map.of(target, node);
            for (Map.Entry<String, PretendFiles.Node> entry : shown.entrySet()) {
                if (node.folder() && entry.getKey().startsWith(".") && !call.flag('a')) {
                    continue;
                }
                PretendFiles.Node each = entry.getValue();
                String mode = each.folder() ? "drwxr-xr-x 2" : each.runs() ? "-rwxr-xr-x 1" : "-rw-r--r-- 1";
                call.say(call.flag('l') ? mode + " root root " + each.size() + " Nov 22  2024 " + entry.getKey()
                    : entry.getKey());
            }
        }
        return status;
    }

    private static int cat(@NonNull Call call) throws IOException {
        String text = call.read(call.plain());
        call.out().add(text == null ? "" : text);
        return text == null ? 1 : 0;
    }

    /** The first or last lines: {@code -n 3}, {@code -3} or ten. */
    private static int lines(@NonNull Call call, boolean first) throws IOException {
        int count = LINES;
        List<String> files = new ArrayList<>();
        for (int i = 0; i < call.words().size(); i++) {
            String word = call.words().get(i);
            if ((word.equals("-n") || word.equals("-c")) && i + 1 < call.words().size()) {
                count = number(call.words().get(++i), LINES);
            } else if (word.length() > 1 && word.charAt(0) == '-') {
                count = number(word.substring(word.startsWith("-n") ? 2 : 1), LINES);
            } else {
                files.add(word);
            }
        }
        String text = call.read(files);
        if (text == null) {
            return 1;
        }
        List<String> all = text.lines().toList();
        int most = Math.min(Math.max(count, 0), all.size());
        (first ? all.subList(0, most) : all.subList(all.size() - most, all.size())).forEach(call::say);
        return 0;
    }

    /** Looks for the plain text, never a pattern. */
    private static int grep(@NonNull Call call) throws IOException {
        List<String> plain = call.plain();
        if (plain.isEmpty()) {
            return 2;
        }
        String text = call.read(plain.subList(1, plain.size()));
        String looked = lower(plain.getFirst(), call.flag('i'));
        List<String> found = (text == null ? "" : text).lines()
            .filter(line -> lower(line, call.flag('i')).contains(looked) != call.flag('v')).toList();
        if (call.flag('c')) {
            call.say(String.valueOf(found.size()));
        } else if (!call.flag('q')) {
            found.forEach(call::say);
        }
        return found.isEmpty() ? 1 : 0;
    }

    private static @NonNull String lower(@NonNull String text, boolean fold) {
        return fold ? text.toLowerCase(Locale.ROOT) : text;
    }

    private static int wc(@NonNull Call call) throws IOException {
        String text = call.read(call.plain());
        if (text == null) {
            return 1;
        }
        long lines = text.chars().filter(c -> c == '\n').count();
        long words = text.lines().mapToLong(line -> fields(line).size()).sum();
        return say(call, call.flag('l') ? String.valueOf(lines) : call.flag('w') ? String.valueOf(words)
            : call.flag('c') ? String.valueOf(text.length()) : lines + " " + words + " " + text.length());
    }

    private static @NonNull List<String> fields(@NonNull String line) {
        List<String> fields = new ArrayList<>();
        int start = -1;
        for (int i = 0; i <= line.length(); i++) {
            boolean gap = i == line.length() || line.charAt(i) == ' ' || line.charAt(i) == '\t';
            if (!gap && start < 0) {
                start = i;
            } else if (gap && start >= 0) {
                fields.add(line.substring(start, i));
                start = -1;
            }
        }
        return fields;
    }

    /** Only the fields a program prints, {@code '{print $1,$4}'}; anything else prints nothing. */
    private static int awk(@NonNull Call call) throws IOException {
        List<String> plain = call.plain();
        String program = plain.isEmpty() ? "" : plain.getFirst();
        List<Integer> wanted = new ArrayList<>();
        for (int at = program.indexOf('$'); at >= 0 && wanted.size() < LINES; at = program.indexOf('$', at + 1)) {
            int end = digits(program, at + 1, 3, 10);
            if (end > at + 1) {
                wanted.add(Integer.parseInt(program.substring(at + 1, end)));
            }
        }
        String text = call.read(plain.size() < 2 ? List.of() : plain.subList(1, plain.size()));
        if (text == null || !program.contains("print")) {
            return text == null ? 2 : 0;
        }
        text.lines().forEach(line -> {
            List<String> fields = fields(line);
            List<String> printed = new ArrayList<>();
            for (int number : wanted) {
                printed.add(number == 0 ? line : number <= fields.size() ? fields.get(number - 1) : "");
            }
            call.say(wanted.isEmpty() ? line : String.join(" ", printed));
        });
        return 0;
    }

    private static int base64(@NonNull Call call) throws IOException {
        String text = call.read(call.plain());
        if (text == null) {
            return 1;
        }
        if (!call.flag('d') && !call.words().contains("--decode")) {
            return say(call, Base64.getEncoder().encodeToString(PretendInput.raw(text)));
        }
        call.out().add(new String(Base64.getMimeDecoder().decode(padless(text)),
            StandardCharsets.ISO_8859_1));
        return 0;
    }

    /** @return the base64 characters of the text in whole groups, which decode whatever was sent */
    private static @NonNull String padless(@NonNull String text) {
        StringBuilder kept = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '+' || c == '/') {
                kept.append(c);
            }
        }
        if (kept.length() % 4 == 1) {
            kept.setLength(kept.length() - 1);
        }
        return kept.toString();
    }

    private static int tee(@NonNull Call call) throws IOException {
        String text = call.in().all();
        for (String file : call.plain()) {
            call.shell().write(file, call.flag('a'), text, call.in().sent() ? call.in() : null, call.err());
        }
        call.out().add(text);
        return 0;
    }

    private static int copy(@NonNull Call call, boolean away) throws IOException {
        List<String> plain = call.plain();
        if (plain.size() < 2) {
            return call.fail("missing file operand");
        }
        PretendFiles.Node node = call.at(plain.getFirst());
        if (node == null || node.folder()) {
            return call.fail("cannot stat '" + plain.getFirst() + "': No such file or directory");
        }
        PretendFiles.Node to = call.at(plain.get(1));
        String target = to != null && to.folder()
            ? plain.get(1) + "/" + plain.getFirst().substring(plain.getFirst().lastIndexOf('/') + 1) : plain.get(1);
        call.shell().write(target, false, node.content(), null, call.err());
        if (node.runs()) {
            call.shell().files().runnable(call.path(target));
        }
        if (away) {
            call.shell().files().remove(call.path(plain.getFirst()));
        }
        return call.shell().status();
    }

    private static int which(@NonNull Call call) {
        int status = 0;
        for (String word : call.plain()) {
            if (COMMANDS.containsKey(word)) {
                call.say("/usr/bin/" + word);
            } else {
                status = 1;
            }
        }
        return status;
    }

    /** {@code sh -c text}, {@code sh file}, or lines sent to it. */
    private static int sh(@NonNull Call call) throws IOException {
        int text = call.words().indexOf("-c");
        if (text >= 0 && text + 1 < call.words().size()) {
            return call.shell().nested(call.words().get(text + 1), call.in(), call.out(), call.err());
        }
        if (!call.plain().isEmpty()) {
            PretendFiles.Node node = call.at(call.plain().getFirst());
            if (node == null || node.folder()) {
                call.fail(call.plain().getFirst() + ": No such file or directory");
                return NOT_FOUND;
            }
            return call.shell().nested(node.content(), PretendInput.NONE, call.out(), call.err());
        }
        String sent = call.in().all();
        if (call.in().sent()) {
            // A script sent whole is as good as typed: every line of it is kept and counted.
            for (String line : sent.lines().toList()) {
                if (line.isBlank()) {
                    continue;
                }
                TrapSession session = call.shell().session();
                int most = session.limits().lineBytes();
                session.count();
                session.line(PretendInput.text(TrapSession.cut(line, most)), line.length() > most, "", 0,
                    Duration.ZERO, 1);
                if (line.length() > most) {
                    throw new SessionOver(TrapEvent.End.LINE_LENGTH);
                }
            }
            if (call.in().cut()) {
                throw new SessionOver(TrapEvent.End.UPLOAD_SIZE);
            }
        }
        return call.shell().nested(sent, PretendInput.NONE, call.out(), call.err());
    }

    /** A command that runs the one after it. */
    private static int carry(@NonNull Call call) throws IOException {
        List<String> words = new ArrayList<>(call.words());
        while (!words.isEmpty() && words.getFirst().startsWith("-")) {
            words.removeFirst();
        }
        return words.isEmpty() ? 0 : call.shell().nested(quoted(words), call.in(), call.out(), call.err());
    }

    /** @return the words as a line that reads back as the same words */
    private static @NonNull String quoted(@NonNull List<String> words) {
        StringBuilder line = new StringBuilder();
        for (String word : words) {
            line.append('\'').append(word.replace("'", "'\\''")).append("' ");
        }
        return line.toString();
    }

    private static int busybox(@NonNull Call call) throws IOException {
        if (call.words().isEmpty()) {
            return say(call, "BusyBox v1.35.0 (Debian 1:1.35.0-4+b3) multi-call binary.");
        }
        String applet = call.words().getFirst();
        if (!COMMANDS.containsKey(applet)) {
            call.err().add(applet + ": applet not found\n");
            return NOT_FOUND;
        }
        return carry(call);
    }

    private static int sleep(@NonNull Call call) throws IOException {
        int seconds = call.plain().isEmpty() ? 0 : number(call.plain().getFirst(), 0);
        Duration wait = Duration.ofSeconds(Math.max(0, seconds));
        try {
            Pace.sleep(wait.compareTo(LONGEST_SLEEP) > 0 ? LONGEST_SLEEP : wait, call.shell().session()::over);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("the trap stops", stopped);
        }
        return 0;
    }

    /** Notes the address and pretends: what is saved is an empty file of a made-up size. */
    private static int fetch(@NonNull Call call) throws IOException {
        String into = null;
        List<String> from = new ArrayList<>();
        for (int i = 0; i < call.words().size(); i++) {
            String word = call.words().get(i);
            if ((word.equals("-O") && !call.name().equals("curl") || word.equals("-o") || word.equals("-l")
                    || word.equals("-r")) && i + 1 < call.words().size()) {
                into = call.words().get(++i);
            } else if (word.length() < 2 || word.charAt(0) != '-') {
                from.add(word);
            }
        }
        if (from.isEmpty()) {
            return call.fail("missing URL");
        }
        String target = String.join(" ", from);
        call.shell().session().count();
        call.shell().session().wanted(TrapEvent.Want.FETCH, PretendInput.text(target));
        boolean saves = into != null && !into.equals("-") || !call.name().equals("curl") && !"-".equals(into)
            || call.flag('O');
        if (saves) {
            String last = from.getLast();
            String name = into != null ? into : last.substring(last.lastIndexOf('/') + 1);
            int size = 20_000 + Math.floorMod(target.hashCode(), 100_000);
            String path = call.path(name.isEmpty() ? "index.html" : name);
            call.shell().files().write(path, "", size);
            if (call.name().equals("wget") && !call.flag('q')) {
                call.err().add("HTTP request sent, awaiting response... 200 OK\nLength: " + size
                    + " [application/octet-stream]\nSaving to: '" + name + "'\n\n'" + name + "' saved [" + size + "/"
                    + size + "]\n");
            }
        }
        return 0;
    }

    /** Notes where to, and pretends nobody answers. */
    private static int reach(@NonNull Call call) throws IOException {
        call.shell().session().count();
        call.shell().session().wanted(TrapEvent.Want.CONNECT, PretendInput.text(call.name() + " "
            + String.join(" ", call.words())));
        return call.fail("connect: Connection timed out");
    }

    private static int scp(@NonNull Call call) throws IOException {
        if (call.in() instanceof PretendInput.Sent sent && call.flag('t')) {
            return new PretendScp(call.shell().session(), sent).receive();
        }
        return reach(call);
    }
}
