package be.elevenways.hohenheim.server.database;

import be.elevenways.hohenheim.model.DatabaseModel;
import be.elevenways.protoblast.common.annotation.BlastAutoLoad;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * The server's half of {@link DatabaseModel#SHOWN_NAMES}: {@link TenantDatabases#shownNames}, installed at class-load.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
@BlastAutoLoad
public final class DatabaseShownNames implements DatabaseModel.ShownNames {

    public static final boolean LOADED = install();

    private DatabaseShownNames() {
    }

    private static boolean install() {
        DatabaseModel.SHOWN_NAMES.install(new DatabaseShownNames());
        return true;
    }

    @Override
    public @NonNull List<@Nullable String> of(@NonNull List<Row> databases) {
        return TenantDatabases.shownNames(databases);
    }
}
