package be.elevenways.hohenheim.test.project;

import be.elevenways.hohenheim.server.project.ProjectRoles;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The stored spelling of a project's roles: what each role, and each pick of a Helper, stores on the project group's
 * row is pinned here, because a person's role is recognised by exactly the rights it stores.
 *
 * AIDEV-NOTE: STORED DATA, like a migration. A role whose bundle changes in a release, or a pick whose rights change,
 * leaves every person stored with the old spelling holding a set no role recognises: he reads as "No role" and holds
 * nothing (GroupRights fails closed). So a change here ships, in the same change, a ledgered once-step
 * (a Seeder's SeedContext.once, as ProjectAdoptionSeeder) that rewrites the stored rights of every person of the old
 * spelling through ProjectPeople, and only then updates this pin. A new role or pick is pinned as it lands.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class ProjectRolesDriftTest {

    private static final String WHAT_TO_DO = "a stored spelling changed: people stored with the old one fall to No role"
        + " Ship a ledgered once-step (SeedContext.once) that rewrites their stored rights through ProjectPeople in"
        + " this same change, then update the pin";

    /** Each role's key, whether its rights are picked, and the rights it stores (every pick's, for a picked role). */
    private static final Map<String, String> ROLES = Map.ofEntries(
        entry("manager", "fixed backups,files.read,files.write,manage,shell,snapshots"),
        entry("creator", "fixed backups,config,console,destroy,files.read,files.write,power,shell,snapshots"),
        entry("helper", "picked backups,config,console,exec,files.read,files.write,power,shell,snapshots"));

    /** Each pick of a Helper and the rights it stores. */
    private static final Map<String, String> PICKS = Map.ofEntries(
        entry("console_power", "console,power"),
        entry("files_read", "files.read"),
        entry("files_change", "files.read,files.write"),
        entry("backups", "backups,snapshots"),
        entry("config", "config"),
        entry("shell", "shell"),
        entry("commands", "exec"));

    @Test
    void everyRoleAndPickStoresThePinnedRights() {
        Map<String, String> roles = new TreeMap<>();
        for (ProjectRoles.Role role : ProjectRoles.ROLES) {
            roles.put(role.key(), (role.picksRights() ? "picked " : "fixed ") + spelled(role.rights()));
        }
        Map<String, String> picks = new TreeMap<>();
        for (ProjectRoles.Right right : ProjectRoles.RIGHTS) {
            picks.put(right.key(), spelled(right.capabilities()));
        }
        assertThat(roles).as(WHAT_TO_DO).isEqualTo(new TreeMap<>(ROLES));
        assertThat(picks).as(WHAT_TO_DO).isEqualTo(new TreeMap<>(PICKS));
    }

    private static String spelled(Set<String> rights) {
        return String.join(",", new TreeSet<>(rights));
    }
}
