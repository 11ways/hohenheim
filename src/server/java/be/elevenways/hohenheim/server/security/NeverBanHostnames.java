package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.zenit.common.Zenit;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Hostname support for the {@code security.never_ban} allowlist: entries that
 * are neither a literal IP nor a CIDR are hostnames, kept resolved as
 * {@link ResolvedHostnames} does.
 */
public final class NeverBanHostnames extends ResolvedHostnames {

    public static final NeverBanHostnames INSTANCE = new NeverBanHostnames();

    private NeverBanHostnames() {
    }

    @Override
    @NonNull Set<String> hostnames() {
        return extractHostnames(Zenit.SETTINGS_VALUES.getValue(HohenheimSettings.Security.NEVER_BAN));
    }

    @Override
    @NonNull String kind() {
        return "never_ban";
    }

    /** Whoever is named here is somebody at home or in an office, whose whole /64 is theirs. */
    @Override
    @Nullable String keyOf(@NonNull String address) {
        return IpLiterals.subnetKey(address);
    }

    /** @return every name on the list that stood at an address, or at an IPv6 /64, when last resolved; null for none */
    @Nullable String nameAt(@NonNull String ip) {
        String subnet = IpLiterals.subnetKey(ip);
        String key = subnet == null ? ip : subnet;
        List<String> names = this.hostnames().stream().filter(name -> {
            Set<String> keys = this.resolvedOf(name);
            return keys != null && keys.contains(key);
        }).toList();
        return names.isEmpty() ? null : String.join(", ", names);
    }

    /** The hostname entries of a never_ban value: not blank, no slash, not a literal IP. */
    static @NonNull Set<String> extractHostnames(@Nullable List<String> list) {
        Set<String> hostnames = new LinkedHashSet<>();
        if (list == null || list.isEmpty()) {
            return hostnames;
        }
        for (String raw : list) {
            String entry = raw.trim();
            if (entry.isEmpty() || entry.indexOf('/') >= 0 || IpLiterals.isLiteral(entry)) {
                continue;
            }
            hostnames.add(entry);
        }
        return hostnames;
    }
}
