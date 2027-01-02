package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.BackupTargetModel;
import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.model.NotificationChannelModel;
import be.elevenways.hohenheim.server.cms.BackupTargetParts;
import be.elevenways.hohenheim.server.cms.BanParts;
import be.elevenways.hohenheim.server.cms.NotificationChannelParts;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.auth.model.UserPrincipal;
import be.elevenways.zenit.cms.test.support.PanelSurfaces;
import be.elevenways.zenit.cms.test.support.PlacedOperationMoves;
import be.elevenways.zenit.cms.test.support.SurfaceBaselines;
import be.elevenways.zenit.cms.test.support.SurfaceCase;
import be.elevenways.zenit.cms.test.support.SurfaceFact;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.security.AccessContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static be.elevenways.hohenheim.HohenheimSlugs.ADMIN;

/**
 * The notification channel, backup target and ban entries of the Hohenheim legacy-admin remainder, stored before they
 * move onto shared parts and compared exactly after it.
 *
 * AIDEV-NOTE: the stored set ({@code /panel-surfaces/system.txt}) is the behaviour captured on the legacy
 * NotificationChannelResource, BackupTargetResource and BanResource, now their *Parts. A failing comparison is a
 * changed surface, never a file to refresh; an accepted difference is declared with the landing that made it
 * ({@link #declareDifferences}).
 *
 * @author Jelle De Loecker
 * @since  0.9.0
 */
class SystemSurfacesBrowserTest extends HohenheimTestBase {

    private static final String PREFIX = "system-surfaces-";
    private static final String CHANNELS = "notifications";
    private static final String TARGETS = "backup-targets";
    private static final String BANS = "bans";

    private static String channelId;
    private static String targetId;
    private static String activeBanId;
    private static String liftedBanId;
    private static AccessContext operator;
    private static AccessContext tenant;

    @BeforeAll
    static void seed() throws Exception {
        freshSeededDatabase();
        UUID tenantId = ApiSupport.user(PREFIX + "tenant@hohenheim.local", "System Surfaces Tenant");
        channelId = String.valueOf(channel(PREFIX + "channel"));
        targetId = String.valueOf(target(PREFIX + "target"));
        activeBanId = String.valueOf(ban("203.0.113.231", true));
        liftedBanId = String.valueOf(ban("203.0.113.232", false));
        operator = TenantConduits.operator();
        tenant = AccessContext.of(TenantConduits.stubFor(new UserPrincipal(tenantId, "System Surfaces Tenant")));
    }

    /** The fixture rows leave with the class. */
    @AfterAll
    static void cleanUp() {
        HardDeletes.byId(Models.get(NotificationChannelModel.class), Integer.parseInt(channelId));
        HardDeletes.byId(Models.get(BackupTargetModel.class), Integer.parseInt(targetId));
        HardDeletes.byId(Models.get(BanModel.class), Integer.parseInt(activeBanId));
        HardDeletes.byId(Models.get(BanModel.class), Integer.parseInt(liftedBanId));
    }

    @Test
    void theSystemEntriesOfferWhatTheyOfferedBeforeTheMove() {
        // The channel test, the target test and the ban lift moved from their legacy record action routes onto the
        // placed operations of the same ids; every other fact compares exactly.
        SurfaceBaselines stored = SurfaceBaselines.load(SystemSurfacesBrowserTest.class, "/panel-surfaces/system.txt")
            .placedOperations(PlacedOperationMoves.of(NotificationChannelParts.TEST.id(), BackupTargetParts.TEST.id(),
                BanParts.LIFT.id()));
        declareDifferences(stored);

        // 1. Each entry for the operator, record-less and on its records; a tenant is refused the panel.
        for (String entry : List.of(CHANNELS, TARGETS, BANS)) {
            stored.check(capture(SurfaceCase.of(ADMIN, entry, "operator", operator)));
            stored.check(capture(SurfaceCase.of(ADMIN, entry, "tenant", tenant)
                .refusedFor(ZenitRefusalReason.FORBIDDEN)));
        }
        stored.check(capture(SurfaceCase.of(ADMIN, CHANNELS, "operator", operator).onRecord(channelId, "channel")));
        stored.check(capture(SurfaceCase.of(ADMIN, TARGETS, "operator", operator).onRecord(targetId, "target")));
        stored.check(capture(SurfaceCase.of(ADMIN, BANS, "operator", operator).onRecord(activeBanId, "active")));
        stored.check(capture(SurfaceCase.of(ADMIN, BANS, "operator", operator).onRecord(liftedBanId, "lifted")));

        // 2. Every stored case matched exactly.
        stored.finish();
    }

