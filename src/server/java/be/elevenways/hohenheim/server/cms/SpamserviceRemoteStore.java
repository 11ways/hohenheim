package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.server.spamservice.SpamserviceConnection;
import be.elevenways.hohenheim.server.spamservice.SpamserviceUses;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.key.IdentifierKey;
import be.elevenways.protoblast.common.key.IdentityKey;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.spamservice.client.PageResult;
import be.elevenways.spamservice.client.SpamserviceApiException;
import be.elevenways.spamservice.client.SpamserviceClient;
import be.elevenways.zenit.cms.common.resource.ChildStorePages;
import be.elevenways.zenit.cms.common.resource.StorePages;
import be.elevenways.zenit.cms.common.schema.TableView;
import be.elevenways.zenit.common.conduit.Conduit;
import be.elevenways.zenit.common.data.PageWindow;
import be.elevenways.zenit.common.data.RecordPage;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.routing.RouteTarget;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.operation.OperationCall;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The strict-client plumbing the remote spam service entries share: their store pages over the management API, the
 * statement a list draws alone while the service does not answer, and the readers of a remote write's values.
 *
 * @author Jelle De Loecker
 * @since  0.1.0
 */
final class SpamserviceRemoteStore {

    /** The client of the spam service in use, null while it does not answer. */
    static final Supplier<SpamserviceClient> MANAGED = () -> SpamserviceConnection.get().client();

    /** The title of the statement a spam list draws alone while the service does not answer, as on the tab. */
    static final Microcopy NOT_ANSWERING = HohenheimMicrocopy.SPAMSERVICE.of("not_answering_title");

    /**
     * Where a spam page's address opens while no spam service is set (board FO138 2a): Settings, Abuse protection, as
     * the tab does; null while one is set.
     */
    static @Nullable RouteTarget opensInstead(@NonNull AccessContext access) {
        return SpamserviceConnection.get().snapshot().set() ? null
            : SpamserviceChoicePage.settingsTarget(HohenheimSlugs.ADMIN);
    }

    /**
     * The client an operation writes through, attached by a caller holding its own (a test); an operation the panel
     * or a tool runs attaches none and writes through the managed runtime's.
     */
    static final IdentityKey<Supplier<SpamserviceClient>> CLIENTS = IdentityKey.create("spamservice_clients");

    /**
     * Whether the last remote page read of THIS request could not be answered, per entry.
     *
     * AIDEV-NOTE: request-scoped on purpose. This used to be two ThreadLocals, cleared only by the read that followed
     * -- and when a list read was not followed by that read, the pooled request thread carried a stale "disconnected"
     * into whatever page it served next. The conduit dies with its request, so nothing here can outlive one. Keyed by
     * the entry id because one request may list more than one of these entries.
     */
    private static final IdentifierKey<Map<Identifier, Boolean>> PAGE_OUTCOMES =
        IdentifierKey.of("hohenheim", "spamservice_page_outcomes");

    /**
     * One remote page read of an entry.
     *
     * @param <T> the remote record type
     */
    @FunctionalInterface
    interface Fetch<T> {

        @NonNull PageResult<T> fetch(@NonNull SpamserviceClient client, TableView.@NonNull Applied<T> applied,
                                     @NonNull AccessContext access);
    }

    /**
     * One remote page read of an entry under its parent's key.
     *
     * @param <T> the remote record type
     */
    @FunctionalInterface
    interface FetchUnder<T> {

        @NonNull PageResult<T> fetch(@NonNull SpamserviceClient client, @NonNull Object parentKey,
                                     TableView.@NonNull Applied<T> applied, @NonNull AccessContext access);
    }

    private SpamserviceRemoteStore() {
    }

    /** @throws SpamserviceApiException 503 while the runtime is not ready */
    static @NonNull SpamserviceClient require(@NonNull Supplier<SpamserviceClient> clients) {
        SpamserviceClient client = clients.get();
        if (client == null) {
            throw new SpamserviceApiException(503, "spamservice_unavailable", "Spamservice is unavailable");
        }
        return client;
    }

    /**
     * Runs a call of the management API for an operation, a refusal or a failure of the service becoming the
     * operation's refusal in the service's own words, as the connection test words it.
     *
     * @throws Violations carrying the service's own reason
     */
    static <T> @NonNull T answered(@NonNull Supplier<T> call) {
        try {
            return call.get();
        } catch (SpamserviceApiException refused) {
            throw refusedBy(refused);
        }
    }

    /**
     * Deletes a record at the service for the Delete of its list and its page: what the service refuses is said in
     * its own words there, never as "could not be deleted" with the reason in the log alone.
     *
     * @param delete the call that deletes it; it may word a refusal it knows better itself
     * @throws Violations    the service's refusal, in its words
     * @throws DomainRefusal OUTCOME_UNKNOWN when the service did not answer the delete, which may have arrived;
     *                       OPERATION_UNAVAILABLE while no client of the service is installed
     */
    static void delete(@NonNull Supplier<SpamserviceClient> clients, @NonNull Consumer<SpamserviceClient> delete) {
        SpamserviceClient client = clients.get();
        if (client == null) {
            throw unanswered();
        }
        try {
            delete.accept(client);
        } catch (SpamserviceApiException refused) {
            if (refused.status() == 0) {
                throw new DomainRefusal(ZenitRefusalReason.OUTCOME_UNKNOWN, "the spam service did not answer a delete");
            }
            throw refusedBy(refused);
        }
    }

