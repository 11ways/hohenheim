package be.elevenways.hohenheim.server.host;

import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.StoredRows;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.history.Change;
import be.elevenways.zenit.common.orm.history.DeclaredWrites;
import be.elevenways.zenit.common.orm.model.Models;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * THE writes of a stored server record: each changes only what it is about, on the record as it stands at the write.
 *
 * AIDEV-NOTE: many writers share one server's record (the minute reading, the heartbeat, preflight, the helper's
 * check, a person's settings) and some ask the machine for seconds between reading and writing it. A record read
 * before such an ask and saved whole wrote back what the others had stored meanwhile. Never {@code HostModel.save} a
 * stored record: a named column goes through {@link #saveSet}, a capabilities key (one JSON column) through
 * {@link #change}, whose read holds the row's lock, with every machine asked before it and none inside it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ServerRecords {

    private ServerRecords() {
    }

    /**
     * Changes a server's record as it stands now, read under its lock; only the columns {@code change} sets are saved.
     *
     * @param change sets what it is about on the record given; it asks no machine
     * @return the record as saved, null when the server is gone (nothing is written)
     */
    public static @Nullable Row change(@NonNull Object serverId, @NonNull Consumer<Row> change) {
        HostModel servers = Models.get(HostModel.class);
        return servers.getResolvedDatasource().inTransaction(() -> {
            Row stored = StoredRows.lockedById(servers, serverId);
            if (stored != null) {
                change.accept(stored);
                servers.saveWritten(stored);
            }
            return stored;
        });
    }

    /** Saves the columns set on a stored server's row since it was read, and no other. */
    public static void saveSet(@NonNull Row server) {
        Models.get(HostModel.class).saveWritten(server);
    }

    /** {@link #saveSet(Row)} declaring what the write is beside its row. */
    public static void saveSet(@NonNull Row server, @NonNull Change change) {
        DeclaredWrites.declaring(List.of(server), change, () -> Models.get(HostModel.class).saveWritten(server));
    }

    /**
     * One pass over a server that asks its machine again and again: it records what it finds on a copy of its own, and
     * puts it on the record as that stands once every ask is done.
     *
     * AIDEV-NOTE: a key another writer changed since the pass read it keeps that writer's value: what the pass settled
     * for it came from the older one (a card held by a person's switch during the minute would else be written back
     * as never taken, and its own speed lost), and the next pass starts from the newer.
     */
    public static final class Pass {

        private final @NonNull Row copy;
        private final @NonNull Map<String, Object> began;

        private Pass(@NonNull Row copy) {
            this.copy = copy;
            this.began = HostPreflight.storedMap(copy, null);
        }

        /** @return a pass over the server as stored now, null when it is gone */
        public static @Nullable Pass over(@NonNull Object serverId) {
            Row stored = StoredRows.byId(Models.get(HostModel.class), serverId);
            return stored == null ? null : new Pass(stored);
        }

        /** @return the copy to ask and record on; never saved */
        public @NonNull Row copy() {
            return this.copy;
        }

        /** Puts each capabilities key the pass changed on {@code stored}, stamped {@code at}. */
        public void putOn(@NonNull Row stored, @NonNull Instant at) {
            Map<String, Object> now = HostPreflight.storedMap(stored, null);
            Map<String, Object> found = new LinkedHashMap<>();
            HostPreflight.storedMap(this.copy, null).forEach((key, value) -> {
                Object before = this.began.get(key);
                if (!key.equals(HostPreflight.FACTS_AT_KEY) && !Objects.equals(value, before)
                        && Objects.equals(now.get(key), before)) {
                    found.put(key, value);
                }
            });
            if (!found.isEmpty()) {
                HostPreflight.recordKeyed(stored, found, at);
            }
        }
    }
}
