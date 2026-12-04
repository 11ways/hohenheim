package be.elevenways.hohenheim.server.host;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.List;

/**
 * Something configured on a server that runs programs there ({@link ServerProgram}), registered in
 * {@link ProgramUses}: building from a Git repository, reaching servers over SSH, app folders on a storage area.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface ProgramUse {

    /** @return the id it is registered under, and the one a server's stored check names it by */
    @NonNull Identifier id();

    /** @return what it is, in the reader's words: "building from a Git repository" */
    @NonNull Microcopy label();

    /** @return what is refused while one of its programs is missing: "builds from a Git repository are refused" */
    @NonNull Microcopy refused();

    /** @return every program it may run */
    @NonNull List<ServerProgram> programs();

    /**
     * @return the programs what is configured on {@code server} needs now, judged from stored rows; none when
     *         nothing there uses it (yet)
     */
    @NonNull List<ServerProgram> neededOn(@NonNull Row server);
}
