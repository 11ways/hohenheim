package be.elevenways.hohenheim.dns;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.WordedKind;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.registry.Registry;
import be.elevenways.zenit.common.orm.field.Field;
import be.elevenways.zenit.common.orm.model.Schema;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.List;

/**
 * How a dynamic DNS name reports its server's address (DynamicDnsNameModel's {@code way}): the dyndns2 update
 * protocol, or a whole update address of its own called as it is.
 *
 * AIDEV-NOTE: a growing vocabulary, so an interface and a registry, never an enum. The stored value is the member's id
 * ({@code hohenheim:dyndns2}); the server's members (DynamicDnsWays) say how a report is asked and how its answer
 * reads. A stored id no server member answers reports nothing and stops the name with words: fail closed.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public interface DynamicDnsWay extends WordedKind {

    /** THE registry of the ways, which the name's way field offers. */
    Registry<DynamicDnsWay> REGISTRY = Registry.autoLoaded(HohenheimIds.id("dynamic_dns_way"));

    /** The dyndns2 update protocol: the update address with the name, a username and the token as Basic credentials. */
    Identifier DYNDNS2 = HohenheimIds.id("dyndns2");

    /** A whole https address holding its token, called as it is with GET, answering in afraid.org's words. */
    Identifier AFRAID_UPDATE_ADDRESS = HohenheimIds.id("afraid_update_address");

    /** @return the name's own fields this way reports with, shown and judged only for it */
    @NonNull List<Field<?, ?>> settings();

    /** @return the stored {@code way} value: the id */
    default @NonNull String token() {
        return this.typeId().toString();
    }

    @Override
    default @NonNull HohenheimMicrocopy labelScope() {
        return HohenheimMicrocopy.DYNAMIC_DNS_WAY;
    }

    @Override
    default @NonNull HohenheimMicrocopy descriptionScope() {
        return HohenheimMicrocopy.DYNAMIC_DNS_WAY_DESCRIPTION;
    }

    @Override
    default @Nullable Schema getSchema() {
        return null;
    }
}
