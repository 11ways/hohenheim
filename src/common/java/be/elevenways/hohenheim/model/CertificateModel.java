package be.elevenways.hohenheim.model;

import be.elevenways.zenit.common.orm.code.RecordCodeBehaviour;
import be.elevenways.protoblast.common.i18n.wording.Noun;
import be.elevenways.protoblast.common.i18n.wording.NounFact;
import be.elevenways.zenit.common.orm.behaviour.HistoryBehaviour;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.edit.InputType;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.*;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Model;
import be.elevenways.zenit.common.orm.model.ModelRef;
import be.elevenways.zenit.common.orm.model.Schema;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.PrincipalField;
import be.elevenways.zenit.common.security.PrincipalKinds;
import be.elevenways.zenit.common.security.PrincipalRef;
import be.elevenways.zenit.common.ui.BadgeVariant;
import be.elevenways.zenit.common.ui.ColorHue;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

public class CertificateModel extends Model {

    public static final Identifier MODEL_ID = HohenheimIds.id("certificate");
    /** The certificate model's reference: its class and MODEL_ID, resolved at first use. */
    public static final ModelRef<CertificateModel> REF = ModelRef.of(CertificateModel.class, MODEL_ID);

    public static final Schema SCHEMA = new Schema();

    /** THE short code a certificate is named by in an assistant's tools: "C12". */
    public static final RecordCodeBehaviour.Allocated CODE = SCHEMA.addBehaviour(
        RecordCodeBehaviour.allocated(MODEL_ID, "C"));

    /** {@link #STATUS} value for an active certificate. */
    public static final String STATUS_ACTIVE = "active";

    /** {@link #STATUS} value for a certificate whose last issuance or renewal failed. */
    public static final String STATUS_ERROR = "error";

    /** {@link #STATUS} value for a certificate order that has not completed yet. */
    public static final String STATUS_PENDING = "pending";

    /**
     * The statuses whose stored certificate the proxy serves: an active one, and one whose last renewal failed, since
     * the certificate it still holds stays valid until it expires and a failed renewal must not take a site offline.
     *
     * AIDEV-NOTE: THE served rule. The proxy's store, the working names without a proxy, the force-HTTPS latch, the
     * unloaded-certificates count and the put-online reuse read it (here or through {@link #served}); never compare
     * a status to {@link #STATUS_ACTIVE} to ask whether a certificate is served. DashboardVocabularyDriftTest makes a
     * new {@link #STATUS} value choose a side.
     */
    public static final List<String> SERVED_STATUSES = List.of(STATUS_ACTIVE, STATUS_ERROR);

    /** @return whether the proxy serves a certificate stored with this status; an unknown or absent one is not */
    public static boolean served(@Nullable String status) {
        return status != null && SERVED_STATUSES.contains(status);
    }

    /**
     * @return whether the proxy serves this stored certificate: a served status ({@link #SERVED_STATUSES}) on a
     *         certificate whose key Hohenheim holds ({@link #keyHeldHere})
     */
    public static boolean served(@NonNull Row certificate) {
        String status = certificate.get(STATUS);
        return served(status) && keyHeldHere(certificate);
    }

    /** {@link #served(Row)} as criteria, for the readers that ask the stored rows rather than one row. */
    public static @NonNull Criteria servedCriteria() {
        return Criteria.and(STATUS.in(SERVED_STATUSES), KEY_HOLDER.eq(KEY_HOLDER_HOHENHEIM));
    }

    /** {@link #KEY_HOLDER} value for a certificate whose private key Hohenheim made and keeps. */
    public static final String KEY_HOLDER_HOHENHEIM = "hohenheim";

    /**
     * {@link #KEY_HOLDER} value for a certificate ordered from the requester's own signing request: the requester
     * keeps the key, Hohenheim stores only the request ({@link #SIGNING_REQUEST_PEM}) and the chain, and so can never
     * serve it.
     */
    public static final String KEY_HOLDER_REQUESTER = "requester";

