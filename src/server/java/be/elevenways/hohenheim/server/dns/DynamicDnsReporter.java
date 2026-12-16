package be.elevenways.hohenheim.server.dns;

import be.elevenways.hohenheim.dns.DynamicDnsWay;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.net.FetchRequest;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A way a dynamic DNS name reports, as this server carries it out: what a report asks and how its answer reads.
 *
 * AIDEV-NOTE: an answer is read once when it comes ({@link #read}) and again from the name's stored last answer
 * ({@link #thenOf}), so the stored words alone say whether a name is confirmed or stopped; a reader recognises its
 * own stored words as it recognised the answer.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface DynamicDnsReporter extends DynamicDnsWay {

    /**
     * What one answer established.
     *
     * @param said    the answer as the way words it, kept as the name's last answer
     * @param then    what the client does after it
     * @param address the address it named, as said; null for none
     */
    record Answer(@NonNull String said, DynamicDnsService.@NonNull Then then, @Nullable String address) {
    }

    /**
     * Refuses a name this way could not report, by the field at fault, and tidies what it was given.
     *
     * @throws Violations naming the field
     */
    void judge(@NonNull Row name);

    /** @return the GET one report of the name sends */
    @NonNull FetchRequest request(@NonNull Row name);

    /** @return what an HTTP answer established, null for one this way does not recognise (unknown) */
    @Nullable Answer read(int status, @NonNull String body);

    /** @return what the client does after a stored last answer, null for words this way does not recognise */
    DynamicDnsService.@Nullable Then thenOf(@Nullable String said);

    /** @return why a stored last answer confirmed or stopped the name, in words */
    @NonNull Microcopy reasonOf(@NonNull String said);

    /** @return the update address as a list, the server's read and an alert may show it */
    @NonNull String shownAddress(@NonNull Row name);
}
