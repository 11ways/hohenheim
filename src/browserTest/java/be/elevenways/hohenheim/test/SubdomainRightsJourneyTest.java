package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.model.DnsRecordModel;
import be.elevenways.hohenheim.model.DnsZoneModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.server.auth.TenantWrites;
import be.elevenways.hohenheim.server.cms.TenantScopes;
import be.elevenways.hohenheim.server.dns.DnsZoneStore;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * "Manage subdomains" of a domain (FO295): what its holder makes, changes and removes under the domain, and that
 * nothing of the domain itself and nothing of anybody else is ever theirs, on the writer every surface goes through.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
class SubdomainRightsJourneyTest extends HohenheimTestBase {

    private static final String ORIGIN = "subrights.test";

    private static int zone;
    private static int otherZone;
    private static int hosted;
    private static int mine;
    private static UserPrincipal holder;
    private static UserPrincipal stranger;

    @BeforeAll
    static void twoPeopleAndADomain() {
        holder = person("holder");
        stranger = person("stranger");
        zone = DnsFixtures.createZone(ORIGIN);
        otherZone = DnsFixtures.createZone("other-subrights.test");
        hosted = DnsFixtures.createZone("hosted." + ORIGIN);
        RecordGrants.grant(GrantSubjectType.USER, holder.id(), DnsZoneModel.MODEL_ID, zone,
            HohenheimCapabilities.MANAGE, true);
        mine = FixtureRows.site("Holder's site");
        RecordGrants.grant(GrantSubjectType.USER, holder.id(), SiteModel.MODEL_ID, mine, HohenheimCapabilities.MANAGE,
            true);
        // What stands under the domain already, none of it the holder's.
        record(zone, "@", DnsRecordModel.TYPE_A, "192.0.2.1");
        record(zone, "mail", DnsRecordModel.TYPE_A, "192.0.2.2");
        record(zone, "handed", DnsRecordModel.TYPE_NS, "ns1.elsewhere.test.");
        hostname(FixtureRows.site("Somebody's site"), "theirs." + ORIGIN);
        DnsZoneStore.INSTANCE.reload();
    }

    @Test
    void aHolderMakesChangesAndRemovesNamesUnderTheDomain() {
        // 1. Their own name, made with the right alone; the stranger is refused the same one.
        assertThatThrownBy(() -> made(stranger, zone, "shop", "192.0.2.9")).as("step 1: without the right")
            .isInstanceOf(Violations.class);
        Row shop = made(holder, zone, "shop", "192.0.2.10");

        // 2. They change it and what hangs off it.
        change(holder, shop, DnsRecordModel.VALUE.getName(), "192.0.2.11");
        assertThat((String) stored(shop).get(DnsRecordModel.VALUE)).as("step 2: changed").isEqualTo("192.0.2.11");
        Row proof = as(holder, () -> record(zone, "_acme-challenge.shop", DnsRecordModel.TYPE_TXT, "proof"));
        assertThat(mayAuthor(holder, shop)).as("step 2: and is offered it").isTrue();
        assertThat(mayAuthor(stranger, shop)).as("step 2: the stranger is not").isFalse();
        assertThat(listed(holder)).as("step 2: their list has theirs alone").contains("shop").doesNotContain("mail");

        // 3. Never into a top name, somebody else's name or another domain by a change either.
        for (String name : new String[] {"@", "_dmarc", "mail", "theirs", "*"}) {
            assertThatThrownBy(() -> change(holder, shop, DnsRecordModel.NAME.getName(), name))
                .as("step 3: renamed to %s", name).isInstanceOf(Violations.class);
        }
        assertThatThrownBy(() -> change(holder, shop, DnsRecordModel.ZONE_ID.getName(), otherZone))
            .as("step 3: moved to another domain").isInstanceOf(Violations.class);

        // 4. An address of theirs takes a free name; not one that somebody's record holds, which would hand them it.
        as(holder, () -> hostname(mine, "app." + ORIGIN));
        assertThatThrownBy(() -> as(holder, () -> hostname(mine, "mail." + ORIGIN)))
            .as("step 4: a name with somebody else's record").isInstanceOf(Violations.class);
        assertThatThrownBy(() -> as(holder, () -> hostname(mine, ORIGIN))).as("step 4: the domain itself")
            .isInstanceOf(Violations.class);

        // 5. Somebody's address takes a name of theirs later: its record is no longer theirs to point elsewhere.
        Row later = made(holder, zone, "later", "192.0.2.12");
        hostname(FixtureRows.site("Later site"), "later." + ORIGIN);
        assertThatThrownBy(() -> change(holder, later, DnsRecordModel.VALUE.getName(), "192.0.2.13"))
            .as("step 5: another's address now").isInstanceOf(Violations.class);

        // 6. An operator turns one of theirs into a top record: it went out of their hands with that.
        Row moved = made(holder, zone, "moved", "192.0.2.14");
        moved.set(DnsRecordModel.NAME, "_dmarc");
        moved.set(DnsRecordModel.TYPE, DnsRecordModel.TYPE_TXT);
        Models.get(DnsRecordModel.class).save(moved);
        assertThatThrownBy(() -> change(holder, moved, DnsRecordModel.VALUE.getName(), "v=DMARC1; p=none"))
            .as("step 6: the domain's own now").isInstanceOf(Violations.class);
        assertThat(mayAuthor(holder, moved)).as("step 6: nor offered").isFalse();

        // 7. They remove what they made.
        as(holder, () -> Models.get(DnsRecordModel.class).find().where(DnsRecordModel.ID.eq(
            (Integer) proof.get(DnsRecordModel.ID))).delete());
        assertThat(stored(proof)).as("step 7: gone").isNull();

        // 8. The right taken away: what they made stays and is theirs no more.
        RecordGrants.revoke(GrantSubjectType.USER, holder.id(), DnsZoneModel.MODEL_ID, zone,
            HohenheimCapabilities.MANAGE);
        try {
            assertThatThrownBy(() -> change(holder, shop, DnsRecordModel.VALUE.getName(), "192.0.2.15"))
                .as("step 8: no longer changed").isInstanceOf(Violations.class);
            assertThatThrownBy(() -> made(holder, zone, "again", "192.0.2.16")).as("step 8: nothing new")
                .isInstanceOf(Violations.class);
            assertThat(listed(holder)).as("step 8: nor listed").doesNotContain("shop");
            assertThat(TenantScopes.reachesZone(AccessContext.detached(holder),
                Models.get(DnsZoneModel.class).findById(otherZone))).as("step 8: another domain never").isFalse();
        } finally {
            RecordGrants.grant(GrantSubjectType.USER, holder.id(), DnsZoneModel.MODEL_ID, zone,
                HohenheimCapabilities.MANAGE, true);
        }
    }