    /** @return the client the call writes through: the one it was attached, else the managed runtime's */
    static @NonNull SpamserviceClient clientOf(@NonNull OperationCall<?, ?> call) {
        Supplier<SpamserviceClient> attached = call.attachment(CLIENTS);
        SpamserviceClient client = (attached != null ? attached : MANAGED).get();
        if (client == null) {
            throw unanswered();
        }
        return client;
    }

    /** @return the input entries a change wrote: those a patch sent, every one of a whole form's */
    static @NonNull Set<String> sent(@NonNull OperationCall<?, ?> call, OperationInput.@NonNull Values input) {
        return call.patched() != null ? call.patched() : input.coerced().keySet();
    }

    /**
     * One record the management API reads by its id or by its code, as an operation's subject: null for a text that
     * names none, refused in the spam tools' words while the service does not answer.
     *
     * AIDEV-NOTE: the spam service allocates and resolves its codes (SPC, SPK, SPS) itself and Hohenheim keeps no copy
     * of them, so a code goes to the service as the caller typed it: a code naming nothing, or a record of another
     * kind, is the service's 404 and reads here as no record, which a tool says as its usual not-found.
     *
     * @throws DomainRefusal OPERATION_UNAVAILABLE while no client of the service is installed
     * @throws Violations    the service's own refusal of the read, in its words
     */
    static <T> @Nullable T found(@NonNull Supplier<SpamserviceClient> clients,
                                 @NonNull Function<SpamserviceClient, T> read) {
        SpamserviceClient client = clients.get();
        if (client == null) {
            throw unanswered();
        }
        try {
            return read.apply(client);
        } catch (SpamserviceApiException refused) {
            if (refused.status() == 404) {
                return null;
            }
            throw refusedBy(refused);
        }
    }

    /**
     * @return the service's refusal of a call as the operation's: its own words for a request it judged, the closed
     *         set's reason for one it never answered (an exchange's failure is no copy)
     */
    private static @NonNull Violations refusedBy(@NonNull SpamserviceApiException refused) {
        return Violations.ofForm(refused.status() == 0
            ? SpamservicePartWords.readFailed(refused)
            : HohenheimMicrocopy.SPAMSERVICE.of("service_refused").withArg("reason", refused.getMessage()));
    }

    /** @return the refusal of a call while the service does not answer, in the words every spam page says */
    private static @NonNull DomainRefusal unanswered() {
        Microcopy reason = SpamservicePartWords.unavailable();
        return new DomainRefusal(ZenitRefusalReason.OPERATION_UNAVAILABLE, "the spam service does not answer",
            reason != null ? reason : HohenheimMicrocopy.SPAMSERVICE.of("not_answering_title"));
    }

    /**
     * The entry's store pages: an unreachable service lists nothing, totals 0 and remembers why for the notice.
     *
     * AIDEV-NOTE: never a negative total. zenit-cms dropped the "-1 = unknown total" reading (ffb0a58, 2026-09-02),
     * which turned every disconnected Spamservice list into a 500. An unreachable service listed nothing, so its total
     * IS 0 and the list notice says why.
     *
     * @param fields        the fields the management API answers for one record, behind the list's filters
     * @param searchColumns the columns the management API's own search parameter matches; the fetch forwards
     *                      {@code applied.searchTerm()} to it, so no fetched page is ever searched here
     */
    static <T> @NonNull StorePages<T> pages(@NonNull Identifier entry, @NonNull Supplier<SpamserviceClient> clients,
                                            @NonNull List<Field<?, ?>> fields, @NonNull List<String> searchColumns,
                                            @NonNull Fetch<T> fetch) {
        List<Field<?, ?>> declared = List.copyOf(fields);
        List<String> searched = List.copyOf(searchColumns);
        return new StorePages<>() {
            @Override
            public @NonNull RecordPage<T> page(TableView.@NonNull Applied<T> applied, @NonNull AccessContext access) {
                return read(entry, clients, applied, access, client -> fetch.fetch(client, applied, access));
            }

            @Override
            public @NonNull List<Field<?, ?>> fields() {
                return declared;
            }

            @Override
            public @NonNull List<String> searchColumns() {
                return searched;
            }
        };
    }

    /** @return store pages that ask the service nothing, over the fields the entry's records carry */
    static <T> @NonNull StorePages<T> nothing(@NonNull List<Field<?, ?>> fields) {
        List<Field<?, ?>> declared = List.copyOf(fields);
        return new StorePages<>() {
            @Override
            public @NonNull RecordPage<T> page(TableView.@NonNull Applied<T> applied, @NonNull AccessContext access) {
                return empty(applied);
            }

            @Override
            public @NonNull List<Field<?, ?>> fields() {
                return declared;
            }
        };
    }

