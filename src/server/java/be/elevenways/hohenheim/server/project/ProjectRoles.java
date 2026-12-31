package be.elevenways.hohenheim.server.project;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.auth.server.GroupRights;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.HohenheimCapabilities.BACKUPS;
import static be.elevenways.hohenheim.HohenheimCapabilities.CONFIG;
import static be.elevenways.hohenheim.HohenheimCapabilities.CONSOLE;
import static be.elevenways.hohenheim.HohenheimCapabilities.DESTROY;
import static be.elevenways.hohenheim.HohenheimCapabilities.EXEC;
import static be.elevenways.hohenheim.HohenheimCapabilities.FILES_READ;
import static be.elevenways.hohenheim.HohenheimCapabilities.FILES_WRITE;
import static be.elevenways.hohenheim.HohenheimCapabilities.MANAGE;
import static be.elevenways.hohenheim.HohenheimCapabilities.POWER;
import static be.elevenways.hohenheim.HohenheimCapabilities.SHELL;
import static be.elevenways.hohenheim.HohenheimCapabilities.SNAPSHOTS;

/**
 * THE roles a person holds in a project, each a named bundle over the existing capabilities: what a member through
 * rights carries over the project's things is the set of rights it holds on the project group's row, and a role is
 * the registry's name for a set it recognises.
 *
 * AIDEV-NOTE: a role is recognised by the exact rights it stores (a role whose rights are picked, by their being a
 * union of its picks); a set no role recognises carries nothing (GroupRights fails closed). Which rights a role stores
 * is what it may do: {@code manage} on the group's row is managing the project's people too (it is the row's sharing
 * capability, so GrantAdministration lets only its holder hand rights on), {@code destroy} is what sets a Creator apart
 * from a Helper, who never deletes. Adding a role is one registration here. The rights each role and pick stores
 * are STORED DATA, pinned by ProjectRolesDriftTest: changing them ships a ledgered once-step rewriting what is stored.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class ProjectRoles {

    /**
     * One role.
     *
     * @param description     what it may do, in the project's name ({@code project})
     * @param may             what it may in a word, for a role of fixed rights (a People row's "May"); null for a role
     *                        whose rights are picked, which its picks say
     * @param rights          the rights it stores on the project group's row; for a role whose rights are picked,
     *                        every right a pick may give
     * @param picksRights     whether its rights are picked per person ({@link #RIGHTS}), else fixed
     * @param mayCreate       whether it may create new things into the project
     * @param mayManagePeople whether it may add people, change their roles and remove them
     */
    public record Role(@NonNull Identifier id, @NonNull Microcopy label, @NonNull Microcopy description,
                       @Nullable Microcopy may, @NonNull Set<String> rights, boolean picksRights, boolean mayCreate,
                       boolean mayManagePeople) {

        public Role {
            rights = Set.copyOf(rights);
        }

        /** @return the token the role is chosen by in a form */
        public @NonNull String key() {
            return this.id.getPath();
        }

        /** @return whether this role stores exactly these rights, those given beside any role aside */
        boolean recognises(@NonNull Set<String> held) {
            if (this.picksRights) {
                return !held.isEmpty() && this.rights.containsAll(held) && picksOf(held) != null;
            }
            Set<String> own = new LinkedHashSet<>(held);
            own.removeAll(COMMANDS.capabilities());
            return this.rights.equals(own);
        }
    }

    /**
     * One right a role with picked rights may be given, in the board's plain groups.
     *
     * @param capabilities what the pick stores; a pick containing another (read and change contains read) replaces it
     */
    public record Right(@NonNull String key, @NonNull Microcopy label, @NonNull Microcopy description,
                        @NonNull Microcopy option, @NonNull Set<String> capabilities) {

        public Right {
            capabilities = Set.copyOf(capabilities);
        }
    }

    /**
     * One choice the change dialog asks of a Helper: a single right is ticked or not, a choice of several (Files: read,
     * or read and change) is one pick among them, none included.
     *
     * @param options the picks it chooses among, the narrower first
     */
    public record Choice(@NonNull String key, @NonNull Microcopy label, @NonNull Microcopy description,
                         @NonNull List<Right> options) {

        public Choice {
            options = List.copyOf(options);
        }

        /** @return whether it is one right, ticked or not */
        public boolean single() {
            return this.options.size() == 1;
        }
    }

    /**
     * Running commands in the project's apps: no role holds it by itself, each may be given it beside its rights.
     *
     * AIDEV-NOTE: a command reads every secret of its app, which a Manager's own rights do not open, so it is asked for
     * a Manager and a Creator too and is off until somebody who holds it gives it.
     */
    public static final Right COMMANDS = right("commands", Set.of(EXEC));

    public static final Registry<Role> ROLES = Registry.create(HohenheimIds.id("project_role_kind"));

    /**
     * The choices a Helper's rights are picked by, in the order they are shown.
     *
     * AIDEV-NOTE: what a pick gives of a game server is no list of its own: each game part is drawn where its
     * operation is offered, and the operation's gate names the right. "Console and power" holds console, which the
     * game action asks (InstanceOperations.GAME_ACTION: Play's action menus and quick commands, the Players tab's row
     * menus and a list's Add); seeing a server is enough to read who is online; arranging Play asks manage, which no
     * pick gives (ProjectAddressJourneyTest walks it).
     */
    public static final List<Choice> CHOICES = List.of(
        single(right("console_power", Set.of(CONSOLE, POWER))),
        choice("files", right("files_read", Set.of(FILES_READ)),
            right("files_change", Set.of(FILES_READ, FILES_WRITE))),
        single(right("backups", Set.of(BACKUPS, SNAPSHOTS))),
        single(right("config", Set.of(CONFIG))),
        single(right("shell", Set.of(SHELL))),
        single(COMMANDS));

    /** The picks of a Helper, in the order they are shown; a wider pick is listed after the one it contains. */
    public static final List<Right> RIGHTS = CHOICES.stream().flatMap(choice -> choice.options().stream()).toList();

    /** Everything in the project, its people included. */
    public static final Role MANAGER = register("manager",
        Set.of(MANAGE, FILES_READ, FILES_WRITE, BACKUPS, SNAPSHOTS, SHELL), false, true, true);

    /** Makes new things in the project and manages every one of them. */
    public static final Role CREATOR = register("creator",
        Set.of(CONSOLE, POWER, CONFIG, DESTROY, FILES_READ, FILES_WRITE, BACKUPS, SNAPSHOTS, SHELL), false, true,
        false);

    /** Works on the things there are, with the rights picked for him; never creates or deletes. */
    public static final Role HELPER = register("helper", everyPick(), true, false, false);

    /** Hohenheim's reading of a member's rights on a project group's row. */
    public static final GroupRights READING = new GroupRights() {
        @Override
        public @NonNull String ownership() {
            return MANAGE;
        }

        @Override
        public @NonNull Set<String> carried(@NonNull Set<String> held) {
            return roleOf(held) == null ? Set.of() : held;
        }
    };

    private ProjectRoles() {
    }

    /** @return the role these stored rights are, null when no role recognises them */
    public static @Nullable Role roleOf(@Nullable Set<String> held) {
        if (held == null) {
            return null;
        }
        for (Role role : ROLES) {
            if (role.recognises(held)) {
                return role;
            }
        }
        return null;
    }

    /** @return the role its key names, null for none */
    public static @Nullable Role byKey(@Nullable String key) {
        for (Role role : ROLES) {
            if (role.key().equals(key)) {
                return role;
            }
        }
        return null;
    }

    /**
     * The picks these rights are made of, a wider pick standing for the narrower one it contains.
     *
     * @return the picks, null when the rights are no union of picks
     */
    public static @Nullable List<Right> picksOf(@NonNull Set<String> held) {
        List<Right> picks = new ArrayList<>();
        Set<String> covered = new LinkedHashSet<>();
        for (Right right : RIGHTS) {
            if (held.containsAll(right.capabilities())) {
                picks.removeIf(narrower -> right.capabilities().containsAll(narrower.capabilities()));
                picks.add(right);
                covered.addAll(right.capabilities());
            }
        }
        return covered.equals(held) ? picks : null;
    }
    /** @return the picks a person of the role holds: every one of a role whose rights are picked, else the commands */
    public static @NonNull List<Right> picksHeld(@Nullable Role role, @NonNull Set<String> held) {
        return role == null ? List.of() : role.picksRights() ? Objects.requireNonNull(picksOf(held))
            : held.containsAll(COMMANDS.capabilities()) ? List.of(COMMANDS) : List.of();
    }

    /** @return the rights a role stores for these picks: its fixed rights and the commands, or the union of the picks */
    public static @NonNull Set<String> rightsOf(@NonNull Role role, @NonNull List<Right> picks) {
        Set<String> rights = new LinkedHashSet<>();
        if (!role.picksRights()) {
            rights.addAll(role.rights());
            if (picks.contains(COMMANDS)) {
                rights.addAll(COMMANDS.capabilities());
            }
            return rights;
        }
        for (Right pick : picks) {
            rights.addAll(pick.capabilities());
        }
        return rights;
    }

    /** @return the right a pick key names, null for none */
    public static @Nullable Right right(@Nullable String key) {
        for (Right right : RIGHTS) {
            if (right.key().equals(key)) {
                return right;
            }
        }
        return null;
    }

    /** @return every right any role stores: the vocabulary of the project group's row */
    public static @NonNull Set<String> vocabulary() {
        Set<String> rights = new LinkedHashSet<>();
        for (Role role : ROLES) {
            rights.addAll(role.rights());
        }
        return rights;
    }

    private static @NonNull Role register(@NonNull String key, @NonNull Set<String> rights, boolean picksRights,
                                          boolean mayCreate, boolean mayManagePeople) {
        Role role = new Role(HohenheimIds.id(key), HohenheimMicrocopy.PROJECT.of("role_" + key),
            HohenheimMicrocopy.PROJECT.of("role_" + key + "_description"),
            picksRights ? null : HohenheimMicrocopy.PROJECT.of("role_" + key + "_may"), rights, picksRights,
            mayCreate, mayManagePeople);
        ROLES.add(role.id(), ProjectRoles.class, role);
        return role;
    }

    private static @NonNull Right right(@NonNull String key, @NonNull Set<String> capabilities) {
        return new Right(key, HohenheimMicrocopy.PROJECT.of("right_" + key),
            HohenheimMicrocopy.PROJECT.of("right_" + key + "_description"),
            HohenheimMicrocopy.PROJECT.of("right_" + key + "_option"), capabilities);
    }

    /** @return the choice of one right, named and described as that right */
    private static @NonNull Choice single(@NonNull Right right) {
        return new Choice(right.key(), right.label(), right.description(), List.of(right));
    }

    /** @return the choice among these rights, named and described as its own */
    private static @NonNull Choice choice(@NonNull String key, @NonNull Right... options) {
        return new Choice(key, HohenheimMicrocopy.PROJECT.of("right_" + key),
            HohenheimMicrocopy.PROJECT.of("right_" + key + "_description"), List.of(options));
    }

    private static @NonNull Set<String> everyPick() {
        Set<String> rights = new LinkedHashSet<>();
        for (Right right : RIGHTS) {
            rights.addAll(Objects.requireNonNull(right.capabilities()));
        }
        return rights;
    }
}
