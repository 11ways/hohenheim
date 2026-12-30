package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.AddressUse;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.Reputation;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.server.security.SecurityEvents;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tells the servers sharing the spam service of the SSH bans still in force from before such a ban was told to anybody.
 *
 * AIDEV-NOTE: a ban from then says nowhere who was behind it ({@link BanModel#SUSPECT} is empty), and that is the mark:
 * it is filled in once the spam service is seen to hold the verdict, so one whose report got lost is told again after a
 * restart and a confirmed one never. Only an event type that nobody but a program sets off counts; the others are left.
 *
 * @author Jelle De Loecker
 * @since  0.13.0
 */
public final class EarlierSshBans {

    public static final EarlierSshBans INSTANCE = new EarlierSshBans();

    /** From this day on every SSH ban over what only a program does was told as it was made. */
    static final Instant TOLD_SINCE = Instant.parse("2026-12-28T00:00:00Z");

    /** The most addresses one sweep asks about. */
    private static final int MOST_PER_SWEEP = 200;

    private final Set<Integer> told = ConcurrentHashMap.newKeySet();

    private EarlierSshBans() {
    }

    /** Tells of each once, and marks those the spam service holds; called by the hourly sweep. */
    public void tell() {
        SpamserviceClient client = SpamserviceConnection.get().client();
        if (client != null) {
            this.tell(client);
        }
    }

    void tell(@NonNull SpamserviceClient client) {
        BanModel bans = Models.get(BanModel.class);
        Instant now = Now.instant();
        int asked = 0;
        for (Row ban : bans.find().noCache().where(BanModel.ACTIVE.eq(true))
                .where(BanModel.SOURCE.eq(BanModel.SOURCE_AUTO)).where(BanModel.SUSPECT.isNull())
                .where(BanModel.CREATED_AT.lt(TOLD_SINCE)).all()) {
            String type = ban.get(BanModel.EVENT_TYPE);
            AddressUse use = AddressUse.fromToken(ban.get(BanModel.USED_BY));
            if (type == null || BanScope.forEventType(type) != BanScope.SSH || !ThreatScorer.onlyAProgram(type)
                    || !BanModel.blockedNow(ban, now) || use != null && use.shared()
                    || BanService.protection(BanService.addressOf(ban.get(BanModel.IP))) != null
                    || ProtectedVisitors.knownRefusal(ban.get(BanModel.IP), BanLadder.Suspect.PERHAPS_A_PERSON) != null) {
                continue;
            }
            if (asked++ >= MOST_PER_SWEEP) {
                return;
            }
            String address = BanService.addressOf(ban.get(BanModel.IP));
            // As far back as a sign-in at any server speaks for its address.
            Reputation reputation = client.reputationNow(address, KnownPeople.REMEMBERED_DAYS);
            if (reputation == null) {
                return;   // no answer: the next sweep goes on
            }
            if (ReputationScore.bannedOverSsh(reputation)) {
                bans.find().where(BanModel.ID.eq(ban.get(BanModel.ID)))
                    .assign(BanModel.SUSPECT, BanLadder.Suspect.PROGRAM.token())
                    .assign(BanModel.SEEN_AT, BanScope.SSH.token()).updateAll();
            } else if (reputation.positive().isEmpty() && this.told.add(ban.get(BanModel.ID))) {
                SecurityEvents.report(BanScope.SSH_ATTACKER_BANNED, address, Map.of(SharedReports.EVIDENCE_DETAIL, type));
            }
        }
    }
}
