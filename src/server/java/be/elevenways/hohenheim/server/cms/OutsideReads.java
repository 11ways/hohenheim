package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.OutsideCell;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteOutageModel;
import be.elevenways.hohenheim.model.WatchedThingModel;
import be.elevenways.hohenheim.server.cluster.LinkedServers;
import be.elevenways.hohenheim.server.cluster.ServerSight;
import be.elevenways.hohenheim.server.notification.SiteOutages;
import be.elevenways.hohenheim.server.outside.CheckRounds;
import be.elevenways.hohenheim.server.outside.CheckTargets;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.server.operation.RecordReadLines;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * What an assistant's read of a watched thing (W) or an own address (D) says of its checks from outside, as the
 * Addresses list and the Uptime tab say it: whether it answers now or what is wrong since when, the open outage in
 * the alert's words, the recent asks, the share of 30 days, who asks it and how to page its past outages; and each
 * past outage's row of {@code list kind=outage} in the Uptime tab's words.
 *
 * AIDEV-NOTE: every value comes from the homes that draw the screens (OutsideCells, SiteOutages.toldWords,
 * AddressUptimePage.what), never a second wording; a page of records costs the same statements whatever its size
 * (OutsideCells.of reads the asks store twice and the open rows once, plus one read of the told rows, one count and
 * one code read). The past outages are listed by the record a field of theirs names: a thing's by the thing
 * (of=W12), an address's by its app (of=S3), whose list holds every address of that app and its inside readings. An
 * address is named by its site's own name here: no grant is read per record.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class OutsideReads {

    private static final RecordReadLines.Reader THINGS = OutsideReads::things;
    private static final RecordReadLines.Reader ADDRESSES = OutsideReads::addresses;
    private static final RecordReadLines.Reader OUTAGES = OutsideReads::outages;

    private OutsideReads() {
    }

    /** Registers the reads of watched things and addresses and the past outages' list lines; a repeat changes nothing. */
    public static void declare() {
        RecordReadLines.register(WatchedThingModel.MODEL_ID, OutsideReads.class, THINGS);
        RecordReadLines.register(SiteDomainModel.MODEL_ID, OutsideReads.class, ADDRESSES);
        RecordReadLines.registerListed(SiteOutageModel.MODEL_ID, OutsideReads.class,
            Set.of(SiteOutageModel.REASON.getName(), SiteOutageModel.DETAIL.getName(),
                SiteOutageModel.FAMILY.getName(), SiteOutageModel.ASKED_BY.getName()), OUTAGES);
    }

    /** @return the lines of a page of watched things */
    private static @NonNull Map<String, List<RecordReadLines.Line>> things(@NonNull Collection<String> keys,
                                                                          @NonNull AccessContext access) {
        List<UUID> ids = new ArrayList<>();
        for (String key : keys) {
            ids.add(UUID.fromString(key));
        }
        List<Row> things = ids.isEmpty() ? List.of()
            : Models.get(WatchedThingModel.class).find().where(WatchedThingModel.ID.in(ids)).all();
        if (things.isEmpty()) {
            return Map.of();
        }
        Map<UUID, Long> past = Models.get(SiteOutageModel.class).find()
            .where(SiteOutageModel.ENDED_AT.isNotNull()).countBy(SiteOutageModel.WATCHED_THING_ID, ids);
        Map<String, String> codes = RecordCodes.codesOf(Models.get(WatchedThingModel.class), things, access);
        return lines(things, access, thing -> {
            String key = String.valueOf(thing.get(WatchedThingModel.ID));
            String askedFrom = thing.get(WatchedThingModel.ASKED_FROM);
            return new Facts(key, CheckTargets.shownAddress(thing), CheckTargets.shownName(thing),
                askedFrom == null || askedFrom.isBlank() ? CheckRounds.askerNames() : List.of(askedFrom),
                past.getOrDefault(thing.get(WatchedThingModel.ID), 0L), codes.getOrDefault(key, key));
        });
    }

    /** @return the lines of a page of own addresses; a pattern no round asks says nothing */
    private static @NonNull Map<String, List<RecordReadLines.Line>> addresses(@NonNull Collection<String> keys,
                                                                             @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            ids.add(Integer.valueOf(key));
        }
        List<Row> domains = new ArrayList<>();
        for (Row domain : ids.isEmpty() ? List.<Row>of()
                : Models.get(SiteDomainModel.class).find().where(SiteDomainModel.ID.in(ids)).all()) {
            if (OutsideCells.keyOf(domain) != null) {
                domains.add(domain);
            }
        }
        if (domains.isEmpty()) {
            return Map.of();
        }
        List<Integer> siteIds = new ArrayList<>();
        for (Row domain : domains) {
            siteIds.add(domain.get(SiteDomainModel.SITE_ID));
        }
        List<Row> siteRows = Models.get(SiteModel.class).find().where(SiteModel.ID.in(siteIds)).all();
        Map<Integer, Row> sites = new HashMap<>();
        for (Row site : siteRows) {
            sites.put(site.get(SiteModel.ID), site);
        }
        Map<String, String> siteCodes = RecordCodes.codesOf(Models.get(SiteModel.class), siteRows, access);
        Map<Integer, Long> past = Models.get(SiteOutageModel.class).find()
            .where(SiteOutageModel.ENDED_AT.isNotNull()).countBy(SiteOutageModel.SITE_ID, siteIds);
        return lines(domains, access, domain -> {
            String address = addressOf(domain);
            Integer siteId = domain.get(SiteDomainModel.SITE_ID);
            Row site = sites.get(siteId);
            return new Facts(String.valueOf(domain.get(SiteDomainModel.ID)), address,
                site == null ? address : AppDirectory.nameOf(site), CheckRounds.askerNames(),
                past.getOrDefault(siteId, 0L), siteCodes.getOrDefault(String.valueOf(siteId), String.valueOf(siteId)));
        });
    }

    /**
     * What a read says of one record beside its cells.
     *
     * @param key     the record's key
     * @param address what its alert calls it
     * @param name    what it serves or is called
     * @param askers  the servers that ask it
     * @param past    the past outages its list holds
     * @param of      the code that list is asked by
     */
    private record Facts(@NonNull String key, @NonNull String address, @NonNull String name,
                         @NonNull List<String> askers, long past, @NonNull String of) {
    }

    /** @return per record, its lines, from the list's cells and its told outage, read once for the page */
    private static @NonNull Map<String, List<RecordReadLines.Line>> lines(@NonNull List<Row> rows,
                                                                         @NonNull AccessContext access,
                                                                         @NonNull Function<Row, Facts> facts) {
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        Function<Row, OutsideCells.Cells> cells = OutsideCells.of(rows, access);
        List<String> keys = new ArrayList<>();
        for (Row row : rows) {
            keys.add(Objects.requireNonNull(OutsideCells.keyOf(row)));
        }
        Map<String, Row> told = new HashMap<>();
        for (Row outage : Models.get(SiteOutageModel.class).find().noCache()
                .where(SiteOutageModel.OPEN_KEY.in(keys)).where(SiteOutageModel.DOWN_ALERTED_AT.isNotNull()).all()) {
            told.put(outage.get(SiteOutageModel.OPEN_KEY), outage);
        }
        String server = LinkedServers.ownName();
        UnaryOperator<Microcopy> askersTold = told.isEmpty() ? UnaryOperator.identity()
            : ServerSight.askersTold(access);
        for (Row row : rows) {
            Facts fact = facts.apply(row);
            OutsideCells.Cells cell = cells.apply(row);
            List<RecordReadLines.Line> said = new ArrayList<>();
            said(said, "outside_answers", cell.answer(), access);
            Row outage = told.get(OutsideCells.keyOf(row));
            Microcopy toldWords = outage == null ? null
                : SiteOutages.toldWords(outage, fact.address(), server, fact.name(), false);
            if (toldWords != null) {
                said.add(new RecordReadLines.Line("outside_outage", access.text(askersTold.apply(toldWords))));
            }
            if (cell.recent() != null && cell.recent().reading() != null) {
                said.add(new RecordReadLines.Line("outside_recent", cell.recent().reading()));
            }
            said(said, "outside_30_days", cell.share(), access);
            said.add(new RecordReadLines.Line("outside_asked_by", access.text(fact.askers().isEmpty()
                ? HohenheimMicrocopy.OUTSIDE_CHECK.of("outside_read_asked_by_none")
                : SiteOutages.askersOf(fact.askers()))));
            said.add(new RecordReadLines.Line("outside_past_outages", access.text(HohenheimMicrocopy.OUTSIDE_CHECK
                .of("outside_read_past").withArg("count", fact.past()).withArg("code", fact.of()))));
            lines.put(fact.key(), said);
        }
        return lines;
    }

    /** Adds a cell's words under {@code name}, nothing for an empty cell. */
    private static void said(@NonNull List<RecordReadLines.Line> said, @NonNull String name,
                             @Nullable OutsideCell cell, @NonNull AccessContext access) {
        if (cell != null && cell.words() != null) {
            said.add(new RecordReadLines.Line(name, access.text(cell.words())));
        }
    }

    /** @return each past outage of a page in the Uptime tab's words: what happened and for how long */
    private static @NonNull Map<String, List<RecordReadLines.Line>> outages(@NonNull Collection<String> keys,
                                                                           @NonNull AccessContext access) {
        List<Integer> ids = new ArrayList<>();
        for (String key : keys) {
            ids.add(Integer.valueOf(key));
        }
        Map<String, List<RecordReadLines.Line>> lines = new LinkedHashMap<>();
        if (ids.isEmpty()) {
            return lines;
        }
        List<Row> rows = Models.get(SiteOutageModel.class).find().noCache().where(SiteOutageModel.ID.in(ids)).all();
        List<Integer> siteIds = new ArrayList<>();
        for (Row outage : rows) {
            if (outage.get(SiteOutageModel.SITE_ID) != null) {
                siteIds.add(outage.get(SiteOutageModel.SITE_ID));
            }
        }
        Map<Integer, Row> sites = new HashMap<>();
        for (Row site : siteIds.isEmpty() ? List.<Row>of()
                : Models.get(SiteModel.class).find().where(SiteModel.ID.in(siteIds)).all()) {
            sites.put(site.get(SiteModel.ID), site);
        }
        String server = LinkedServers.ownName();
        for (Row outage : rows) {
            Instant from = outage.get(SiteOutageModel.DOWN_SINCE);
            Instant until = outage.get(SiteOutageModel.ENDED_AT);
            Row site = outage.get(SiteOutageModel.SITE_ID) == null ? null
                : sites.get(outage.get(SiteOutageModel.SITE_ID));
            String app = site == null ? Objects.requireNonNullElse(outage.get(SiteOutageModel.ADDRESS), "")
                : AppDirectory.nameOf(site);
            List<RecordReadLines.Line> said = new ArrayList<>();
            said.add(new RecordReadLines.Line("what_happened", access.text(AddressUptimePage.what(outage, app,
                server))));
            if (from != null && until != null) {
                said.add(new RecordReadLines.Line("lasted", access.text(HohenheimMicrocopy.OUTSIDE_CHECK
                    .of("outage_lasted").withArg("duration", Duration.between(from, until)))));
            }
            lines.put(String.valueOf(outage.get(SiteOutageModel.ID)), said);
        }
        return lines;
    }

    /** @return an address as its outages name it: its name and the path after it */
    private static @NonNull String addressOf(@NonNull Row domain) {
        return domain.get(SiteDomainModel.HOSTNAME) + Objects.requireNonNullElse(domain.get(SiteDomainModel.PATH), "");
    }
}