    /** {@link #PROVIDER} value for the internal ACME account key row (excluded from listings). */
    public static final String PROVIDER_ACME_ACCOUNT = "acme_account";

    /** {@link #PROVIDER} value for ACME-issued certificates. */
    public static final String PROVIDER_LETSENCRYPT = "letsencrypt";

    /** {@link #PROVIDER} value for user-uploaded certificates (never auto-managed). */
    public static final String PROVIDER_CUSTOM = "custom";

    public static final String CHALLENGE_HTTP = "http";
    public static final String CHALLENGE_DNS = "dns";
    public static final String DNS_PUBLISHER_MANUAL = "manual";
    public static final String DNS_PUBLISHER_INTERNAL = "internal";

    /**
     * {@link #DNS_PUBLISHER} value for the operator-owned executable hook.
     *
     * AIDEV-NOTE: THE declaring home of the id, which {@code CommandDnsTxtPublisher.ID}
     * reads back -- the publisher lives in the server source set and this column is common,
     * so the string cannot come the other way. The 2026-08-19 enum conversion declared only
     * manual and internal and NARROWED a live vocabulary: the request form has offered this
     * value since it shipped, so rows already hold it, and the select lost its option while
     * a resubmit and a filter rule started refusing the stored value outright.
     */
    public static final String DNS_PUBLISHER_COMMAND = "command";

    /** @return whether Hohenheim holds this certificate's private key; an unknown or absent holder is not */
    public static boolean keyHeldHere(@NonNull Row certificate) {
        String holder = certificate.get(KEY_HOLDER);
        return KEY_HOLDER_HOHENHEIM.equals(holder);
    }

    /** @return whether the requester holds this certificate's private key and Hohenheim only its signing request */
    public static boolean keyHeldByRequester(@NonNull Row certificate) {
        String holder = certificate.get(KEY_HOLDER);
        return KEY_HOLDER_REQUESTER.equals(holder);
    }

    /** Stores Hohenheim's own key for this certificate: the key is held here and no signing request is kept. */
    public static void keepKey(@NonNull Row certificate, @NonNull String keyPem) {
        certificate.set(KEY_HOLDER, KEY_HOLDER_HOHENHEIM);
        certificate.set(PRIVATE_KEY_PEM, keyPem);
        certificate.set(SIGNING_REQUEST_PEM, null);
    }

