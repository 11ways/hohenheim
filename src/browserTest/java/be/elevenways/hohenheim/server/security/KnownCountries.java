package be.elevenways.hohenheim.server.security;

import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.protoblast.common.net.IpRangeSet;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.spamservice.client.CountryNetworks;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Puts countries' networks in place as a server that read them before finds them: kept in its data folder.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class KnownCountries {

    private KnownCountries() {
    }

    /** @param networks each country's networks, first to last address */
    public static void holding(Map<String, List<String>> networks) throws IOException {
        Path kept = DataDirectory.resolve("countries").resolve("every-country.txt");
        Files.createDirectories(kept.getParent());
        Files.writeString(kept, new CountryNetworks(Now.instant(), networks.entrySet().stream().collect(Collectors
            .toMap(Map.Entry::getKey, each -> IpRangeSet.ofTexts(each.getValue())))).text());
        VisitorCountries.INSTANCE.forget();
        VisitorCountries.INSTANCE.readKept();
    }

    /** No country is known and none is kept, as on a server that never read them. */
    public static void nothing() throws IOException {
        Files.deleteIfExists(DataDirectory.resolve("countries").resolve("every-country.txt"));
        forget();
    }

    public static void forget() {
        VisitorCountries.INSTANCE.forget();
    }
}