    /** The differences later landings made to the stored entries, each declared with the landing that made it. */
    private static void declareDifferences(SurfaceBaselines stored) {
        // Borg health events: a channel may subscribe to an overdue or on-time backup and a damaged or sound
        // repository; and to a network's way out through which nothing leaves (WayOutWatch).
        // A record's case holds the entry's create form beside the record's own.
        for (String[] events : new String[][] {{ADMIN + "." + CHANNELS + ".operator", "CREATE events"},
                {ADMIN + "." + CHANNELS + ".operator.channel", "CREATE events"},
                {ADMIN + "." + CHANNELS + ".operator.channel", "EDIT events"}}) {
            for (String event : List.of("backup_overdue", "backup_on_time", "write_once_differs",
                    "repository_damaged", "repository_sound", "computer_silent", "computer_back",
                    "computer_place_full", "computer_backups_removed", "way_out_silent",
                    "ssh_sign_in_new", "ssh_recording_silent", "linked_server_recording_silent",
                    "ssh_check_alarm", "ssh_trap_ours", "linked_server_ssh_check_alarm")) {
                stored.addedOption(events[0], events[1], event);
            }
        }
        // The storages list redesign: the kind words and the failure line left the name, which now carries its
        // detail line, the last backup has its own column and Where its copy chip; the columns after them keep
        // their place.
        String targets = ADMIN + "." + TARGETS + ".operator";
        for (String list : List.of(targets, targets + ".target")) {
            stored.changedColumns(list, List.of("name", "failure", "kind_words", "where", "where_detail", "added_by",
                    "added_by_detail", "used_by"), List.of(column("name", 0, true, "name_detail"),
                    column("name_detail", 1, false, ""), SurfaceFact.parse("column where at=2 shown=true hidden=false"
                        + " sortable=false filterable=false copyable=true subtext=where_detail relation=false"),
                    column("where_detail", 3, false, ""), column("added_by", 4, true, "added_by_detail"),
                    column("added_by_detail", 5, false, ""), column("used_by", 6, true, ""),
                    column("last_backup", 7, true, "")),
                "the storages list shows the name with its detail line and the last backup, no kind words or failure");
        }
        // How long a ban was made for stands under its address, and its reason in a column of its own.
        String bans = ADMIN + "." + BANS + ".operator";
        for (String list : List.of(bans, bans + ".active", bans + ".lifted")) {
            stored.changedColumns(list, List.of("ip", "reason"), List.of(SurfaceFact.parse("column ip at=0 shown=true"
                    + " hidden=false sortable=false filterable=true copyable=true subtext=length relation=false"),
                    column("reason", 1, true, ""), column("length", 2, false, "")),
                "the ban list says how long and, without cutting it, why");
        }
        // Borg became a storage kind: the kind is chosen on cards, in the order local, S3, SFTP, Borg, and the Borg
        // settings form joins the others.
        String local = "zenit:storage_local_folder";
        for (String[] form : new String[][] {{targets, "CREATE", ""}, {targets + ".target", "CREATE", ""},
                {targets + ".target", "EDIT", ",hohenheim:filesystem"}}) {
            String view = form[1];
            stored.changedControl(form[0], kindControl(view, local + ",zenit:storage_sftp,zenit:storage_s3" + form[2],
                    "SEGMENTS"), kindControl(view, local + ",zenit:storage_s3,zenit:storage_sftp,hohenheim:borg"
                    + form[2], "CARDS"))
                .changedControl(form[0], settingsControl(view, local + "%252Czenit:storage_sftp%252Czenit:storage_s3"),
                    settingsControl(view, local + "%252Czenit:storage_s3%252Czenit:storage_sftp%252Chohenheim:borg"));
            String borg = view + "%20settings[hohenheim:borg]/settings.";
            List<String> borgControls = List.of(
                "address kind=zenitforms:control/string input=text required=true readonly=false",
                "host_key kind=zenitforms:form/carried input= required=false readonly=false",
                "own_public_key kind=zenitforms:form/computed input=text required=false readonly=true",
                "private_key kind=zenitforms:control/text input=secret required=false readonly=false",
                "append_only kind=zenitforms:control/boolean input=toggle required=false readonly=false",
                "passphrase kind=zenitforms:control/string input=secret required=false readonly=false",
                "repository_key kind=zenitforms:control/text input=secret required=false readonly=false",
                "keep_daily kind=zenitforms:control/number input=number required=false readonly=false",
                "keep_weekly kind=zenitforms:control/number input=number required=false readonly=false",
                "keep_monthly kind=zenitforms:control/number input=number required=false readonly=false");
            for (int at = 0; at < borgControls.size(); at++) {
                String control = borgControls.get(at);
                int space = control.indexOf(' ');
                stored.addedControl(form[0], SurfaceFact.parse("control " + borg + control.substring(0, space)
                    + " at=" + at + control.substring(space) + " options= binding="));
            }
        }
    }

