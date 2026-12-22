package be.elevenways.hohenheim.server;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.server.security.ReputationScore;
import be.elevenways.hohenheim.site.UnknownHostAnswer;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.zenit.delivery.DeliverySettings;
import be.elevenways.zenit.server.orm.DatasourceFactory;
import be.elevenways.zenit.server.setting.RetiredConfiguration;
import be.elevenways.zenit.server.setting.RetiredName;
import be.elevenways.zenit.server.setting.ServerSettings;

import java.util.List;
import java.util.Set;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * The configuration names Hohenheim stopped reading, refused at every boot.
 *
 * AIDEV-NOTE: Hohenheim loaded zenit-comms' private context from settings/comms.dry and COMMS__* because nothing
 * else did. zenit-notifications reads the framework's context now, so its keys live under notifications.* in
 * settings/local.dry (or ZENIT__NOTIFICATIONS__*), and a transport chain left in the old file would silently stop
 * being read. A comms.* key already in local.dry moves through DeliveryRetiredNames. Hohenheim's own
 * settings/hohenheim.dry and HOHENHEIM__* fed a private context the same way until hohenheim.* joined that chain.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
@BlastAutoLoad
public final class HohenheimRetiredNames {

    /**
     * A ban category list that was the old default, spam and sign-ins, becomes the present default; any other stays.
     *
     * AIDEV-NOTE: this is why the setting changed its name. Under one name a stored "spam,auth" could be the old
     * default or a person's later choice to leave probes out; the move runs once, so the choice stays.
     */
    private static final RetiredName.ValueTransform FORMER_BAN_CATEGORIES = new RetiredName.ValueTransform() {
        @Override
        public @NonNull String describe() {
            return "the old default (spam,auth) becomes the present one, any other list stays as it is";
        }

        @Override
        public RetiredName.@NonNull Converted convert(@NonNull Object old, RetiredName.@NonNull MoveContext context) {
            boolean former = ReputationScore.parseCategories(String.valueOf(old)).equals(Set.of("spam", "auth"));
            return new RetiredName.Converted.Value(former
                ? HohenheimSettings.Security.REPUTATION_BAN_CATEGORIES.getDefaultValue() : old);
        }
    };

    /**
     * The old notifications settings file and environment prefix this host loaded by hand, and Hohenheim's own: each
     * file is adopted into settings/local.dry under its group (notifications.*, hohenheim.*), each prefix refused
     * naming its ZENIT__ spelling. The fallback address became the forward answer's target, and its presence meant
     * that answer, which its move writes where the file chose none. The database file became zenit's database.url,
     * its relative path resolved against the settings root (an old hohenheim.dry carried "hohenheim.db").
     *
     * AIDEV-NOTE: HohenheimSettings.Database.PATH stays declared only as the in-process fallback
     * (HohenheimDatabase.fallbackUrl, set by the test lanes); no settings source carries it past boot, which moves it
     * out of local.dry and refuses it anywhere else.
     */
    public static final List<RetiredName> RETIRED = RetiredConfiguration.declare(
        RetiredName.adoptedFile("settings/comms.dry", DeliverySettings.ROOT),
        RetiredName.variablePrefix("COMMS", DeliverySettings.ROOT),
        RetiredName.adoptedFile("settings/hohenheim.dry", HohenheimSettings.HOHENHEIM),
        RetiredName.variablePrefix("HOHENHEIM", HohenheimSettings.HOHENHEIM),
        RetiredName.movedSetting("hohenheim.proxy.fallback_address", HohenheimSettings.Proxy.UNKNOWN_HOSTS_FORWARD)
            .implying(HohenheimSettings.Proxy.UNKNOWN_HOSTS, UnknownHostAnswer.FORWARD.storageKey()),
        RetiredName.movedSetting("hohenheim.database.path", ServerSettings.Database.URL)
            .converting(DatasourceFactory.SQLITE_FILE_URL),
        RetiredName.movedSetting("hohenheim.security.reputation_ban_categories",
                HohenheimSettings.Security.REPUTATION_BAN_CATEGORIES).converting(FORMER_BAN_CATEGORIES),
        RetiredName.setting("hohenheim.sftp.max_file_mb", "nothing: SFTP moves a file of any size, its spool "
            + "keeping the host's disk reserve free"));

    private HohenheimRetiredNames() {
    }
}
