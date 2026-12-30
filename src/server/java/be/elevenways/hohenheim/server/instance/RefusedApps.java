package be.elevenways.hohenheim.server.instance;

import be.elevenways.hohenheim.AttentionSeverity;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.SharedFolderModel;
import be.elevenways.hohenheim.server.host.AccessReach;
import be.elevenways.hohenheim.server.host.HostAlerts;
import be.elevenways.hohenheim.server.host.VolumeOperations;
import be.elevenways.hohenheim.server.notification.Alerts;
import be.elevenways.hohenheim.server.notification.NotificationEvents;
import be.elevenways.hohenheim.server.runtime.HostProcesses;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.field.StoredEnum;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The apps that cannot write in a shared folder they were given with writes, as the kernel answers for each one's
 * RUNNING program: what Needs attention says, with the one step that puts it right, and the one alert.
 *
 * AIDEV-NOTE: the program's own user and groups come from {@code /proc} (FolderReach), never from what Docker was asked
 * for: on Gobelijn the folder's page reasoned that Sonarr reached a part of it, and told nobody (2026-12-30). A
 * program that runs as root is not asked about, as its rights are its capabilities'; one that cannot be read, or a
 * kernel that could not be asked, leaves what was known.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class RefusedApps {

    /** The latch subject of one app in one folder: this, the folder's number, a colon and the app's. */
    private static final String LATCH = "folder-access:";

    /** The most top folders a sentence names. */
    private static final int NAMED = 5;

    private RefusedApps() {
    }

    /** Why an app is refused, which says the one step that puts it right. */
    public enum Why {
        /** A drive takes no write from anyone. */
        READ_ONLY,
        /** Every drive lets it write and the pool's join does not: mounted before it handed names on. */
        JOIN,
        /** A person switched the folder's own keeping off. */
        OFF,
        /** The folder's walk could not run. */
        FAILED,
        /** The whole folder is being walked for it, or will be. */
        NOW,
        /** Every entry names it and it is refused all the same. */
        DENIED;

        @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        /** @return the member a stored token names; one this build does not know is said as the plain refusal */
        static @NonNull Why ofToken(@NonNull String token) {
            Why known = StoredEnum.fromStored(values(), Why::token, token, "why an app is refused", "a shared folder");
            return known != null ? known : DENIED;
        }
    }

    /**
     * One app refused write in a folder.
     *
     * @param app  its number
     * @param uid  the user its program runs as
     * @param gid  that program's group
     * @param tops the top folders refusing it; empty when the folder itself does
     */
    public record Refusal(int app, long uid, long gid, @NonNull List<String> tops, @NonNull Why why) {

        @NonNull Map<String, Object> map() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("app", this.app);
            map.put("uid", this.uid);
            map.put("gid", this.gid);
            map.put("tops", this.tops);
            map.put("why", this.why.token());
            return map;
        }

        static @NonNull Refusal of(@NonNull Map<?, ?> map) {
            List<String> tops = new ArrayList<>();
            if (map.get("tops") instanceof List<?> listed) {
                listed.forEach(top -> tops.add(String.valueOf(top)));
            }
            return new Refusal(((Number) map.get("app")).intValue(), ((Number) map.get("uid")).longValue(),
                ((Number) map.get("gid")).longValue(), List.copyOf(tops), Why.ofToken(String.valueOf(map.get("why"))));
        }
    }

    /**
     * What one look found.
     *
     * @param refused  the apps refused, those of which it is not known now as they stood
     * @param reaching the apps whose program the kernel lets write everywhere asked
     * @param root     the apps whose program runs as root, of which the kernel is not asked
     */
    record Look(@NonNull List<Refusal> refused, @NonNull Set<Integer> reaching, @NonNull Set<Integer> root) {
    }

    /**
     * Asks the kernel of every app of the folder whose program was read.
     *
     * @param before a folder changed from then on is not judged; null for all
     * @param walk   why an app refused on a drive stays so: {@link Why#OFF}, {@link Why#FAILED}, {@link Why#NOW} or
     *               {@link Why#DENIED}
     * @param known  what the last look found
     */
    static @NonNull Look look(@NonNull VolumeOperations operations, @NonNull String path,
                              @NonNull List<FolderReach.Reach> apps, @Nullable Instant before, @NonNull Why walk,
                              @NonNull List<Refusal> known) {
        List<FolderReach.Reach> asked = new ArrayList<>();
        List<AccessReach.Who> programs = new ArrayList<>();
        Set<Integer> root = new LinkedHashSet<>();
        Set<Integer> unknown = new LinkedHashSet<>();
        for (FolderReach.Reach app : apps) {
            HostProcesses.Program program = app.program();
            if (program != null && program.uid() == 0) {
                root.add(app.appId());
            } else if (program != null) {
                asked.add(app);
                programs.add(new AccessReach.Who(program.uid(), program.gid(), List.copyOf(program.groups())));
            } else if (app.verdict() == FolderReach.Verdict.UNREAD) {
                unknown.add(app.appId());
            }
        }
        AccessReach answer;
        try {
            answer = asked.isEmpty() ? new AccessReach(List.of(), null) : operations.reachAccess(path, programs, before);
        } catch (RuntimeException unanswered) {
            answer = new AccessReach(List.of(), String.valueOf(unanswered.getMessage()));
        }
        List<Refusal> refused = new ArrayList<>();
        Set<Integer> reaching = new LinkedHashSet<>();
        for (int index = 0; index < asked.size(); index++) {
            if (answer.unread() != null) {
                unknown.add(asked.get(index).appId());
                continue;
            }
            int who = index;
            List<AccessReach.Refused> at = answer.refused().stream().filter(one -> one.who() == who).toList();
            if (at.isEmpty()) {
                reaching.add(asked.get(index).appId());
                continue;
            }
            Why why = at.stream().anyMatch(AccessReach.Refused::readOnly) ? Why.READ_ONLY
                : at.stream().allMatch(one -> AccessReach.JOIN.equals(one.place())) ? Why.JOIN : walk;
            List<String> tops = at.stream().map(AccessReach.Refused::top).distinct().sorted().toList();
            AccessReach.Who program = programs.get(index);
            refused.add(new Refusal(asked.get(index).appId(), program.uid(), program.gid(),
                tops.contains("") ? List.of() : tops, why));
        }
        known.stream().filter(one -> unknown.contains(one.app())).forEach(refused::add);
        return new Look(List.copyOf(refused), reaching, root);
    }

    /** Whether an app writes in a folder, as its alert's latch stores it. */
    private enum Standing implements HostAlerts.Judged {
        WRITES, REFUSED;

        @Override
        public @NonNull String token() {
            return this.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public @Nullable AttentionSeverity severity() {
            return switch (this) {
                case WRITES -> null;
                case REFUSED -> AttentionSeverity.WARNING;
            };
        }

        static @NonNull Standing ofToken(@NonNull String token) {
            return WRITES.token().equals(token) ? WRITES : REFUSED;
        }
    }

    /**
     * Sends the one alert of an app that cannot write and will not by itself, and the one of its writing again; an app
     * the folder is being walked for sends none, one that stopped stays as it was said, and one taken off the folder, or
     * run as root by now, is forgotten.
     */
    static void alert(@NonNull Row folder, @NonNull Row server, @NonNull Look look, @Nullable String reason,
                      @NonNull List<FolderReach.Reach> apps) {
        HostAlerts.Latches latches = HostAlerts.of(server);
        int folderId = folder.get(SharedFolderModel.ID);
        String about = Alerts.about(SharedFolderModel.MODEL_ID, folderId);
        String mine = LATCH + folderId + ":";
        Set<String> given = apps.stream().map(app -> mine + app.appId()).collect(Collectors.toSet());
        for (String subject : latches.subjects(mine)) {
            if (!given.contains(subject) || look.root().contains(Integer.valueOf(subject.substring(mine.length())))) {
                latches.forget(subject, about, null);
            }
        }
        Map<Integer, String> names = namesOf(look.refused().stream().map(Refusal::app).toList());
        for (Refusal refusal : look.refused()) {
            if (refusal.why() != Why.NOW) {
                String app = names.getOrDefault(refusal.app(), String.valueOf(refusal.app()));
                latches.judge(mine + refusal.app(), Standing.REFUSED, Standing::ofToken, about,
                    () -> new HostAlerts.Alarm(NotificationEvents.SHARED_FOLDER_REFUSED, HohenheimMicrocopy.ALERT
                        .of("shared_folder_refused_subject").withArg("app", app).withArg("folder", nameOf(folder))
                        .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))),
                        words(refusal, app, folder, reason)), null);
            }
        }
        for (int app : look.reaching()) {
            if (latches.judged(mine + app) != null) {
                latches.judge(mine + app, Standing.WRITES, Standing::ofToken, about, null,
                    () -> new HostAlerts.Alarm(NotificationEvents.SHARED_FOLDER_WRITTEN, HohenheimMicrocopy.ALERT
                        .of("shared_folder_written_subject").withArg("app", namesOf(List.of(app)).getOrDefault(app,
                            String.valueOf(app))).withArg("folder", nameOf(folder))
                        .withArg("server", String.valueOf((Object) server.get(HostModel.NAME))), null));
            }
        }
    }

    /**
     * @param app    the app as the reader knows it
     * @param reason why the folder's last walk could not run, for {@link Why#FAILED}
     * @return who the program runs as, where it is refused, and the one step that puts it right
     */
    public static @NonNull Microcopy words(@NonNull Refusal refusal, @NonNull String app, @NonNull Row folder,
                                           @Nullable String reason) {
        List<String> tops = refusal.tops();
        String named = String.join(", ", tops.subList(0, Math.min(NAMED, tops.size())));
        Microcopy where = tops.isEmpty() ? word("sf_refused_all")
            : tops.size() > NAMED ? word("sf_refused_tops_more").withArg("more", tops.size() - NAMED)
                : word("sf_refused_tops");
        return Microcopy.sentences(List.of(where.withArg("app", app).withArg("folder", nameOf(folder))
            .withArg("uid", String.valueOf(refusal.uid())).withArg("gid", String.valueOf(refusal.gid()))
            .withArg("tops", named), word("sf_refused_why_" + refusal.why().token())
            .withArg("reason", reason == null ? "" : reason)));
    }

    /** @return per app its name, those that went left out */
    public static @NonNull Map<Integer, String> namesOf(@NonNull List<Integer> apps) {
        Map<Integer, String> names = new LinkedHashMap<>();
        if (!apps.isEmpty()) {
            for (Row app : Models.get(InstanceModel.class).find().where(InstanceModel.ID.in(List.copyOf(apps))).all()) {
                names.put(app.get(InstanceModel.ID), InstanceModel.nameOf(app));
            }
        }
        return names;
    }

    private static @NonNull String nameOf(@NonNull Row folder) {
        return String.valueOf((Object) folder.get(SharedFolderModel.NAME));
    }

    private static @NonNull Microcopy word(@NonNull String key) {
        return HohenheimMicrocopy.SHARED_FOLDER.of(key);
    }
}
