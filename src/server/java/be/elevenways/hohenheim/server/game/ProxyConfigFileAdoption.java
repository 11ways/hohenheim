package be.elevenways.hohenheim.server.game;

import be.elevenways.zenit.server.orm.seed.SeedContext;
import be.elevenways.zenit.server.orm.seed.Seeder;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Boot wiring for the one-time hand-over of every proxy config file an earlier version generated wholly to its
 * operator ({@link GameDomains#adoptGeneratedProxyFiles}), so an install's proxy file is editable before any mapping
 * changes.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ProxyConfigFileAdoption implements Seeder {

    public ProxyConfigFileAdoption() {
    }

    @Override
    public void seed(@NonNull SeedContext ctx) {
        ctx.once("hohenheim.game-domains.operator-proxy-files", GameDomains::adoptGeneratedProxyFiles);
    }
}
