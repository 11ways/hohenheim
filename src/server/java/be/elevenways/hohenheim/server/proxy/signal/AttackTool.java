package be.elevenways.hohenheim.server.proxy.signal;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.spamservice.client.SiteProbes;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import java.util.regex.Pattern;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A program made to look for weak spots that says its own name.
 *
 * AIDEV-NOTE: survey companies that say who they are (Censys, Palo Alto and the like) are left out on purpose, and so is
 * every general program (curl, Python): only what is made for this is named.
 *
 * @author Jelle De Loecker
 * @since  0.14.0
 */
public final class AttackTool implements RequestSignal {

    private static final Outcome ATTACKED = new Outcome(SiteProbes.ATTACK);

    private static final Pattern TOOLS = Pattern.compile("zgrab|masscan|nuclei|sqlmap|nikto|nmap|gobuster|dirbuster"
        + "|dirsearch|feroxbuster|ffuf|wpscan|acunetix|nessus|openvas|mozi\\.[am]|zmeu|morfeus|keydrop|secretscan"
        + "|^hello,? ?world", Pattern.CASE_INSENSITIVE);

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("attack_tool");
    }

    @Override
    public boolean watches(@NonNull Asked asked) {
        return TOOLS.matcher(asked.userAgent()).find();
    }

    @Override
    public @NonNull Outcome judge(@NonNull Asked asked, @NonNull Answer answer) {
        return ATTACKED;
    }
}
