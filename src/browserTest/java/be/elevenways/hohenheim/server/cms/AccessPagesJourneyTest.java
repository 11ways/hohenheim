package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.security.BanState;
import be.elevenways.hohenheim.server.auth.types.BasicAuthProviderType;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.security.BanService;
import be.elevenways.hohenheim.server.security.HohenheimSecurity;
import be.elevenways.hohenheim.test.HohenheimHttpTestBase;
import be.elevenways.hohenheim.test.ManyBans;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.server.Accounts;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.test.support.DatasourceProbe;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * The Access pages read by what an operator asks of them: a list by what it lets in and where it is used, the blocked
 * addresses that are blocked now, and the sign-in providers beside people in one Access area, where a person's
 * address can be confirmed.
 *
 * @author Jelle De Loecker
 * @since  0.2.0
 */
class AccessPagesJourneyTest extends HohenheimHttpTestBase {

    @Test
    void anAccessListSaysWhatItLetsInAndWhereItIsUsed() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Row shop = site("shop-" + suffix);
        Row wiki = site("wiki-" + suffix);
        int staff = list("Staff " + suffix);
        rule(staff, AccessRuleModel.TYPE_BASIC_AUTH, Map.of("username", "anna", "password", "correct horse"));
        rule(staff, AccessRuleModel.TYPE_BASIC_AUTH, Map.of("username", "jan", "password", "battery staple"));
        protect(shop, "/wp-admin", staff);
        wiki.set(SiteModel.ACCESS_LIST_ID, staff);
        Models.get(SiteModel.class).save(wiki);
        int unused = list("Unused " + suffix);

        // 1. The lists read by what they let in and how many places use them, in words.
        String lists = adminGet("/admin/access-lists?q=" + suffix).body();
        assertThat(lists).as("step 1: a lets-in column").contains("Lets in");
        assertThat(lists).as("step 1: a password list says who it lets in").contains("With a password, 2 people");
        assertThat(lists).as("step 1: the list is used in two places").contains("2 places");
        assertThat(lists).as("step 1: a list nothing uses says so").contains("No rules yet")
            .contains("Nothing yet");

        // 2. A list's rules tab names every place it guards in one line: a whole app, or one path on an app, each
        //    leading to its app.
        HttpResponse<String> rules = adminGet("/admin/access-lists/" + staff + "/page/rules");
        assertThat(rules.statusCode()).as("step 2: the rules tab renders").isEqualTo(200);
        String guards = rendered(rules.body());
        assertThat(guards).as("step 2: the whole wiki is guarded, leading to it")
            .contains("/admin/sites/" + wiki.get(SiteModel.ID)).contains("wiki-" + suffix).contains("(whole app)");
        assertThat(guards).as("step 2: one path on the shop").contains("/wp-admin on shop-" + suffix);

        // 3. A list nothing uses says so.
        assertThat(adminGet("/admin/access-lists/" + unused + "/page/rules").body())
            .as("step 3: an unused list says nothing uses it").contains("Guards nothing yet.");