    private static SurfaceFact column(String name, int at, boolean shown, String subtext) {
        return SurfaceFact.parse("column " + name + " at=" + at + " shown=" + shown + " hidden=" + !shown
            + " sortable=false filterable=false copyable=false subtext=" + subtext + " relation=false");
    }

    private static SurfaceFact kindControl(String view, String options, String presentation) {
        return SurfaceFact.parse("control " + view + "%20kind at=1 kind=zenitforms:form/select input=select"
            + " required=false readonly=false options=" + options + " binding=searchable:false,clearable:true,"
            + "presentation:" + presentation);
    }

    private static SurfaceFact settingsControl(String view, String variants) {
        return SurfaceFact.parse("control " + view + "%20settings at=2 kind=zenitforms:form/schema-nested input=text"
            + " required=false readonly=false options= binding=schema:kind,sibling:kind,variants:" + variants);
    }

    /** A capture with every generated fixture id declared at the bindings a destination carries it. */
    private static PanelSurfaces capture(SurfaceCase fixture) {
        return PanelSurfaces.capture(fixture
            .key(CHANNELS, "channel", channelId).key(TARGETS, "target", targetId)
            .key(BANS, "active_ban", activeBanId).key(BANS, "lifted_ban", liftedBanId));
    }

    private static int channel(String name) {
        Model channels = Models.get(NotificationChannelModel.class);
        Row row = channels.createEmptyRow();
        row.set(NotificationChannelModel.NAME, name);
        row.set(NotificationChannelModel.KIND, NotificationChannelModel.KIND_WEBHOOK);
        row.set(NotificationChannelModel.FORMAT, NotificationChannelModel.FORMAT_GENERIC);
        row.set(NotificationChannelModel.URL, "https://example.com/" + name);
        row.set(NotificationChannelModel.EVENTS, List.of("cert_expiring"));
        channels.save(row);
        return row.get(NotificationChannelModel.ID);
    }

    private static int target(String name) {
        Model targets = Models.get(BackupTargetModel.class);
        Row row = targets.createEmptyRow();
        row.set(BackupTargetModel.NAME, name);
        row.set(BackupTargetModel.KIND, "hohenheim:filesystem");
        row.set(BackupTargetModel.SETTINGS, Map.of("path", "/tmp/" + name));
        targets.save(row);
        return row.get(BackupTargetModel.ID);
    }

    /** A ban row as the audit trail stores it; no firewall is programmed for a surface capture. */
    private static int ban(String ip, boolean active) {
        Model bans = Models.get(BanModel.class);
        Row row = bans.createEmptyRow();
        row.set(BanModel.IP, ip);
        row.set(BanModel.REASON, PREFIX + "reason");
        row.set(BanModel.SOURCE, BanModel.SOURCE_MANUAL);
        row.set(BanModel.ACTIVE, active);
        row.set(BanModel.CREATED_AT, Now.instant());
        if (!active) {
            row.set(BanModel.LIFTED_AT, Now.instant());
            row.set(BanModel.LIFTED_BY, "operator");
        }
        bans.save(row);
        return row.get(BanModel.ID);
    }
}
