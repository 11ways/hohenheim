package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimParams;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.host.DriveUseView;
import be.elevenways.hohenheim.model.HostDriveModel;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.server.host.DrivesOutOfUse;
import be.elevenways.hohenheim.server.host.PrivilegedHelper;
import be.elevenways.hohenheim.server.host.PrivilegedHelperCheck;
import be.elevenways.hohenheim.server.host.ServerMachines;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolver;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.cms.common.page.CmsRoutes;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Taking a drive out of use and putting it back from its row on its server's page (board FO187 screens 7 and 8):
 * what the opened row offers, and the press, which is server_set's {@code drives} over that one drive
 * ({@link DrivesOutOfUse}) through the page's one placement of the server's change
 * ({@link ServedFolderScreens#SERVE_SWITCH}).
 *
 * AIDEV-NOTE: the operation judges every press again; the refusal drawn here is its own words, so a drive that cannot
 * be taken out of use says why where the button would stand.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class DriveUseParts {

    /** The drives' own place on the page: their section's id (widget-host-drives.hwk). */
    private static final String AT_PART = "#hh-drives";

    private DriveUseParts() {
    }

    /** @return server_set's input of a press of a drive's button, null for a request naming no drive */
    static OperationInput.@Nullable Values pressed(@NonNull Conduit conduit) {
        String drive = conduit.getParameter(HohenheimParams.DRIVE);
        if (drive == null) {
            return null;
        }
        return new OperationInput.Values(Map.of(DrivesOutOfUse.DRIVES,
            drive + "=" + Objects.toString(conduit.getParameter(HohenheimParams.DRIVE_USE), "")));
    }

    /** @return why the server's helper cannot stop a drive, null where it can; read once for all its drives */
    static @Nullable Microcopy helperRefusal(@NonNull Row server) {
        Row through = ServerMachines.shellRecord(ServerMachines.recordsOf(server));
        return PrivilegedHelperCheck.verbRefusal(through != null ? through : server, PrivilegedHelper.Verb.DRIVE_STOP);
    }

    /**
     * @param name   what the page calls the drive (argon, SAS 2, System drive)
     * @param bay    its bay in words
     * @param size   its size in words, empty where not known
     * @param helper {@link #helperRefusal} of its server
     * @return what the drive's opened row offers whoever manages its server: take it out of use, put it back, or why
     *         it cannot be taken out of use; no query
     */
    static @NonNull DriveUseView of(@NonNull Row server, @NonNull Row drive, @NonNull String name, @NonNull String bay,
                                    @NonNull String size, @Nullable Microcopy helper, @NonNull String panelSlug,
                                    @NonNull LocaleChain locales, @Nullable MessageResolver resolver) {
        String serial = Objects.toString(drive.get(HostDriveModel.SERIAL), "");
        String back = CmsRoutes.subpage(panelSlug, HohenheimSlugs.HOSTS, (Integer) server.get(HostModel.ID),
            RecordOverview.SLUG).toUrl() + AT_PART;
        String form = "hh-drive-" + serial;
        String cancel = words("cooling_cancel").resolve(locales, resolver);
        if (drive.get(HostDriveModel.OUT_OF_USE_SINCE) != null) {
            return new DriveUseView(words("drive_use_back").resolve(locales, resolver), press(server, panelSlug, back,
                serial, DrivesOutOfUse.IN_USE), form, null, "", List.of(), "", cancel, null);
        }
        Microcopy refused = DrivesOutOfUse.refusal(server, drive);
        if (refused == null) {
            refused = helper;
        }
        if (refused != null) {
            return new DriveUseView(null, "", form, null, "", List.of(), "", cancel,
                refused.resolve(locales, resolver));
        }
        String title = words("drive_use_title").withArg("drive", name).resolve(locales, resolver);
        return new DriveUseView(words("drive_use_take").resolve(locales, resolver), press(server, panelSlug, back,
            serial, DrivesOutOfUse.OUT_OF_USE), form, title, words(size.isEmpty() ? "drive_use_about_unsized"
                : "drive_use_about").withArg("bay", bay).withArg("size", size).withArg("serial", serial)
                .resolve(locales, resolver),
            List.of(words("drive_use_never_read").resolve(locales, resolver),
                words("drive_use_kept").resolve(locales, resolver),
                words("drive_use_nothing_erased").resolve(locales, resolver)),
            title, cancel, null);
    }

    /** @return where a press of the drive's button posts server_set's drives over it alone */
    private static @NonNull String press(@NonNull Row server, @NonNull String panelSlug, @NonNull String back,
                                         @NonNull String serial, @NonNull String use) {
        return CoolingParts.press(server, panelSlug, back).with(HohenheimParams.DRIVE, serial)
            .with(HohenheimParams.DRIVE_USE, use).toUrl();
    }

    private static @NonNull Microcopy words(@NonNull String key) {
        return HohenheimMicrocopy.SERVER_OVERVIEW.of(key);
    }
}
