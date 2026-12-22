package be.elevenways.hohenheim.server.notification;

import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.data.RecordSource;
import be.elevenways.zenit.common.orm.RecordRef;
import be.elevenways.zenit.common.orm.watch.WatchInterest;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.PrincipalRef;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Who may read the record an inbox item is about, for the kinds an assistant lists: whoever its own list source lets
 * read it.
 *
 * AIDEV-NOTE: the inbox shows and changes an item about a record only where core's {@link WatchInterest} says its
 * reader may read that record, and refuses every kind nobody answers for, so {@code notification_mark_read} told an
 * administrator the app he named was none he may read (2026-12-22). This answers reading alone: nothing contains these
 * records, nobody is told of them by interest, and nobody may watch one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class InboxRecordReaders implements WatchInterest.Provider {

    private final @NonNull RecordSource<?> source;

    private InboxRecordReaders(@NonNull RecordSource<?> source) {
        this.source = source;
    }

    /** Lets the readers of {@code source} read the model's records in their inbox, unless its own module answers. */
    public static void declare(@NonNull Identifier model, @NonNull RecordSource<?> source) {
        if (WatchInterest.INSTANCE.providerFor(model) == null) {
            WatchInterest.INSTANCE.register(model, new InboxRecordReaders(source));
        }
    }

    @Override
    public @NonNull Set<String> readable(@NonNull AccessContext access, @NonNull Collection<String> recordIds) {
        Set<String> readable = new LinkedHashSet<>();
        this.source.readableAmong(access, recordIds).forEach(id -> readable.add(String.valueOf(id)));
        return readable;
    }

    @Override
    public @NonNull Set<String> watchable(@NonNull AccessContext access, @NonNull Collection<String> recordIds) {
        return Set.of();
    }

    @Override
    public @NonNull Map<String, RecordRef> scopeParents(@NonNull Collection<String> recordIds) {
        return Map.of();
    }

    @Override
    public @NonNull Map<String, Set<PrincipalRef>> implicitPrincipalsAll(@NonNull Collection<String> recordIds) {
        return Map.of();
    }
}