    /** Stores the requester's signing request: the requester keeps the key, and no key is stored here. */
    public static void keepSigningRequest(@NonNull Row certificate, @NonNull String signingRequestPem) {
        certificate.set(KEY_HOLDER, KEY_HOLDER_REQUESTER);
        certificate.set(PRIVATE_KEY_PEM, null);
        certificate.set(SIGNING_REQUEST_PEM, signingRequestPem);
    }
    public static final IntegerField ID = SCHEMA.addField(IntegerField.builder().name("id").build());
    public static final StringField NICE_NAME = SCHEMA.addField(StringField.builder().name("nice_name")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_nice_name"))
        .help(HohenheimMicrocopy.HELP.of("cert_nice_name")).build());
    public static final EnumField PROVIDER = SCHEMA.addField(EnumField.builder("provider")
        .value(PROVIDER_LETSENCRYPT, v -> v.displayName("Let's Encrypt")
            .label(HohenheimMicrocopy.CERT_PROVIDER.of(PROVIDER_LETSENCRYPT)).icon("lock").color(ColorHue.GREEN))
        .value(PROVIDER_CUSTOM, v -> v.displayName("Uploaded")
            .label(HohenheimMicrocopy.CERT_PROVIDER.of(PROVIDER_CUSTOM)).icon("file-import").color(ColorHue.BLUE))
        .value(PROVIDER_ACME_ACCOUNT, v -> v.displayName("ACME account")
            .label(HohenheimMicrocopy.CERT_PROVIDER.of(PROVIDER_ACME_ACCOUNT)).color(ColorHue.GRAY))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("provider")).build());
    public static final TextField CERTIFICATE_PEM = SCHEMA.addField(TextField.builder("certificate_pem")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_certificate_pem"))
        .help(HohenheimMicrocopy.HELP.of("cert_certificate_pem")).build());
    public static final TextField PRIVATE_KEY_PEM = SCHEMA.addField(TextField.builder("private_key_pem")
        .secret().encrypted().inputHint(InputType.MULTILINE)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_private_key_pem"))
        .help(HohenheimMicrocopy.HELP.of("cert_private_key_pem")).build());

    /**
     * Who holds the certificate's private key: THE fact that decides whether Hohenheim can serve it.
     *
     * AIDEV-NOTE: read through {@link #keyHeldHere} and {@link #served(Row)}, never by comparing the column at a
     * reader. The proxy's store, the working names, the force-HTTPS latch, the served count, coverage, the key bundle
     * download and the re-issue action all ask it; a value nobody declared is not held here (fail closed). Written only
     * by {@link #keepKey} and {@link #keepSigningRequest}, which keep it, the key and the signing request one fact.
     */
    public static final EnumField KEY_HOLDER = SCHEMA.addField(EnumField.builder("key_holder")
        .value(KEY_HOLDER_HOHENHEIM, v -> v.displayName("Hohenheim")
            .label(HohenheimMicrocopy.CERT_KEY_HOLDER.of(KEY_HOLDER_HOHENHEIM)).icon("server").color(ColorHue.GRAY))
        .value(KEY_HOLDER_REQUESTER, v -> v.displayName("Requester")
            .label(HohenheimMicrocopy.CERT_KEY_HOLDER.of(KEY_HOLDER_REQUESTER)).icon("key").color(ColorHue.VIOLET))
        .defaultValue(KEY_HOLDER_HOHENHEIM)
        .visibleIn(EditView.EDIT, EditView.DETAIL)
        .attribute(FieldAttributes.GROUP, "coverage")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_key_holder"))
        .help(HohenheimMicrocopy.HELP.of("cert_key_holder"))
        .build());

    /**
     * The requester's PKCS#10 signing request in PEM, kept so every renewal orders from the SAME public key; null when
     * Hohenheim holds the key. A signing request is public, so it is stored in the clear.
     */
    public static final TextField SIGNING_REQUEST_PEM = SCHEMA.addField(TextField.builder("signing_request_pem")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_signing_request_pem")).build());

    /**
     * The address of the manual DNS-01 order the certificate waits on, kept while it waits so a restart asks the CA for
     * the same order again (AcmeService.resumeManualDnsOrder); null once it was issued, failed or expired, and for
     * every other certificate. Only this account's key reads the order there.
     */
    public static final StringField ACME_ORDER_URL = SCHEMA.addField(StringField.builder().name("acme_order_url")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_acme_order_url")).build());
    /** Absent until a certificate is issued; list, record and the admin overview say so in the same words. */
    public static final DateTimeField EXPIRES_ON = SCHEMA.addField(DateTimeField.builder().name("expires_on")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_expires_on"))
        .absent(HohenheimMicrocopy.CERTIFICATE.of("expiry_none")).build());
    public static final BooleanField AUTO_RENEW = SCHEMA.addField(BooleanField.builder("auto_renew").defaultValue(true)
        .visibleIn(EditView.EDIT, EditView.DETAIL)
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_auto_renew"))
        .help(HohenheimMicrocopy.HELP.of("cert_auto_renew")).build());
    public static final EnumField STATUS = SCHEMA.addField(EnumField.builder("status")
        .value(STATUS_ACTIVE, v -> v.displayName("Active")
            .label(HohenheimMicrocopy.CERT_STATUS.of(STATUS_ACTIVE)).icon("circle-check").color(BadgeVariant.SUCCESS))
        .value(STATUS_PENDING, v -> v.displayName("Pending")
            .label(HohenheimMicrocopy.CERT_STATUS.of(STATUS_PENDING)).icon("clock").color(BadgeVariant.WARNING))
        .value(STATUS_ERROR, v -> v.displayName("Error")
            .label(HohenheimMicrocopy.CERT_STATUS.of(STATUS_ERROR)).icon("triangle-exclamation")
            .color(BadgeVariant.DESTRUCTIVE))
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("status"))
        .build());
    public static final DateTimeField ISSUED_ON = SCHEMA.addField(DateTimeField.builder().name("issued_on")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("issued_on")).build());
    public static final StringField RENEWAL_ERROR = SCHEMA.addField(StringField.builder().name("renewal_error")
        .visibleIn(EditView.EDIT)
        .attribute(FieldAttributes.GROUP, "renewal")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_renewal_error")).build());
    public static final IntegerField ERROR_COUNT = SCHEMA.addField(IntegerField.builder().name("error_count")
        .visibleIn(EditView.EDIT, EditView.DETAIL)
        .attribute(FieldAttributes.GROUP, "renewal")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_error_count")).build());
    public static final DateTimeField NEXT_ATTEMPT_AT = SCHEMA.addField(DateTimeField.builder().name("next_attempt_at")
        .visibleIn(EditView.EDIT)
        .attribute(FieldAttributes.GROUP, "renewal")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_next_attempt_at")).build());

    /**
     * When the last issuance or renewal failed, set beside {@link #RENEWAL_ERROR} and cleared on success; null for a
     * failure stored before M017 found its moment.
     *
     * AIDEV-NOTE: RenewalFailure reads this, never the certificate's activity: history may be pruned.
     */
    public static final DateTimeField RENEWAL_FAILED_AT = SCHEMA.addField(DateTimeField.builder()
        .name("renewal_failed_at").build());
    public static final StringField DOMAIN_NAMES_TEXT = SCHEMA.addField(StringField.builder().name("domain_names_text")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_domain_names")).build());

    /** Per-cert ACME account email override; null means the global account. */
    public static final StringField LETSENCRYPT_EMAIL = SCHEMA.addField(StringField.builder()
            .name("letsencrypt_email").build());
    /**
     * THE challenge-type vocabulary, declared once for the stored column and for the certificate request's input
     * (CertificateOperations), which must offer it in a create-like view the column hides.
     */
    public static EnumField.Builder challengeTypeField() {
        return EnumField.builder("challenge_type")
            .value(CHALLENGE_HTTP, value -> value.displayName("HTTP-01")
                .label(HohenheimMicrocopy.CERT_CHALLENGE.of(CHALLENGE_HTTP)).icon("globe").color(ColorHue.BLUE))
            .value(CHALLENGE_DNS, value -> value.displayName("DNS-01")
                .label(HohenheimMicrocopy.CERT_CHALLENGE.of(CHALLENGE_DNS)).icon("at").color(ColorHue.VIOLET));
    }

    /** THE DNS-01 publisher vocabulary, shared by the stored column and the certificate request's input. */
    public static EnumField.Builder dnsPublisherField() {
        return EnumField.builder("dns_publisher")
            .value(DNS_PUBLISHER_MANUAL, v -> v.displayName("Manual")
                .label(HohenheimMicrocopy.DNS_PUBLISHER.of("manual"))
                .icon("pen").color(ColorHue.GRAY))
            .value(DNS_PUBLISHER_INTERNAL, v -> v.displayName("Internal")
                .label(HohenheimMicrocopy.DNS_PUBLISHER.of("internal"))
                .icon("server").color(ColorHue.GREEN))
            .value(DNS_PUBLISHER_COMMAND, v -> v.displayName("Command hook")
                .label(HohenheimMicrocopy.DNS_PUBLISHER.of("command"))
                .icon("terminal").color(ColorHue.BLUE));
    }

    public static final EnumField CHALLENGE_TYPE = SCHEMA.addField(challengeTypeField()
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_challenge_type"))
        .help(HohenheimMicrocopy.HELP.of("cert_challenge_type"))
        .visibleIn(EditView.EDIT)
        .build());

    public static final EnumField DNS_PUBLISHER = SCHEMA.addField(
        dnsPublisherField()
            .visibleIn(EditView.EDIT)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("cert_dns_publisher"))
            .help(HohenheimMicrocopy.HELP.of("cert_dns_publisher")).build());

    /**
     * The id of the principal whose authority this certificate was issued under, beside
     * {@link #REQUESTED_BY_KIND}; null for unattended orders. Read the pair through
     * {@link #requesterOf}, never the id alone.
     *
     * AIDEV-NOTE: renewal re-runs CertificateAuthority against THIS subject rather than
     * trusting the fact that issuance once succeeded. Without it a certificate ordered by a
     * tenant kept renewing forever after the manage grant that authorized it was revoked.
     * Never a permission SNAPSHOT -- a stored decision goes stale silently; a stored subject
     * is re-decided every sweep.
     */
    public static final UuidField REQUESTED_BY_USER_ID = SCHEMA.addField(
        UuidField.builder().name("requested_by_user_id").nullable(true).build());

    /** The kind of {@link #REQUESTED_BY_USER_ID}'s principal; together they are the certificate's owner. */
    public static final StringField REQUESTED_BY_KIND = SCHEMA.addField(PrincipalKinds.kindField("requested_by_kind"));

    /** The requester pair: the certificate's owner, re-decided against every renewal sweep. */
    public static final PrincipalField REQUESTER = PrincipalField.of(REQUESTED_BY_KIND, REQUESTED_BY_USER_ID);

    /** Dedup stamp for the expiring-soon alert; a renewal moves expires_on forward, re-arming it. */
    public static final DateTimeField EXPIRY_NOTIFIED_AT = SCHEMA.addField(DateTimeField.builder()
            .name("expiry_notified_at").build());
    public static final DateTimeField CREATED_AT = SCHEMA.addField(DateTimeField.builder().name("created_at")
        .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of("created_at")).build());
    public static final DateTimeField UPDATED_AT = SCHEMA.addField(DateTimeField.builder().name("updated_at").build());


    /** Real certificates (never the ACME account row) expiring on or before the cutoff. */
    public List<Row> findExpiringSoon(Instant cutoff) {
        return find()
            .where(PROVIDER.ne(PROVIDER_ACME_ACCOUNT))
            .and(EXPIRES_ON.lte(cutoff))
            .orderBy(EXPIRES_ON, SortOrder.ASC)
            .all();
    }

    static {
        // The operator-given name first; a certificate requested straight from a domain
        // carries none, and then the names it covers ARE its identity.
        SCHEMA.setDisplayFields(NICE_NAME, DOMAIN_NAMES_TEXT);
    }

    private static final Noun NOUN = new Noun(Map.of(
        "en", new Noun.Forms("certificate", "certificates", Map.of(NounFact.ARTICLE, "a")),
        "nl", new Noun.Forms("certificaat", "certificaten", Map.of(NounFact.GENDER, "neuter"))));

    @Override public @NonNull Noun noun() { return NOUN; }

    @Override
    public Identifier getModelId() { return MODEL_ID; }

    @Override
    public Field<?, ?> getPrimaryKeyField() { return ID; }

    @Override
    public String getModelName() { return "Certificate"; }

    @Override
    public String getTableName() { return "certificates"; }

    @Override
    public Schema getSchema() { return SCHEMA; }

    /** @return the stored requester, or null for an unattended order or a pair naming no known principal */
    public static @Nullable PrincipalRef requesterOf(@NonNull Row certificate) {
        return REQUESTER.read(certificate);
    }

    /** Stores {@code requester} in {@link #REQUESTER}, both columns null for an unattended order. */
    public static void setRequester(@NonNull Row certificate, @Nullable PrincipalRef requester) {
        REQUESTER.write(certificate, requester);
    }

    public static final HistoryBehaviour HISTORY = SCHEMA.addBehaviour(HistoryBehaviour.optional().changes());
}