    /** Every name the right does not give, each asked as a new record of the holder's. */
    @ParameterizedTest(name = "{0}: {2}")
    @CsvSource({"@, TXT, the top name", "_dmarc, TXT, what hangs off the top", "_acme-challenge, TXT, its certificates",
        "sel._domainkey, TXT, a mail signing key", "sel._domainkey.shop2, TXT, a signing key below",
        "*, A, every name", "*.free, A, every name below one", "mail, A, somebody's record",
        "_25._tcp.mail, TLSA, what hangs off somebody's record", "theirs, A, somebody's address",
        "below.theirs, A, below somebody's address", "below.handed, A, below a name handed to other name servers",
        "free, NS, handing a name to other name servers", "free, MX, mail", "free, CAA, who issues certificates",
        "x.hosted, A, a name of a domain hosted on its own"})
    void aNameTheRightDoesNotGiveIsRefused(String name, String type, String why) {
        assertThatThrownBy(() -> as(holder, () -> record(zone, name, type, type.equals("A") ? "192.0.2.20" : "x")))
            .as(why).isInstanceOf(Violations.class);
    }

    @Test
    void theRightOpensNothingOfTheDomainItself() {
        AccessContext access = AccessContext.detached(holder);
        assertThat(access.hasCapability(DnsZoneModel.MODEL_ID, zone, HohenheimCapabilities.SHARE))
            .as("nor may they hand it on").isFalse();
        assertThatThrownBy(() -> made(holder, otherZone, "shop", "192.0.2.21")).as("nor another domain")
            .isInstanceOf(Violations.class);
        assertThatThrownBy(() -> made(holder, hosted, "shop", "192.0.2.22")).as("nor one hosted below it")
            .isInstanceOf(Violations.class);
        // Who holds the domain hosted below alone writes its names there, never into the parent's own records.
        UserPrincipal below = person("below");
        RecordGrants.grant(GrantSubjectType.USER, below.id(), DnsZoneModel.MODEL_ID, hosted,
            HohenheimCapabilities.MANAGE, true);
        assertThatThrownBy(() -> made(below, zone, "own.hosted", "192.0.2.23")).as("nor its parent")
            .isInstanceOf(Violations.class);
        assertThat(stored(made(below, hosted, "own", "192.0.2.23"))).as("its own").isNotNull();
    }

