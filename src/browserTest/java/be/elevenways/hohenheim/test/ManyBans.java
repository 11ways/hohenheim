package be.elevenways.hohenheim.test;

import be.elevenways.hohenheim.model.BanModel;
import be.elevenways.hohenheim.security.BanScope;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.datasource.sql.SqlDatasource;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.time.Duration;

/**
 * Fifty thousand web bans in force, as a server gathers that bans for months: 100.64.0.0 up to {@link #LAST}, gone again
 * on close.
 *
 * AIDEV-NOTE: the first is saved as any ban and the rest are copied from it in one statement: a save each would take
 * the test minutes. No {@code BanService} hears of them, so a memory of the bans is read anew by whoever needs it.
 */
public final class ManyBans implements AutoCloseable {

    public static final int COUNT = 50_000;

    /** The address of the last one. */
    public static final String LAST = "100.64.195.79";

    private static final String REASON = "One of fifty thousand";

    private final SqlDatasource source;

    private ManyBans(@NonNull SqlDatasource source) {
        this.source = source;
    }

    public static @NonNull ManyBans inForce() {
        BanModel bans = Models.get(BanModel.class);
        Row first = bans.createEmptyRow();
        first.set(BanModel.IP, "100.64.0.0");
        first.set(BanModel.REASON, REASON);
        first.set(BanModel.SOURCE, BanModel.SOURCE_AUTO);
        first.set(BanModel.EVENT_TYPE, "proxy.probe");
        first.set(BanModel.SCOPE, BanScope.WEB.token());
        first.set(BanModel.ACTIVE, true);
        first.set(BanModel.EXPIRES_AT, Now.instant().plus(Duration.ofDays(365)));
        bans.save(first);
        ManyBans many = new ManyBans((SqlDatasource) bans.getResolvedDatasource());
        String copied = "reason, source, event_type, scope, active, expires_at, created_at, updated_at";
        many.source.rawUpdate("WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < " + (COUNT - 1)
            + ") INSERT INTO bans (ip, " + copied + ") SELECT '100.' || (64 + i / 65536) || '.' || (i / 256 % 256)"
            + " || '.' || (i % 256), " + copied + " FROM n CROSS JOIN bans WHERE bans.id = " + first.get(BanModel.ID));
        return many;
    }

    @Override
    public void close() {
        this.source.rawUpdate("DELETE FROM bans WHERE reason = '" + REASON + "'");
    }
}
