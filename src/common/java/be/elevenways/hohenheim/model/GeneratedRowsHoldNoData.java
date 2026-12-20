package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.orm.datasource.Row;
import org.checkerframework.checker.nullness.qual.NonNull;

/**
 * Declared by an owning model whose generated instance rows hold none of its data, for every owner or for those
 * {@link #rowsHoldNoDataOf} names, so a trashed one is a leftover the Trash may delete for good while the owner lives;
 * an owning model that does not declare it holds data in them.
 *
 * AIDEV-NOTE: a stack service's data is in Docker named volumes scoped to its stack, which outlive every container
 * and only the stack's own delete removes (StackInstances.removeOwnedVolumes); an instance's purge leaves a kind's
 * kept named volumes alone (InstanceService.removeNamedVolumes) for exactly that reason.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface GeneratedRowsHoldNoData {

    /** @return whether this live owner's generated rows hold none of its data; true for every owner by default */
    default boolean rowsHoldNoDataOf(@NonNull Row owner) {
        return true;
    }
}
