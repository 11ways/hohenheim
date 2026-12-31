package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.instance.ComputerConnecting;
import be.elevenways.hohenheim.instance.InstanceOperations;
import be.elevenways.hohenheim.model.BackupConnectLinkModel;
import be.elevenways.hohenheim.model.BackupConnectionModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.backup.computers.ComputerConnectLinks;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.server.instance.InstanceOperationHandlers;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.server.page.RecordTabPart;
import be.elevenways.zenit.common.live.Live;
import be.elevenways.zenit.common.live.LiveFeed;
import be.elevenways.zenit.common.live.LiveRead;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.live.LiveReads;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * How far a computer is that is being connected, as one live part of its place's page: the page follows what happens on
 * that computer by itself.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ComputerConnectPart {

    private static final RecordTabPart TAB_PART = new RecordTabPart(HohenheimSlugs.INSTANCES, RecordOverview.SLUG);

    static final LiveRead<String, ComputerConnecting> PART =
        LiveRead.of(HohenheimIds.id("computer_connecting"), String.class, ComputerConnecting.class).heard(part ->
            TAB_PART.heard(part, at -> {
                Integer place = RawValues.parsedInt(at.key());
                return place == null ? List.of() : List.of(LiveFeed.keyed(AccessContext::actsAsPerson, place,
                    BackupConnectLinkModel.MODEL_ID, BackupConnectionModel.MODEL_ID));
            }));

    private ComputerConnectPart() {
    }

    /** Serves the part; called once by HohenheimHandlers. */
    public static void registerPart() {
        LiveReads.serve(PART, TAB_PART::page, (access, part) -> {
            if (!(TAB_PART.open(access, part).record() instanceof Row place)) {
                throw new DomainRefusal(ZenitRefusalReason.NOT_FOUND, "No such place");
            }
            return read(access, place);
        });
    }

    static @NonNull Live<ComputerConnecting> at(@NonNull AccessContext access, @NonNull String panelSlug,
                                                @NonNull Row place) {
        return LiveReads.at(PART, TAB_PART.parameter(panelSlug, (Integer) place.get(InstanceModel.ID), 1),
            () -> read(access, place));
    }

    private static @NonNull ComputerConnecting read(@NonNull AccessContext access, @NonNull Row place) {
        return ComputerConnectLinks.stateOf(place.get(InstanceModel.ID),
            InstanceOperationHandlers.offered(InstanceOperations.CONNECT_COMPUTER, access, place));
    }
}