    @Test
    void anAddressAtTheTopNameOpensNothingOfTheDomainItself() {
        // 1. An administrator gives somebody an address on the domain's top name and on one below it.
        UserPrincipal keeper = person("keeper");
        int redirect = FixtureRows.site("Redirect at the top");
        RecordGrants.grant(GrantSubjectType.USER, keeper.id(), SiteModel.MODEL_ID, redirect,
            HohenheimCapabilities.MANAGE, true);
        int top = DnsFixtures.createZone("top-" + ORIGIN);
        hostname(redirect, "top-" + ORIGIN);
        hostname(redirect, "www.top-" + ORIGIN);
        Row spf = record(top, "@", DnsRecordModel.TYPE_TXT, "v=spf1 -all");
        Row www = record(top, "www", DnsRecordModel.TYPE_A, "192.0.2.30");

        // 2. The domain's top, its policy, its mail signing keys and a wildcard stay the domain's.
        for (String name : new String[] {"@", "_dmarc", "_acme-challenge", "sel._domainkey", "*"}) {
            assertThatThrownBy(() -> as(keeper, () -> record(top, name, DnsRecordModel.TYPE_TXT, "mine")))
                .as("step 2: %s", name).isInstanceOf(Violations.class);
        }
        assertThatThrownBy(() -> change(keeper, spf, DnsRecordModel.VALUE.getName(), "v=spf1 +all"))
            .as("step 2: the SPF that stands").isInstanceOf(Violations.class);
        assertThatThrownBy(() -> as(keeper, () -> Models.get(DnsRecordModel.class).find()
            .where(DnsRecordModel.ID.eq((Integer) spf.get(DnsRecordModel.ID))).delete()))
            .as("step 2: nor removed").isInstanceOf(Violations.class);
        assertThat(mayAuthor(keeper, spf)).as("step 2: nor offered").isFalse();

        // 3. The name below is theirs as before, and the list holds what they may write.
        change(keeper, www, DnsRecordModel.VALUE.getName(), "192.0.2.31");
        assertThat((String) stored(www).get(DnsRecordModel.VALUE)).as("step 3: changed").isEqualTo("192.0.2.31");
        assertThat(listed(keeper)).as("step 3: listed").containsExactly("www");
    }

    private static Row made(UserPrincipal person, int in, String name, String value) {
        return as(person, () -> record(in, name, DnsRecordModel.TYPE_A, value));
    }

    private static void change(UserPrincipal person, Row record, String field, Object value) {
        Row now = Models.get(DnsRecordModel.class).findById(record.get(DnsRecordModel.ID));
        as(person, () -> {
            now.set(field, value);
            Models.get(DnsRecordModel.class).save(now);
            return now;
        });
    }

    private static boolean mayAuthor(UserPrincipal person, Row record) {
        return TenantWrites.mayAuthorRecord(AccessContext.detached(person), stored(record));
    }

    private static List<String> listed(UserPrincipal person) {
        return Models.get(DnsRecordModel.class).find().where(TenantScopes.DNS_RECORDS.criteria(
            AccessContext.detached(person))).all().stream().map(row -> (String) row.get(DnsRecordModel.NAME)).toList();
    }

    private static Row stored(Row record) {
        return Models.get(DnsRecordModel.class).find().noCache()
            .where(DnsRecordModel.ID.eq((Integer) record.get(DnsRecordModel.ID))).first();
    }

    private static <T> T as(UserPrincipal person, Supplier<T> work) {
        AtomicReference<T> done = new AtomicReference<>();
        TenantConduits.as(person, () -> done.set(work.get()));
        return done.get();
    }

    private static UserPrincipal person(String name) {
        UUID id = ApiSupport.user("subrights-" + name + "@hohenheim.local", "Subrights " + name);
        return new UserPrincipal(id, "Subrights " + name);
    }

    private static Row record(int in, String name, String type, String value) {
        Row row = Models.get(DnsRecordModel.class).createEmptyRow();
        row.set(DnsRecordModel.ZONE_ID, in);
        row.set(DnsRecordModel.NAME, name);
        row.set(DnsRecordModel.TYPE, type);
        row.set(DnsRecordModel.VALUE, value);
        row.set(DnsRecordModel.TTL, 300);
        row.set(DnsRecordModel.ENABLED, true);
        Models.get(DnsRecordModel.class).save(row);
        return row;
    }

    private static Row hostname(int site, String hostname) {
        Row row = Models.get(SiteDomainModel.class).createEmptyRow();
        row.set(SiteDomainModel.SITE_ID, site);
        row.set(SiteDomainModel.HOSTNAME, hostname);
        row.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        Models.get(SiteDomainModel.class).save(row);
        return row;
    }
}
