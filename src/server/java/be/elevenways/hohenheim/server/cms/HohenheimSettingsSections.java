package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.security.CountryRules;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.backup.AreaStorages;
import be.elevenways.hohenheim.server.database.ControlPlaneBackups;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.server.page.SettingsOperations;
import be.elevenways.zenit.cms.server.page.SettingsPage;
import be.elevenways.zenit.common.brand.Brands;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.setting.SettingGroup;
import be.elevenways.zenit.delivery.DeliverySettings;
import be.elevenways.zenit.delivery.server.cms.DeliverySettingsLabels;
import be.elevenways.zenit.delivery.server.cms.MailWayResource;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.function.Function;

/**
 * The operator sections of Hohenheim's settings page, in the order an operator reads them; zenit's own settings follow
 * behind "Framework (advanced)".
 *
 * AIDEV-NOTE: every group of {@link HohenheimSettings#HOHENHEIM} belongs to exactly ONE section here: the page's
 * framework mount leaves the whole Hohenheim group out once any section offers part of it, so zenit-cms refuses the
 * page at boot when a group is named by no section (SettingsPage) and {@code AdminSettingsMountsTest} pins it. A
 * section keeps every setting's stored path (the section key only prefixes the page's input names and anchors). The
 * resource sections (templates, images, git, engines, channels, backup targets, tasks) are the Settings cluster's
 * tabs, never settings here.
 *
 * AIDEV-NOTE: a section of several groups draws them in the order named here (SettingsPage.frameworkSection), and
 * the page opens on the first group of the first section: General, the proxy's group (what this server answers for
 * names it does not serve and which proxies stand in front of it, the boards' "General"). The mockups' order follows
 * (boards Settings, Settings-Proxy, Settings-Notifications); the sections they do not draw come after Blocking, the
 * installation's own plumbing last. The section list draws one row per section (HohenheimPanel, SECTION_ROWS).
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
public enum HohenheimSettingsSections {

    GENERAL("general", HohenheimMicrocopy.SETTINGS_SECTION.of("section_general"), HohenheimSettings.Proxy.GROUP),
    HTTPS("https", HohenheimMicrocopy.SETTINGS_SECTION.of("section_https"), HohenheimSettings.Ssl.GROUP),
    BACKUPS("backups", HohenheimMicrocopy.SETTINGS_SECTION.of("section_backups"),
        HohenheimSettings.Database.GROUP, HohenheimSettings.Backup.GROUP),
    NOTIFICATIONS(label -> SettingsPage.frameworkGroup(DeliverySettingsLabels.MOUNT_KEY, label, DeliverySettings.ROOT),
        "notifications", HohenheimMicrocopy.SETTINGS_SECTION.of("section_notifications")),
    DNS("dns", HohenheimMicrocopy.SETTINGS_SECTION.of("section_dns"), HohenheimSettings.Dns.GROUP),
    BLOCKING("blocking", HohenheimMicrocopy.SETTINGS_SECTION.of("section_blocking"),
        HohenheimSettings.Security.GROUP),
    APPS("apps", HohenheimMicrocopy.SETTINGS_SECTION.of("section_apps"),
        HohenheimSettings.Instances.GROUP, HohenheimSettings.Builds.GROUP, HohenheimSettings.Releases.GROUP,
        HohenheimSettings.Previews.GROUP, HohenheimSettings.Dev.GROUP, HohenheimSettings.Files.GROUP,
        HohenheimSettings.Sftp.GROUP,
        HohenheimSettings.Stacks.GROUP,
        HohenheimSettings.Quota.GROUP,
        HohenheimSettings.Sandboxes.GROUP),
    HOSTS("hosts", HohenheimMicrocopy.SETTINGS_SECTION.of("section_hosts"),
        HohenheimSettings.Hosts.GROUP, HohenheimSettings.Capacity.GROUP, HohenheimSettings.Networks.GROUP,
        HohenheimSettings.Incus.GROUP),
    // How people sign in: the protected paths' sessions and the Proteus SSO login.
    SIGNIN("signin", HohenheimMicrocopy.SETTINGS_SECTION.of("section_signin"),
        HohenheimSettings.ProxyAuth.GROUP, HohenheimSettings.AuthProteus.GROUP),
    // The spam service it uses (board FO138): the one choice, Hohenheim's own part, above the spam service's own
    // settings under their own heading, which its backend reads from the service; a read of the section opens with the
    // part's state.
    ABUSE(HohenheimSettingsSections::abuse, "spam", HohenheimMicrocopy.SETTINGS_SECTION.of("section_abuse")),
    // The installation's name and look, and who runs it: zenit's brand group, offered here rather than behind
    // "Framework (advanced)" because the people an installation serves read it.
    BRAND(label -> SettingsPage.frameworkGroup("brand", label, Brands.BRAND), "brand",
        HohenheimMicrocopy.SETTINGS_SECTION.of("section_brand")),
    // The installation's own plumbing: its name among the servers it is linked to, its roles, where it keeps files,
    // what it logs, how it confines host processes, whether it is a trap.
    INSTALLATION("installation", HohenheimMicrocopy.SETTINGS_SECTION.of("section_installation"),
        HohenheimSettings.Cluster.GROUP, HohenheimSettings.Roles.GROUP, HohenheimSettings.Storage.GROUP,
        HohenheimSettings.Logging.GROUP, HohenheimSettings.Traffic.GROUP, HohenheimSettings.Process.GROUP,
        HohenheimSettings.SshTrap.GROUP);

    private final String key;
    private final Microcopy label;
    private final List<SettingGroup> groups;
    private final @Nullable Function<Microcopy, SettingsPage.@Nullable Mount> elsewhere;

    /** A section over groups of Hohenheim's own settings, its key the mount key. */
    HohenheimSettingsSections(@NonNull String key, @NonNull Microcopy label, @NonNull SettingGroup... groups) {
        this.key = key;
        this.label = label;
        this.groups = List.of(groups);
        this.elsewhere = null;
    }

    /** A section over another settings home (the notifications channels, the spamservice backend) under its own key. */
    HohenheimSettingsSections(@NonNull Function<Microcopy, SettingsPage.@Nullable Mount> mount, @NonNull String key,
                              @NonNull Microcopy label) {
        this.key = key;
        this.label = label;
        this.groups = List.of();
        this.elsewhere = mount;
    }

    /** @return the word a caller names the section by, as the assistant's settings tools take it */
    public @NonNull String key() {
        return key;
    }

    /**
     * @return the word the section's write tool is named by ({@code settings_<word>_set}): the board's word where it
     *     renamed the section's subject (FO137), else the key, which then names the operation alone
     */
    public @NonNull String toolWord() {
        return switch (this) {
            case HOSTS -> "servers";
            case GENERAL, HTTPS, BACKUPS, NOTIFICATIONS, DNS, BLOCKING, APPS, SIGNIN, ABUSE, BRAND, INSTALLATION -> key;
        };
    }

    /** @return the assistant's tool that writes the section's settings */
    public @NonNull String writeTool() {
        return writeNamed(this.toolWord());
    }

    /**
     * @return the id of the operation that writes the section's settings, named by its key (stored); its tool answers
     *     under it as a former name where {@link #writeTool} differs
     */
    public @NonNull String writeOperation() {
        return writeNamed(this.key);
    }

    /** @return the settings write named by that word: {@code settings_<word>_set} */
    private static @NonNull String writeNamed(@NonNull String word) {
        return "settings_" + word + "_set";
    }

    /**
     * @return the section offering the group
     * @throws IllegalArgumentException for a group no section offers, which SettingsPage refuses at boot already
     */
    public static @NonNull HohenheimSettingsSections offering(@NonNull SettingGroup group) {
        for (HohenheimSettingsSections section : values()) {
            if (section.groups.contains(group)) return section;
        }
        throw new IllegalArgumentException("No settings section offers group " + group.getPath());
    }

    /** @return the section as the settings operations read and write it, over the mount the page shows */
    public SettingsOperations.@NonNull Section section() {
        return new SettingsOperations.Section(key, label, this::mount, SettingsPage.DEFAULT_SLUG);
    }

    /**
     * @return whether this process declares the section's settings, so a write's input derives from them; the spam
     *         service declares its own, which reach this process only in its answers
     */
    public boolean settingsDeclaredHere() {
        return switch (this) {
            case ABUSE -> false;
            case GENERAL, HTTPS, BACKUPS, NOTIFICATIONS, DNS, BLOCKING, APPS, HOSTS, SIGNIN, BRAND, INSTALLATION -> true;
        };
    }

    /** @return the groups of Hohenheim's own settings this section offers; none for a section over another home */
    public @NonNull List<SettingGroup> groups() {
        return groups;
    }

    /** @return the section's heading */
    public @NonNull Microcopy label() {
        return label;
    }

    /** @return the icon heading the section (boards Settings and Settings-Notifications) */
    public @NonNull Icon icon() {
        return Icon.of(switch (this) {
            case GENERAL -> "sliders";
            case HTTPS -> "lock";
            case BACKUPS -> "box-archive";
            case NOTIFICATIONS -> "bell";
            case DNS -> "sitemap";
            case BLOCKING -> "shield-halved";
            case APPS -> "cubes";
            case HOSTS -> "server";
            case SIGNIN -> "id-badge";
            case ABUSE -> "robot";
            case BRAND -> "palette";
            case INSTALLATION -> "hard-drive";
        });
    }

    /** @return the slugs of the resources whose lists the section holds above its settings, in display order */
    public @NonNull List<String> records() {
        return switch (this) {
            case BACKUPS -> List.of(HohenheimSlugs.STORAGES);
            case NOTIFICATIONS -> List.of(HohenheimSlugs.NOTIFICATIONS, MailWayResource.SLUG);
            case GENERAL, HTTPS, DNS, BLOCKING, APPS, HOSTS, SIGNIN, ABUSE, BRAND, INSTALLATION -> List.of();
        };
    }

    /** @return whether the Settings cluster's other pages are listed right after this section */
    public boolean clusterMembersFollow() {
        return switch (this) {
            case NOTIFICATIONS -> true;
            case GENERAL, HTTPS, BACKUPS, DNS, BLOCKING, APPS, HOSTS, SIGNIN, ABUSE, BRAND, INSTALLATION -> false;
        };
    }

    /** @return the section's mount under its icon, or null when this boot never loaded the settings file it edits */
    public SettingsPage.@Nullable Mount mount() {
        SettingsPage.Mount mount;
        if (elsewhere != null) {
            mount = elsewhere.apply(label());
        } else {
            SettingGroup[] own = groups.toArray(SettingGroup[]::new);
            mount = own.length == 1
                ? SettingsPage.frameworkGroup(key, label(), own[0])
                : SettingsPage.frameworkSection(key, label(), own);
        }
        if (mount == null) {
            return null;
        }
        mount = mount.withIcon(icon());
        // The recovery archive's storage says, at the end of its row and in the section's read, why it takes no
        // archive now, else whether it shares drives with the database it holds, as an app's storage says it.
        if (this == BLOCKING) {
            return mount.withStatus(HohenheimSettings.Security.SPAMHAUS_DROP_ENABLED, access -> ListedWords.status())
                .withStatus(HohenheimSettings.Security.SSH_COUNTRIES, access -> CountryWords.status(CountryRules.Rule.SSH))
                .withStatus(HohenheimSettings.Security.REFUSED_COUNTRIES,
                    access -> CountryWords.status(CountryRules.Rule.REFUSED));
        }
        return this == BACKUPS ? mount.withStatus(HohenheimSettings.Database.CONTROL_PLANE_BACKUP_TARGET,
            access -> recoveryPlace()) : mount;
    }

    /** @return why the recovery archive's storage takes no archive now, else where it lies; null with none chosen */
    private static @Nullable Microcopy recoveryPlace() {
        Microcopy refused = ControlPlaneBackups.destinationRefusal();
        return refused != null ? refused : AreaStorages.besideRecovery();
    }

    /** @return the Abuse protection mount: the one choice as its part, the spam service's own settings under theirs */
    private static SettingsPage.@NonNull Mount abuse(@NonNull Microcopy label) {
        SpamserviceSettingsBackend backend = new SpamserviceSettingsBackend();
        return new SettingsPage.Mount(SpamserviceChoicePage.SETTINGS_MOUNT, label, backend)
            .withPart(HohenheimMicrocopy.SPAMSERVICE.of("choice_heading"), null, SpamserviceChoicePage.sectionPart(),
                SpamservicePartWords::reading)
            .withSettingsHeading(HohenheimMicrocopy.SPAMSERVICE.of("own_settings_heading"), backend::readFrom);
    }

    /** @return the anchor of one of this section's groups on the settings page, for a deep link */
    public @NonNull String anchorOf(@NonNull SettingGroup group) {
        if (!groups.contains(group)) {
            throw new IllegalArgumentException("Section " + key + " does not offer group " + group.getPath());
        }
        return SettingsPage.anchor(key, groups.size() == 1 ? "" : group.getName());
    }
}
