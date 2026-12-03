package be.elevenways.hohenheim.server.tls;

import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.zenit.common.routing.RateLimitPolicy;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.server.operation.CallerBudgets;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Duration;

/**
 * THE home of how many certificate orders a caller places with the certificate authority: an administrator of this
 * server enough to move a whole server's sites in one go, anyone else a few an hour.
 *
 * AIDEV-NOTE: the numbers rest on Let's Encrypt's published limits (https://letsencrypt.org/docs/rate-limits/, page of
 * 2026-08-05, read 2026-12-02): New Orders per Account, 300 per 3 hours (one back every 36 s), the limit every order
 * of this server's ACME account counts against; New Certificates per Registered Domain, 50 per 7 days, across all
 * accounts; New Certificates per Exact Set of Identifiers, 5 per 7 days; Authorization Failures per Identifier per
 * Account, 5 per hour. An order for names already certified counts there as a renewal, exempt from the first two, so
 * a server move re-ordering its sites' names meets only the 5-per-week rule per name set. The administrator's
 * {@link #OPERATOR} 50 an hour is a sixth of the account's 300 per 3 hours spent at once and half its pace after: a
 * move of 40 sites goes through in one burst while renewals (which spend no caller budget) and other callers keep the
 * rest. A project's person keeps {@link #PERSON}, 5 an hour, the CA's own per-name failure limit, so a runaway script
 * of his cannot spend the account. Both are spent only once the CA is asked (CertificateAuthority.Requester
 * .spendOrder), so an order Hohenheim refuses itself costs nothing. No caller is exempt and nothing switches it off.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class CertificateOrderBudget {

    /** An administrator's orders: 50 an hour. */
    public static final RateLimitPolicy OPERATOR = RateLimitPolicy.of(50, Duration.ofHours(1))
        .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
        .named("hh_le_request_operator");

    /** Anyone else's orders: 5 an hour. */
    public static final RateLimitPolicy PERSON = RateLimitPolicy.of(5, Duration.ofHours(1))
        .keyBy(RateLimitPolicy.KeyBy.PRINCIPAL_OR_IP)
        .named("hh_le_request");

    /** What spends the budget, as a refusal's security report names it. */
    private static final String ORDER_WORK = "hohenheim:certificate_order";

    private CertificateOrderBudget() {
    }

    /** @return the budget the caller's orders spend */
    public static @NonNull RateLimitPolicy of(@NonNull AccessContext access) {
        return HohenheimAccess.isAdmin(access) ? OPERATOR : PERSON;
    }

    /**
     * Spends one of the caller's orders.
     *
     * @throws be.elevenways.zenit.common.refusal.DomainRefusal RATE_LIMITED, saying when the next order is possible
     */
    static void spend(@NonNull AccessContext access) {
        CallerBudgets.spend(of(access), access, ORDER_WORK, CertificateOrderBudget::spentWords);
    }

    /** @return why the caller may place no order now, saying when the next is possible, or null */
    public static @Nullable Microcopy spent(@NonNull AccessContext access) {
        Duration wait = CallerBudgets.waitFor(of(access), access);
        return wait == null ? null : spentWords(wait);
    }

    /**
     * @return the caller's orders as they stand, in one line: how many of the hour are left and that the next is
     *     possible now, or, with none left, when it is
     */
    public static @NonNull Microcopy standing(@NonNull AccessContext access) {
        CallerBudgets.Standing standing = CallerBudgets.standing(of(access), access);
        return standing.left() == 0 ? spentWords(standing.nextIn())
            : HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("order_budget_left").withArg("left", standing.left())
                .withArg("of", standing.of());
    }

    private static @NonNull Microcopy spentWords(@NonNull Duration wait) {
        return HohenheimMicrocopy.CERTIFICATE_REQUEST_ERROR.of("order_budget_spent")
            .withArg("wait", wait.isZero() ? Duration.ofSeconds(1) : wait);
    }
}
