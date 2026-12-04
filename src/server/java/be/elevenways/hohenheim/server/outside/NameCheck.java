package be.elevenways.hohenheim.server.outside;

import be.elevenways.hohenheim.server.dns.AuthoritativeAddresses;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.net.InetAddress;
import java.util.List;

/**
 * A name: its OWN nameservers answer it, with the expected address when one is given.
 *
 * AIDEV-NOTE: asked through AuthoritativeAddresses (the certificate pre-check's home: the zone found by its parent's
 * delegation from the root servers, every delegated server asked with recursion off), never a recursive resolver,
 * which keeps an old record for its TTL. Every delegated server must answer, and each with the expected address: a
 * silent one is no answer, since a visitor's resolver may ask exactly that one.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class NameCheck implements CheckKind {

    NameCheck() {
    }

    @Override
    public @NonNull String token() {
        return "name";
    }

    @Override
    public @NonNull Microcopy label() {
        return HohenheimMicrocopy.OUTSIDE_CHECK.of("kind_name");
    }

    @Override
    public boolean perFamily() {
        return false;
    }

    @Override
    public boolean askedByOwnerOnly() {
        return false;
    }

    @Override
    public @NonNull CheckAnswer ask(@NonNull CheckTarget target, @Nullable CheckFamily family,
                                    @NonNull CheckAsker asker) {
        String host = target.address();
        if (host == null) {
            return CheckAnswer.NOT_ASKED;
        }
        Now.Stopwatch watch = Now.stopwatch();
        AuthoritativeAddresses.Asked asked = AuthoritativeAddresses.of(host);
        if (asked.zone() == null) {
            return asked.unanswered().isEmpty() ? new CheckAnswer.Failed(CheckFailure.NO_NAME, null)
                : new CheckAnswer.Failed(CheckFailure.NO_ANSWER, asked.said());
        }
        if (asked.absent()) {
            return new CheckAnswer.Failed(CheckFailure.NO_NAME, null);
        }
        String expected = normalized(target.expectedAddress());
        for (AuthoritativeAddresses.Answer answer : asked.answers()) {
            List<String> addresses = answer.addresses();
            if (addresses == null) {
                return new CheckAnswer.Failed(CheckFailure.NO_ANSWER, asked.said());
            }
            if (addresses.isEmpty()) {
                return new CheckAnswer.Failed(CheckFailure.NO_NAME, null);
            }
            if (expected != null && !addresses.contains(expected)) {
                return new CheckAnswer.Failed(CheckFailure.POINTS_ELSEWHERE, String.join(", ", addresses));
            }
        }
        return new CheckAnswer.Answered(CheckFailure.ANSWERED, watch.realNanos() / 1000);
    }

    /** @return the expected address as an answer spells it, null for none */
    private static @Nullable String normalized(@Nullable String expected) {
        if (expected == null || expected.isBlank()) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(expected.trim()).getHostAddress();
        } catch (IllegalArgumentException notALiteral) {
            return expected.trim();
        }
    }
}
