package be.elevenways.hohenheim.instance;

import be.elevenways.hawkeye.common.annotation.HawkeyeClass;
import be.elevenways.protoblast.common.i18n.Microcopy;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * The page of a place one computer backs up into: how full it is, what is safe about it, what arrived, and its key.
 *
 * @param usedPercent of its size limit, null while nothing was measured
 * @param used        what it holds of its limit, in words
 * @param safe        how safe the backups are, a sentence each
 * @param arrived     the connections that brought something or were turned away, newest first
 * @param address     what Borg on the computer is given
 * @param hostKey     the fingerprint of Hohenheim's own SSH key, null while it has none
 * @param key         the fingerprint of the computer's key, null while no key opens the place
 * @param keyNote     what the key opens, or that none does
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
@HawkeyeClass
public record ComputerBackupsView(@Nullable Integer usedPercent, @NonNull Microcopy used,
                                  @NonNull List<Microcopy> safe, @NonNull List<ComputerBackupLine> arrived,
                                  @NonNull String address, @Nullable String hostKey, @Nullable String key,
                                  @NonNull Microcopy keyNote) {
}
