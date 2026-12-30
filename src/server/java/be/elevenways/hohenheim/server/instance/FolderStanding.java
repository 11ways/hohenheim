package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.server.runtime.HostProcesses;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * How a shared folder stands toward the apps writing in it: whom its entries must name, whom its last whole walk had
 * them name, and which app is refused; kept in the folder's own keeping (AccessRepairs.Kept).
 *
 * AIDEV-NOTE: a whole walk that is owed is never an event that can be missed: it is owed while whom the entries must
 * name now ({@link #wanted}) is not whom the last whole walk named ({@link #aim} with {@link #namedAt}), asked again by
 * every keeping. An app that joins, a program whose user or groups changed, an inner group gained and a drive that was
 * away all read as that one difference. A pool joined without posix_acl is walked all the same, as its drives keep the
 * names and the join hands them on from its next mount: on Gobelijn that second half waited two weeks for a person
 * (2026-12-16 to 12-30).
 *
 * @param users     per app writing in the folder whose program holds none of the folder's groups, that program's user,
 *                  as last read: a program that cannot be read now keeps the last one
 * @param aim       whom the whole walk under way, or else the last one, has every entry name; null while none began
 * @param namedAt   when that walk ended; null while it is under way
 * @param leaving   the users earlier walks named and the one under way takes off
 * @param owedSince since when a whole walk is owed; null when none is
 * @param refused   the apps the kernel refused write at the last look
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public record FolderStanding(@NonNull Map<Integer, Long> users, @Nullable FolderNames aim, @Nullable Instant namedAt,
                             @NonNull Set<Long> leaving, @Nullable Instant owedSince,
                             @NonNull List<RefusedApps.Refusal> refused) {

    /** After how long an owed walk waits for a quiet moment no longer, and one that did not help is done again. */
    static final Duration AT_LATEST = Duration.ofDays(1);

    static final FolderStanding NEW = new FolderStanding(Map.of(), null, null, Set.of(), null, List.of());

    /** @return this standing with who its apps' programs run as now */
    @NonNull FolderStanding read(@NonNull List<FolderReach.Reach> apps) {
        Map<Integer, Long> now = new LinkedHashMap<>();
        for (FolderReach.Reach app : apps) {
            HostProcesses.Program program = app.program();
            if (program == null) {
                Long before = this.users.get(app.appId());
                if (before != null) {
                    now.put(app.appId(), before);
                }
            } else if (app.nameless()) {
                now.put(app.appId(), program.uid());
            }
        }
        return new FolderStanding(now, this.aim, this.namedAt, this.leaving, this.owedSince, this.refused);
    }

    /** @return whom every entry must name now */
    @NonNull FolderNames wanted(@NonNull Set<Integer> groups) {
        return FolderNames.of(groups, this.users.values());
    }

    /**
     * @param writes whether a program writing in the folder was read: files nobody writes in stay as they came
     * @return whether the whole folder must be walked for its entries to name {@code wanted}, or because an app stays
     *         refused a day after they were
     */
    boolean owes(@NonNull FolderNames wanted, boolean writes, @NonNull Instant now) {
        if (this.aim == null) {
            return writes;
        }
        return this.namedAt == null || !this.aim.equals(wanted)
            || this.refused.stream().anyMatch(refusal -> refusal.why() == RefusedApps.Why.DENIED)
                && this.namedAt.plus(AT_LATEST).isBefore(now);
    }

    /** @return whether the walk under way names exactly these */
    boolean walking(@NonNull FolderNames wanted) {
        return this.namedAt == null && wanted.equals(this.aim);
    }

    @NonNull FolderStanding owed(@Nullable Instant since) {
        return new FolderStanding(this.users, this.aim, this.namedAt, this.leaving, since, this.refused);
    }

    /** @return this standing with a whole walk begun that names {@code wanted} and nobody named before beside them */
    @NonNull FolderStanding begun(@NonNull FolderNames wanted) {
        Set<Long> off = new TreeSet<>(this.leaving);
        if (this.aim != null) {
            off.addAll(this.aim.users());
        }
        off.removeAll(wanted.users());
        return new FolderStanding(this.users, wanted, null, off, this.owedSince, this.refused);
    }

    /** @return this standing with its whole walk ended */
    @NonNull FolderStanding ended(@NonNull Instant at) {
        return new FolderStanding(this.users, this.aim, at, Set.of(), null, this.refused);
    }

    @NonNull FolderStanding refusing(@NonNull List<RefusedApps.Refusal> now) {
        return new FolderStanding(this.users, this.aim, this.namedAt, this.leaving, this.owedSince, now);
    }

    /** @return whom every entry of the folder is known to name: those of a whole walk that ended */
    @NonNull FolderNames names() {
        return this.aim == null || this.namedAt == null ? FolderNames.NONE : this.aim;
    }

    @NonNull Map<String, Object> map() {
        Map<String, Object> map = new LinkedHashMap<>();
        Map<String, Object> byApp = new LinkedHashMap<>();
        this.users.forEach((app, user) -> byApp.put(String.valueOf(app), user));
        map.put("users", byApp);
        map.put("aim_groups", this.aim == null ? null : List.copyOf(this.aim.groups()));
        map.put("aim_users", this.aim == null ? null : List.copyOf(this.aim.users()));
        map.put("named_at", text(this.namedAt));
        map.put("leaving", List.copyOf(this.leaving));
        map.put("owed_since", text(this.owedSince));
        map.put("refused", this.refused.stream().map(RefusedApps.Refusal::map).toList());
        return map;
    }

    /** @return the standing a row keeps, {@link #NEW} for a row of before there was one */
    static @NonNull FolderStanding of(@Nullable Object stored) {
        if (!(stored instanceof Map<?, ?> map)) {
            return NEW;
        }
        Map<Integer, Long> users = new LinkedHashMap<>();
        if (map.get("users") instanceof Map<?, ?> byApp) {
            byApp.forEach((app, user) -> users.put(Integer.valueOf(String.valueOf(app)), ((Number) user).longValue()));
        }
        FolderNames aim = map.get("aim_groups") instanceof List<?> groups
            ? FolderNames.of(numbers(groups).stream().map(Long::intValue).toList(), numbers(map.get("aim_users")))
            : null;
        List<RefusedApps.Refusal> refused = new ArrayList<>();
        if (map.get("refused") instanceof List<?> listed) {
            listed.forEach(one -> refused.add(RefusedApps.Refusal.of((Map<?, ?>) one)));
        }
        return new FolderStanding(users, aim, instant(map.get("named_at")),
            new TreeSet<>(numbers(map.get("leaving"))), instant(map.get("owed_since")), List.copyOf(refused));
    }

    private static @NonNull Collection<Long> numbers(@Nullable Object listed) {
        return listed instanceof List<?> list ? list.stream().map(one -> ((Number) one).longValue()).toList()
            : List.of();
    }

    private static @Nullable String text(@Nullable Instant at) {
        return at == null ? null : at.toString();
    }

    private static @Nullable Instant instant(@Nullable Object at) {
        return at == null ? null : Instant.parse(String.valueOf(at));
    }
}