        // 4. The lists page says what a list is for, and makes a list through its one header action: no quick-add bar
        //    beside the search.
        assertThat(lists).as("step 4: the lead says what a list is for").contains("Who may reach a protected path");
        assertThat(lists).as("step 4: no quick-add bar").doesNotContain("data-cms-quick-add-open");
    }

    @Test
    void theBlockedAddressesOpenOnWhatIsBlockedNow() throws Exception {
        ban("203.0.113.41", "Tried 26 names this server does not serve", true);
        ban("203.0.113.42", "An old block", false);
        Row legacy = ban("203.0.113.43", "score 26 over threshold", true);
        legacy.set(BanModel.SOURCE, BanModel.SOURCE_AUTO);
        legacy.set(BanModel.EVENT_TYPE, SecurityEventTypes.DOMAIN_MISS);
        Models.get(BanModel.class).save(legacy);
        Row permanent = ban("203.0.113.44", "Login attempts on /wp-admin", true);
        permanent.set(BanModel.EXPIRES_AT, null);
        Models.get(BanModel.class).save(permanent);

        // 1. The list opens on the addresses blocked NOW, a default the reader can remove.
        String now = adminGet("/admin/bans").body();
        assertThat(now).as("step 1: the default reads as blocked now").contains("Blocked now");
        assertThat(now).as("step 1: a blocked address is listed with why").contains("203.0.113.41")
            .contains("Tried 26 names this server does not serve");
        assertThat(now).as("step 1: a lifted block stays out of the default view").doesNotContain("203.0.113.42");
        assertThat(now.replaceAll("<[^>]+>", " ")).as("step 1: the columns read address, by and until")
            .containsPattern("\\bAddress\\b").containsPattern("\\bBy\\b").containsPattern("\\bUntil\\b");
        // 1b. How long each was banned for, and where when that is not everywhere, stands under its address; the
        //     reason has a column of its own, so an hour's pause of SSH and a month's ban of everything differ.
        Instant made = Now.instant();
        Row pause = ban("203.0.113.46", "Tried a user name nobody has here", true);
        pause.set(BanModel.SCOPE, BanScope.SSH.token());
        pause.set(BanModel.CREATED_AT, made);
        pause.set(BanModel.EXPIRES_AT, made.plus(Duration.ofHours(1)).minusMillis(40));
        Models.get(BanModel.class).save(pause);
        Row month = ban("203.0.113.47", "Asked 26 times for names this server does not serve", true);
        month.set(BanModel.SCOPE, BanScope.EVERYTHING.token());
        month.set(BanModel.CREATED_AT, made);
        month.set(BanModel.EXPIRES_AT, made.plus(Duration.ofDays(30)).minusMillis(40));
        Models.get(BanModel.class).save(month);
        String lengths = adminGet("/admin/bans").body().replaceAll("(?s)<script.*?</script>", "")
            .replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ");
        assertThat(lengths).as("step 1b: THE ASSERTION, an hour of SSH alone, and why")
            .containsPattern("203\\.0\\.113\\.46 1 hour, SSH .{0,40}Tried a user name nobody has here");
        assertThat(lengths).as("step 1b: THE ASSERTION, a month of everything, and why")
            .containsPattern("203\\.0\\.113\\.47 30 days .{0,40}Asked 26 times for names this server does not serve");
        assertThat(lengths).as("step 1b: one without an end").containsPattern("203\\.0\\.113\\.44 Permanent");


        // 2. An automatic block stored with the old score line reads as what tipped it in the current style, from its
        //    stored event type: never as a score, never as "Went over the limit for".
        String legacyRow = now.substring(now.indexOf("203.0.113.43"));
        assertThat(legacyRow.substring(0, Math.min(legacyRow.length(), 1500)))
            .as("step 2: the old score line reads as its event, without a count it never recorded")
            .contains("Asked for names this server does not serve");
        assertThat(now).as("step 2: the score and the old wording are gone")
            .doesNotContain("score 26 over threshold").doesNotContain("Went over the limit");
        String rendered = now.replaceAll("(?s)<script.*?</script>", "");
        String renderedRow = rendered.substring(rendered.indexOf("203.0.113.43"));
        // The row from its address up to its state cell, which follows the By cell.
        assertThat(renderedRow.substring(0, renderedRow.indexOf("data-state=")))
            .as("step 2: by the threat scorer reads as the source's word, never its stored token")
            .contains("Automatic").doesNotContain(">auto<");

        // 3. The page is the blocked addresses, blocked through its one header action and its form; no quick-add
        //    bar.
        assertThat(now).as("step 3: named Blocked addresses").contains("Blocked addresses");
        assertThat(now).as("step 3: the header action").contains("Block an address");
        assertThat(now).as("step 3: no quick-add bar").doesNotContain("data-cms-quick-add-open");
        assertThat(now).as("step 3: the old words are gone").doesNotContain("IP bans");

        // 4. A block without an expiry holds until it is lifted, and says so; the row action reads "Lift".
        assertThat(now).as("step 4: no expiry reads as until lifted").contains("Until lifted");
        assertThat(now).as("step 4: the row action reads Lift").contains("Lift").doesNotContain("Lift ban");
        assertThat(now).as("step 4: a block that holds offers its Lift").contains("lift_ban");

        // 5. A block past its expiry that the sweep has not cleared yet (stored active) is not blocked now: one
        //    definition answers the filter, the state cell and Lift (once listed under "Blocked now" as Expired,
        //    with Lift offered).
        Row expired = ban("203.0.113.45", "Held until a minute ago", true);
        expired.set(BanModel.EXPIRES_AT, Now.instant().minus(Duration.ofMinutes(1)));
        Models.get(BanModel.class).save(expired);
        assertThat(BanModel.blockedNow(expired, Now.instant())).as("step 5: an expired block is not blocked now")
            .isFalse();
        assertThat(BanState.of(expired, Now.instant())).as("step 5: its state reads expired")
            .isEqualTo(BanState.EXPIRED);
        assertThat(adminGet("/admin/bans").body()).as("step 5: the default Blocked now view leaves it out")
            .contains("203.0.113.41").doesNotContain("203.0.113.45");
        String notBlocked = adminGet("/admin/bans?filter." + BanModel.BLOCKED_NOW + "=false").body();
        assertThat(notBlocked).as("step 5: it is listed among the blocks that do not hold")
            .contains("203.0.113.45").contains("data-state=\"" + BanState.EXPIRED.token() + "\"")
            .doesNotContain("203.0.113.41");
        assertThat(notBlocked).as("step 5: and no block there offers Lift, the expired one included")
            .doesNotContain("lift_ban");
        // 5b. A lifted block's "Until" is when it was lifted, never the expiry it no longer has.
        Row lifted = Models.get(BanModel.class).find().where(BanModel.IP.eq("203.0.113.42")).first();
        Instant liftedAt = lifted.get(BanModel.LIFTED_AT);
        Instant formerExpiry = lifted.get(BanModel.EXPIRES_AT);
        assertThat(BanState.until(lifted)).as("step 5b: until reads the lift").isEqualTo(liftedAt);
        assertThat(notBlocked).as("step 5b: the lifted row's Until is its lift")
            .contains("datetime=\"" + liftedAt + "\"")
            .doesNotContain("datetime=\"" + formerExpiry + "\"");

        // 5c. With no miss in the past hour the Recent misses card says so in one sentence, with no stray "Unknown"
        //     beside it (the empty state used to be a fact without a value).
        Duration offset = Now.offset();
        Now.setOffset(offset.plus(BanParts.RECENT_MISSES).plusMinutes(1));
        String quiet;
        try {
            quiet = adminGet("/admin/bans").body().replaceAll("(?s)<script.*?</script>", "");
        } finally {
            Now.setOffset(offset);
        }
        String quietCard = quiet.substring(quiet.indexOf("Recent misses"));
        quietCard = quietCard.substring(0, Math.min(quietCard.length(), 1500));
        assertThat(quietCard).as("step 5c: the empty state is its sentence")
            .contains("No address asked for a name this server does not serve in the past hour")
            .doesNotContain("widget-fact-empty").doesNotContain("Unknown");

        // 6. Recent misses: the threat scorer's requests for names this server does not serve,
        //    one line per address, the most recent names first and the rest counted.
        String scanner = "198.51.100." + (100 + (int) (Math.random() * 100));
        HohenheimSecurity.scorer().recordMiss(scanner, "admin.example.net");
        HohenheimSecurity.scorer().recordMiss(scanner, "git.example.com");
        HohenheimSecurity.scorer().recordMiss(scanner, "WWW.Example.org");
        String misses = adminGet("/admin/bans").body();
        assertThat(misses).as("step 6: the card under the list").contains("Recent misses")
            .contains("Requests for names this server does not serve, the past hour");
        String missLine = misses.substring(misses.indexOf(scanner));
        assertThat(missLine.substring(0, Math.min(missLine.length(), 800)))
            .as("step 6: the address's line names its newest misses and counts the rest")
            .contains("Asked for www.example.org, git.example.com and 1 more");

        // 6b. The networks run by criminals: the card says from when the list is, whose it is and how many are refused; the
        //     list searched for an address in one says so.
        StringBuilder drop = new StringBuilder("# taken ").append(Now.instant()).append('\n');
        for (int family : new int[] {600, 20}) {
            for (int i = 0; i < family; i++) {
                drop.append("{\"cidr\":\"").append(family == 20 ? "2a0e:" + (1000 + i) + "::/32"
                    : "45." + i / 256 + "." + i % 256 + ".0/24").append("\",\"sblid\":\"SBL").append(i).append("\"}\n");
            }
            drop.append("{\"type\":\"metadata\",\"timestamp\":").append(Now.instant().getEpochSecond())
                .append(",\"records\":").append(family).append(",\"copyright\":\"(c) The Spamhaus Project SLU\"}\n");
        }
        Path kept = DataDirectory.resolve("spamhaus-drop", "list.txt");
        Files.createDirectories(kept.getParent());
        Files.writeString(kept, drop);
        assertThat(misses).as("step 6b: switched off, no card").doesNotContain("Networks run by criminals");
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SPAMHAUS_DROP_ENABLED, true);
        try {
            assertThat(HohenheimSecurity.awaitHostnamesIdle(Duration.ofSeconds(10))).as("step 6b").isTrue();
            assertThat(adminGet("/admin/bans").body()).as("step 6b: the card").contains("Networks run by criminals")
                .contains("(c) The Spamhaus Project SLU").contains("620").doesNotContain("45.0.7.0/24");
            assertThat(adminGet("/admin/bans?text=45.0.7.9").body()).as("step 6b: searched for one of them")
                .contains("45.0.7.9 is refused: it lies in 45.0.7.0/24").contains("SBL7");
            assertThat(BanService.INSTANCE.isBanned("45.0.7.9")).as("step 6b: at the websites").isTrue();
            assertThat(BanService.INSTANCE.blockingNow("45.0.7.9")).as("step 6b: no ban").isEmpty();
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.SPAMHAUS_DROP_ENABLED, false);
        }

        // 7. Never block: the security.never_ban setting as it stands, with the way to change it in settings.
        List<String> previous = Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN);
        Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, List.of("203.0.113.0/28"));
        try {
            String never = adminGet("/admin/bans").body();
            assertThat(never).as("step 7: the Never block card").contains("Never block")
                .contains("203.0.113.0/28")
                .as("step 7: this server's own addresses are never blocked either")
                .contains("Its own addresses and local networks").contains("Every address in this network");
            assertThat(never.replace("&amp;", "&")).as("step 7: changed where every setting is, the security group")
                .contains("Change in settings")
                .contains(AttentionCollector.securitySettingsTarget().toUrl());

            // 8. Blocking one of them by hand is refused with why, whole in the reader's language.
            assertThat(refusedToBan("203.0.113.5", "en")).as("step 8: on the list")
                .isEqualTo("This IP cannot be banned: on the security.never_ban allowlist");
            assertThat(refusedToBan("203.0.113.5", "nl")).as("step 8: on the list, in Dutch").isEqualTo("Dit"
                + " IP-adres kan niet verbannen worden: op de lijst van nooit te verbannen adressen (security.never_ban)");
            assertThat(refusedToBan("127.0.0.1", "nl")).as("step 8: this server itself, in Dutch")
                .isEqualTo("Dit IP-adres kan niet verbannen worden: een loopbackadres");
        } finally {
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Security.NEVER_BAN, previous);
        }

        // 9. The list asks as much with one block as with 50,000, and reads at most a page of them.
        DatasourceProbe probe = DatasourceProbe.on((SqlDatasource) Models.get(BanModel.class).getResolvedDatasource());
        Runnable list = () -> adminFetched("/admin/bans");
        list.run();
        DatasourceProbe.Statements few = probe.statementsOf(list);
        try (ManyBans many = ManyBans.inForce()) {
            list.run();
            DatasourceProbe.Statements full = probe.statementsOf(list);
            few.requireFlat(full, "step 9: a handful of blocks or 50,000");
            assertThat(full.rowsRead()).as("step 9: rows read").isLessThan(few.rowsRead() + 200);
        }
    }

    @Test
    void signInProvidersSitBesidePeopleAndSayWhereTheyAreUsed() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Row provider = provider("Acme " + suffix);
        int list = list("Acme staff " + suffix);
        rule(list, AccessRuleModel.TYPE_AUTH_PROVIDER, Map.of("provider_id", provider.get(SiteAuthProviderModel.ID)));
        provider("Unused " + suffix);

        // 1. The Access area's tabs reach the sign-in providers beside people and blocked addresses.
        String access = adminGet("/admin/access-lists").body();
        assertThat(access).as("step 1: the providers are a tab of the Access area").contains("/admin/auth-providers")
            .contains("/admin/bans").contains("/admin/users");

        // 2. Each provider says how many places use it.
        String providers = adminGet("/admin/auth-providers?q=" + suffix).body();
        assertThat(providers).as("step 2: a used-by column").contains("Used by");
        assertThat(providers).as("step 2: one list's rule uses the provider").contains("1 place");
        assertThat(providers).as("step 2: an unused provider says so").contains("Not used yet");

        // 3. The providers tab reads Sign-in providers.
        assertThat(access).as("step 3: the tab reads sign-in providers").contains("Sign-in providers")
            .doesNotContain("Auth providers");

        // 4. The People page has one button to add somebody, Add a person, its primary: no New user beside it.
        String people = adminGet("/admin/users").body();
        String invite = people.substring(people.indexOf("data-action-id=\"zenit:invite_user\""));
        assertThat(invite.substring(0, invite.indexOf("</pl-button>"))).as("step 4: one primary button, in its words")
            .contains("variant=\"primary\"", "Add a person");
        assertThat(people).as("step 4: and no second way in").doesNotContain("data-cms-create");

        // 5. A person whose address nobody confirmed is offered "Confirm address" on the People list, the local half of
        //    joining a Proteus sign-in to the account by its address.
        UUID unconfirmed = Accounts.create("people-" + suffix + "@example.com", "People " + suffix, true);
        assertThat(adminGet("/admin/users?q=people-" + suffix).body()).as("step 5: the row offers Confirm address")
            .contains("/admin/users/invoke/zenit.confirm_address?ids=" + unconfirmed);
    }

    private static Row site(String name) {
        SiteModel sites = Models.get(SiteModel.class);
        Row site = sites.createEmptyRow();
        site.set(SiteModel.NAME, name);
        site.set(SiteModel.SLUG, name);
        site.set(SiteModel.UPSTREAM_KIND, "hohenheim:static");
        site.set(SiteModel.SETTINGS, Map.of("root_path", "/tmp"));
        site.set(SiteModel.ENABLED, false);
        sites.save(site);
        return site;
    }

    private static int list(String name) {
        Row list = Models.get(AccessListModel.class).createEmptyRow();
        list.set(AccessListModel.NAME, name);
        list.set(AccessListModel.SATISFY, AccessListModel.SATISFY_ANY);
        Models.get(AccessListModel.class).save(list);
        return list.get(AccessListModel.ID);
    }

    /** @return what refuses a ban by hand of that address, as a reader of that language reads it */
    private static String refusedToBan(String ip, String language) {
        Violations refused = catchThrowableOfType(Violations.class, () -> BanParts.requireBannable(ip, null));
        return refused.all().getFirst().message().resolve(LocaleChain.ofTags(language), Zenit.getMessageResolver());
    }

    private static void rule(int listId, String type, Map<String, Object> data) {
        Row rule = Models.get(AccessRuleModel.class).createEmptyRow();
        rule.set(AccessRuleModel.ACCESS_LIST_ID, listId);
        rule.set(AccessRuleModel.TYPE, type);
        rule.set(AccessRuleModel.DATA, new LinkedHashMap<>(data));
        rule.set(AccessRuleModel.ENABLED, true);
        Models.get(AccessRuleModel.class).save(rule);
    }

    private static void protect(Row site, String path, int listId) {
        Row row = Models.get(ProtectedPathModel.class).createEmptyRow();
        row.set(ProtectedPathModel.SITE_ID, site.get(SiteModel.ID));
        row.set(ProtectedPathModel.PATH, path);
        row.set(ProtectedPathModel.ACCESS_LIST_ID, listId);
        Models.get(ProtectedPathModel.class).save(row);
    }

    private static Row ban(String ip, String reason, boolean active) {
        Row ban = Models.get(BanModel.class).createEmptyRow();
        ban.set(BanModel.IP, ip);
        ban.set(BanModel.REASON, reason);
        ban.set(BanModel.SOURCE, BanModel.SOURCE_MANUAL);
        ban.set(BanModel.ACTIVE, active);
        ban.set(BanModel.EXPIRES_AT, Now.instant().plus(Duration.ofHours(12)));
        if (!active) {
            ban.set(BanModel.LIFTED_AT, Now.instant());
        }
        Models.get(BanModel.class).save(ban);
        return ban;
    }

    private static Row provider(String name) {
        SiteAuthProviderModel providers = Models.get(SiteAuthProviderModel.class);
        Row provider = providers.createEmptyRow();
        provider.set(SiteAuthProviderModel.NAME, name);
        provider.set(SiteAuthProviderModel.PROVIDER_TYPE, "hohenheim:basic");
        provider.set(SiteAuthProviderModel.CONFIG, new BasicAuthProviderType()
            .normalizeConfigForSave(Map.of("credentials", Map.of("alice", "s3cret")), null));
        providers.save(provider);
        return provider;
    }
}
