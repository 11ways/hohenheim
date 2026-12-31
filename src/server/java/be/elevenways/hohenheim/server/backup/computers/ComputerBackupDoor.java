package be.elevenways.hohenheim.server.backup.computers;

import be.elevenways.hohenheim.model.BackupConnectionModel.Outcome;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.backup.borg.BorgPlaceServe;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.zenit.auth.model.SshKeyPrincipal;
import be.elevenways.zenit.auth.model.UserModel;
import be.elevenways.zenit.auth.server.SshKeys;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.security.SecurityEventTypes;
import be.elevenways.zenit.server.security.SecurityEvents;
import be.elevenways.zenit.sftp.server.SftpCredentials;
import be.elevenways.zenit.sftp.server.SftpLoginEvents;
import be.elevenways.zenit.sftp.server.SshOfferedKey;
import be.elevenways.zenit.sftp.server.SshPeer;
import be.elevenways.zenit.sftp.server.SshProgram;
import be.elevenways.zenit.sftp.server.SshRequest;
import be.elevenways.zenit.sftp.server.SshService;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The door a computer that backs up here comes in by: one login name on Hohenheim's SSH port, the key says which
 * place, and nothing but that place's Borg answers. The same door stands behind the panel's own HTTPS port
 * ({@link #OVER_HTTPS}), for a computer the SSH port does not reach.
 *
 * AIDEV-NOTE: a key that was ended is let through to the proof that it is held, and only then told so: offering a
 * public key learns nothing, and the owner's own house is not counted as an attacker for a laptop that was stolen.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public final class ComputerBackupDoor implements SshService {

    /** The door on the SSH port, beside SFTP. */
    public static final ComputerBackupDoor ON_THE_PORT = new ComputerBackupDoor(true);

    /**
     * The door behind HTTPS. It is asked for every login name there and knows this one alone: no file, no other
     * service of the SSH port is reached that way.
     *
     * AIDEV-NOTE: its sign-in is told to nobody, unlike the SSH port's: that would make the address a known person's
     * and open SSH to it ({@link be.elevenways.hohenheim.server.security.KnownPeople}), and HTTPS is open to a hotel
     * abroad, which SSH is kept from. A failed one counts as at the port.
     */
    public static final ComputerBackupDoor OVER_HTTPS = new ComputerBackupDoor(false);

    /** A computer reads its whole disk before it sends the first byte of a large backup. */
    private static final Duration QUIET = Duration.ofHours(6);

    /** How often a computer is asked whether it is still there: a lid that closed must not hold its place for hours. */
    private static final Duration ASK = Duration.ofSeconds(30);

    /** Whether who signs in here is known from then on as a person of this server. */
    private final boolean makesKnown;

    private ComputerBackupDoor(boolean makesKnown) {
        this.makesKnown = makesKnown;
    }

    /** What the last key a connection offered comes to. */
    private sealed interface Offered {

        /** It opens a place, {@code onlyFiles} beside its own computer and for a while. */
        record Opens(int instanceId, @NonNull SshKeyPrincipal login, boolean onlyFiles) implements Offered {}

        /** It opened one once; {@code why} says why no more. */
        record Closed(int instanceId, @NonNull Microcopy why, @NonNull AtomicBoolean told) implements Offered {

            Closed(int instanceId, @NonNull Microcopy why) {
                this(instanceId, why, new AtomicBoolean());
            }
        }

        /**
         * Nobody ever gave it to a place.
         *
         * @param password    whether a password was tried, which this door never takes
         * @param namesNobody whether the login name is none of this door's either
         */
        record Unknown(boolean password, boolean namesNobody) implements Offered {}
    }

    @Override
    public boolean claims(@NonNull String loginName) {
        return ComputerBackups.LOGIN.equals(loginName);
    }

    @Override
    public boolean password(@NonNull SshPeer peer, @NonNull String loginName, @NonNull String password) {
        peer.attach(new Offered.Unknown(true, !this.claims(loginName)));
        return false;
    }

    @Override
    public boolean key(@NonNull SshPeer peer, @NonNull String loginName, @NonNull SshOfferedKey key) {
        Offered offered = this.claims(loginName) ? judge(key.fingerprint()) : new Offered.Unknown(false, true);
        peer.attach(offered);
        return !(offered instanceof Offered.Unknown);
    }

    private static @NonNull Offered judge(@NonNull String fingerprint) {
        SshKeys.BoundLogin login = SshKeys.signInBound(fingerprint);
        if (login == null) {
            Integer former = ComputerBackups.placeOfFormerKey(fingerprint);
            return former == null ? new Offered.Unknown(false, false)
                : new Offered.Closed(former, ofPlace(former, ComputerBackups.words("refused_key_ended")));
        }
        Integer place = InstanceModel.MODEL_ID.equals(login.record().model())
            ? RawValues.parsedInt(login.record().recordId()) : null;
        if (place == null) {
            return new Offered.Unknown(false, false);
        }
        Instant filesUntil = ComputerBackups.filesUntil(fingerprint);
        if (filesUntil != null && filesUntil.isBefore(Now.instant())) {
            return new Offered.Closed(place, ofPlace(place, ComputerBackups.words("refused_key_ended_on")
                .withArg("at", filesUntil)));
        }
        return switch (login) {
            case SshKeys.BoundLogin.Open open -> new Offered.Opens(place, open.login(), filesUntil != null);
            case SshKeys.BoundLogin.Ended ended -> new Offered.Closed(place,
                ofPlace(place, ComputerBackups.words("refused_key_ended_on").withArg("at", ended.at())));
            case SshKeys.BoundLogin.AccountDisabled closed -> new Offered.Closed(place,
                ofPlace(place, ComputerBackups.words("refused_account")));
        };
    }

    /** @return the words, which say that its backups are still there, only of a place that is */
    private static @NonNull Microcopy ofPlace(int instanceId, @NonNull Microcopy words) {
        return Models.get(InstanceModel.class).findById(instanceId) == null ? ComputerBackups.words("refused_gone") : words;
    }

    @Override
    public boolean signedIn(@NonNull SshPeer peer) {
        Offered offered = peer.attached(Offered.class);
        String address = peer.address();
        return switch (offered) {
            case Offered.Opens opens -> {
                SshKeys.used(opens.login());
                if (address != null && this.makesKnown) {
                    SecurityEvents.report(SecurityEventTypes.AUTH_LOGIN_SUCCEEDED, address,
                        SftpLoginEvents.detail(null, false));
                }
                yield true;
            }
            // Told why as the answer to its command: Borg never shows what SSH itself says at a disconnect.
            case Offered.Closed ignored -> true;
            case Offered.Unknown ignored -> false;
            case null -> false;
        };
    }

    @Override
    public @NonNull Duration idleTimeout(@NonNull SshPeer peer) {
        return QUIET;
    }

    @Override
    public @NonNull Duration askEvery(@NonNull SshPeer peer) {
        return ASK;
    }

    /**
     * Hears what our own program tells ({@link ComputerReports}), and serves the place whatever any other command says:
     * {@link BorgPlaceServe} never reads it. A shell or a subsystem is none of this door's.
     */
    @Override
    public @Nullable SshProgram open(@NonNull SshPeer peer, @NonNull SshRequest request) {
        if (!(request instanceof SshRequest.Command command)) {
            return null;
        }
        boolean report = ComputerReports.isReport(command.line());
        String address = peer.address();
        Offered offered = peer.attached(Offered.class);
        if (offered instanceof Offered.Closed closed) {
            // Told once: a second command on the same connection ends it.
            if (closed.told().getAndSet(true)) {
                peer.close();
                return null;
            }
            asSystem(() -> ComputerBackups.turnedAway(closed.instanceId(), Outcome.KEY_ENDED, address));
            String why = say(closed.why(), LocaleChain.empty());
            return report ? ComputerReports.ended(why) : BorgPlaceServe.refusing(why);
        }
        if (!(offered instanceof Offered.Opens opens)) {
            return null;
        }
        LocaleChain locales = localesOf(opens.login());
        Supplier<BorgPlaceServe.Admission> admit = () -> {
            // Asked now, not at the sign-in: the connection may have stood open since, its key ended meanwhile.
            AtomicReference<BorgPlaceServe.Admission> admission = new AtomicReference<>();
            asSystem(() -> admission.set(ComputerBackups.keyStillOpens(opens.instanceId(), opens.login())
                ? ComputerBackups.admit(opens.instanceId(), opens.onlyFiles())
                : new BorgPlaceServe.Admission.Refused(ofPlace(opens.instanceId(),
                    ComputerBackups.words("refused_key_ended")))));
            return admission.get();
        };
        if (report) {
            return new ComputerReports(opens.instanceId(), command.line(), opens.onlyFiles(), admit,
                words -> say(words, locales), address);
        }
        return new BorgPlaceServe(opens.instanceId(), admit, words -> say(words, locales),
            received -> asSystem(() -> ComputerBackups.received(received, address, opens.onlyFiles())),
            () -> asSystem(() -> ComputerBackups.turnedAway(opens.instanceId(), Outcome.REFUSED, address)));
    }

    /**
     * A connection that left without signing in is one failed try, however many keys it offered: an SSH client offers
     * every key of its agent, the right one perhaps last, so no refused key counts by itself. Only a login name nobody
     * has weighs as one.
     */
    @Override
    public void neverSignedIn(@NonNull SshPeer peer) {
        if (peer.attached(Offered.class) instanceof Offered.Unknown tried && peer.address() != null) {
            SecurityEvents.report(tried.namesNobody() ? SecurityEventTypes.SSH_INVALID_USER
                    : tried.password() ? SecurityEventTypes.SSH_PASSWORD_FAILED : SecurityEventTypes.SSH_PUBLICKEY_FAILED,
                peer.address(), SftpLoginEvents.ofConnection(tried.namesNobody()));
        }
    }

    private static void asSystem(@NonNull Runnable body) {
        ExecutionIdentity.runAsSystem(HohenheimSystemPurposes.COMPUTER_BACKUPS, body);
    }

    private static @NonNull LocaleChain localesOf(@NonNull SshKeyPrincipal login) {
        Row account = Models.get(UserModel.class).findById(login.id());
        return SftpCredentials.localesOf(account == null ? null : account.get(UserModel.LOCALE));
    }

    private static @NonNull String say(@NonNull Microcopy words, @NonNull LocaleChain locales) {
        return words.resolve(locales.isEmpty() ? SftpCredentials.localesOf(null) : locales,
            Zenit.getMessageResolver());
    }
}