    /** The entry's pages under a parent key, read and remembered like {@link #pages}. */
    static <T> @NonNull ChildStorePages<T> pagesUnder(@NonNull Identifier entry,
                                                      @NonNull Supplier<SpamserviceClient> clients,
                                                      @NonNull FetchUnder<T> fetch) {
        return (parentKey, applied, access) -> read(entry, clients, applied, access,
            client -> fetch.fetch(client, parentKey, applied, access));
    }

    /**
     * Why the entry's list cannot be read, off this request's page read (ResourceList.unavailable): the list then draws
     * the one statement alone, never an empty table. A read with no request to carry the outcome still says so when no
     * client exists at all.
     */
    static @NonNull Function<AccessContext, @Nullable Microcopy> unavailable(@NonNull Identifier entry,
                                                                            @NonNull Supplier<SpamserviceClient> clients) {
        return access -> {
            Boolean unavailable = outcome(entry, access);
            boolean failed = unavailable != null ? unavailable : clients.get() == null;
            if (!failed) {
                return null;
            }
            Microcopy reason = SpamservicePartWords.unavailable();
            return reason != null ? reason : HohenheimMicrocopy.SPAMSERVICE.of("not_answering_title");
        };
    }

    /** @return an empty first page of the applied size, for a list that asks the service nothing */
    static <T> @NonNull RecordPage<T> empty(TableView.@NonNull Applied<T> applied) {
        return new RecordPage<>(List.of(),
            PageWindow.of(applied.page(), 0, applied.schema().pageSize(), PageWindow.OutOfRange.EMPTY), 0);
    }

    private static <T> @NonNull RecordPage<T> read(@NonNull Identifier entry,
                                                   @NonNull Supplier<SpamserviceClient> clients,
                                                   TableView.@NonNull Applied<T> applied,
                                                   @NonNull AccessContext access,
                                                   @NonNull Function<SpamserviceClient, PageResult<T>> fetch) {
        SpamserviceClient client = clients.get();
        if (client == null) {
            remember(entry, access, true);
            return empty(applied);
        }
        try {
            PageResult<T> page = fetch.apply(client);
            remember(entry, access, false);
            SpamserviceConnection.get().answered(SpamserviceUses.ADMIN_PAGES);
            return new RecordPage<>(page.items(),
                PageWindow.of(applied.page(), page.total(), applied.schema().pageSize(), PageWindow.OutOfRange.EMPTY),
                page.total());
        } catch (SpamserviceApiException unavailable) {
            remember(entry, access, true);
            return empty(applied);
        }
    }

    private static void remember(@NonNull Identifier entry, @NonNull AccessContext access, boolean unavailable) {
        Conduit conduit = access.conduit();
        if (conduit == null) {
            return;
        }
        // An attribute-less conduit keeps no outcome: the notice falls back to the client's presence.
        conduit.memo(PAGE_OUTCOMES, HashMap::new).put(entry, unavailable);
    }

    private static @Nullable Boolean outcome(@NonNull Identifier entry, @NonNull AccessContext access) {
        Conduit conduit = access.conduit();
        if (conduit == null) {
            return null;
        }
        Map<Identifier, Boolean> outcomes = conduit.getAttribute(PAGE_OUTCOMES);
        return outcomes == null ? null : outcomes.get(entry);
    }

    static @Nullable String textFilter(TableView.@NonNull Applied<?> applied, @NonNull String name) {
        Object value = applied.filter().get(name);
        if (!(value instanceof String text) || text.isBlank()) {
            return null;
        }
        return text.trim();
    }

    static @Nullable Boolean booleanFilter(TableView.@NonNull Applied<?> applied, @NonNull String name) {
        String value = textFilter(applied, name);
        return value == null ? null : Boolean.valueOf(value);
    }

    /**
     * A remote DTO's REQUIRED text field, read off the record's merged values.
     *
     * AIDEV-NOTE: never a bare {@code String.valueOf(values.get(...))}. A blank submitted entry coerces to a present
     * null, and String.valueOf(null) is the four characters "null", which this family then PUTs to the live service.
     * It renamed an API key once and a spam filter client once; the guard belongs here, because it was fixed one file
     * at a time twice.
     */
    static @NonNull String requiredText(OperationInput.@NonNull Values values, @NonNull String name) {
        Object value = values.get(name);
        return value == null ? "" : String.valueOf(value);
    }

    /** @return a remote map as the {@code name}/{@code value} rows of a two-column table, each value as text */
    static @NonNull List<Map<String, Object>> nameValueRows(@NonNull Map<String, Object> values) {
        return values.entrySet().stream().map(entry -> Map.<String, Object>of(
            "name", entry.getKey(), "value", String.valueOf(entry.getValue()))).toList();
    }

    /** @return the id as a UUID value, or "" for a blank one */
    static @NonNull Object uuidOrBlank(@Nullable String value) {
        return value == null || value.isBlank() ? "" : UUID.fromString(value);
    }

    static @NonNull Supplier<SpamserviceClient> requireNonNull(@NonNull Supplier<SpamserviceClient> clients) {
        return Objects.requireNonNull(clients, "clients cannot be null");
    }
}
