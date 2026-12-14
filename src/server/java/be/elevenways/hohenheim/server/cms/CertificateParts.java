package be.elevenways.hohenheim.server.cms;

import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimSlugs;
import be.elevenways.hohenheim.HohenheimSources;
import be.elevenways.hohenheim.HohenheimEndpoints;
import be.elevenways.hohenheim.HohenheimTemplateIds;
import be.elevenways.hohenheim.StateLineCell;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.server.tls.AcmeProblem;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import be.elevenways.hohenheim.server.tls.CertificatePem;
import be.elevenways.hohenheim.server.tls.CertificateStore;
import be.elevenways.hohenheim.server.tls.CertificateExpiry;
import be.elevenways.hohenheim.server.tls.AcmeService;
import be.elevenways.hohenheim.server.tls.UploadedCertificates;
import be.elevenways.hohenheim.server.tls.RenewalFailure;
import be.elevenways.hohenheim.server.ServerMain;
import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.server.auth.HohenheimAccess;
import be.elevenways.hohenheim.server.cluster.MoveForwards;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.typed.CoreTypes;
import be.elevenways.zenit.common.operation.Operation;
import be.elevenways.zenit.common.operation.OperationInput;
import be.elevenways.zenit.common.operation.SubjectArity;
import be.elevenways.zenit.common.operation.SubjectType;
import be.elevenways.zenit.server.operation.RowDeleteOperations;
import be.elevenways.protoblast.common.i18n.wording.Wording;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.cms.common.action.ActionPlacement;
import be.elevenways.zenit.cms.common.action.ConfirmationSpec;
import be.elevenways.zenit.cms.common.action.PanelAction;
import be.elevenways.zenit.cms.common.resource.DeleteConfirmation;
import be.elevenways.zenit.cms.common.resource.PanelResource;
import be.elevenways.zenit.cms.common.resource.RecordOverview;
import be.elevenways.zenit.cms.common.resource.RecordHealth;
import be.elevenways.zenit.cms.common.resource.ResourceFieldBinding;
import be.elevenways.zenit.cms.common.resource.ResourceForm;
import be.elevenways.zenit.cms.common.resource.ResourceHealth;
import be.elevenways.zenit.cms.common.resource.ResourceList;
import be.elevenways.zenit.cms.common.resource.ResourceMutations;
import be.elevenways.zenit.cms.common.resource.ResourceReads;
import be.elevenways.zenit.cms.common.resource.ResourceTabs;
import be.elevenways.zenit.cms.common.resource.HeldRecords;
import be.elevenways.zenit.server.peer.KeptRow;
import be.elevenways.zenit.cms.common.schema.ColumnSpec;
import be.elevenways.zenit.cms.common.schema.FilterSpec;
import be.elevenways.zenit.cms.common.schema.SortSpec;
import be.elevenways.zenit.cms.common.schema.TableSpec;
import be.elevenways.zenit.common.data.RowScope;
import be.elevenways.zenit.common.edit.EditView;
import be.elevenways.zenit.common.edit.FieldAccess;
import be.elevenways.zenit.common.edit.FieldGroup;
import be.elevenways.zenit.common.edit.FieldLabels;
import be.elevenways.zenit.common.edit.FormSpec;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.field.DateTimeField;
import be.elevenways.zenit.common.orm.field.StringField;
import be.elevenways.zenit.common.orm.field.attributes.FieldAttributes;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.criteria.CompositeCriteria;
import be.elevenways.zenit.common.orm.query.criteria.CompositeOperator;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.ui.Icon;
import be.elevenways.zenit.common.validation.Violations;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static be.elevenways.hohenheim.RawValues.trimmed;

/**
 * TLS certificates: manual PEM uploads plus Let's Encrypt requests (via the
 * request page linked from the header). The internal ACME account row is
 * scoped out of every list/load.
 * UI copy retains the certificate catalog; names and coverage remain user data.
 *
 * @author Jelle De Loecker
 * @since 0.9.0
 */
public final class CertificateParts {

    /**
     * Every certificate but the internal ACME account row and the rows this server keeps only for a move's forward
     * (their code given up, deleted at the forward's end: MoveForwards.keptCertificates); the /manage scope narrows
     * this same base.
     */
    public static final RowScope ROWS = RowScope.within(CertificateParts::listed);

    /** @return the criteria of {@link #ROWS}, read per query: a forward's kept rows change as forwards end */
    private static @NonNull Criteria listed() {
        Set<Integer> kept = MoveForwards.keptCertificates();
        return kept.isEmpty() ? HohenheimSources.notTheAcmeAccountRow() : new CompositeCriteria(
            CompositeOperator.AND, HohenheimSources.notTheAcmeAccountRow(), CertificateModel.ID.notIn(kept));
    }

    /**
     * An uploaded certificate's create and a stored one's change through the certificate page's own form: its listed
     * name, its chain and key where Hohenheim holds the key, and its renewal switch, which only a change takes.
     */
    public static final PanelRecordWrites WRITES = PanelRecordWrites.of("certificate", CertificateModel.MODEL_ID,
            CertificateOperations.CERTIFICATE, CertificateModel.ID, HohenheimSlugs.CERTIFICATES)
        .setting("name", CertificateModel.NICE_NAME)
        .settings(List.of(CertificateModel.CERTIFICATE_PEM, CertificateModel.PRIVATE_KEY_PEM))
        .changeOnly(List.of(CertificateModel.AUTO_RENEW))
        .build();

    /** Canonical O2 delete: the same model removal and hooks as the generated legacy verb. */
    public static final Operation<Row, Void, Integer> DELETE = RowDeleteOperations.delete(CertificateModel.REF,
        SubjectArity.ONE, HohenheimSources.OPERATOR);

    /** The certificate list's state column. */
    static final String STATE_COLUMN = "state";

    /** The names a certificate covers besides its own name: the name column's second line. */
    static final String OTHER_NAMES_COLUMN = "other_names";

    /** Who holds the key, said only when it is not Hohenheim: the provider column's second line. */
    static final String KEY_CUSTODY_COLUMN = "key_custody";

    private CertificateParts() {}
    /**
     * Display-only form entries: VIRTUAL string fields, never schema columns.
     *
     * AIDEV-NOTE: the stored columns cannot be shown directly here. A readonly entry
     * renders its raw value and NOTHING when that value is null, which is what left the
     * renewal panel with three labels above empty boxes and the DNS publisher with a
     * label, a description and no control at all. These carry an already-resolved
     * sentence instead, so an absent value reads "None" / "Not scheduled" rather than as
     * a rendering bug. They are bound {@code alwaysReadonly} below, so the submit
     * pipeline strips them before any write and the missing columns are never touched.
     */
    private static final StringField COVERED_NAMES_DISPLAY = displayField("covered_names_display",
        "cert_domain_names", "coverage");
    private static final StringField EXPIRY_DISPLAY = displayField("expiry_display",
        "cert_expires_on", "coverage");
    private static final StringField CHALLENGE_DISPLAY = displayField("challenge_type_display",
        "cert_challenge_type", "renewal");
    private static final StringField DNS_PUBLISHER_DISPLAY = displayField("dns_publisher_display",
        "cert_dns_publisher", "renewal");
    private static final StringField RENEWAL_ERROR_DISPLAY = displayField("renewal_error_display",
        "cert_renewal_error", "renewal");
    private static final StringField NEXT_ATTEMPT_DISPLAY = displayField("next_attempt_display",
        "cert_next_attempt_at", "renewal");
    /**
     * The TXT records a manual DNS-01 order waits for; "Verify DNS and finish" continues it once they are published.
     */
    private static final StringField DNS_RECORDS_DISPLAY = displayField("dns_records_display",
        "cert_dns_records", "coverage");

    private static final FormSpec ADMIN_FORM = FormSpec.builder()
        // The create is the upload ("Get a certificate" orders one, "Upload a certificate" saves
        // your own); the header's request action stands beside it.
        .createTitle(HohenheimMicrocopy.CERTIFICATE.of("create_title"))
        .add(CertificateModel.NICE_NAME)
        .add(CertificateModel.CERTIFICATE_PEM)
        .add(CertificateModel.PRIVATE_KEY_PEM)
        .add(CertificateModel.AUTO_RENEW)
        .add(CertificateModel.KEY_HOLDER)
        .add(COVERED_NAMES_DISPLAY)
        .add(DNS_RECORDS_DISPLAY)
        .add(EXPIRY_DISPLAY)
        .add(CHALLENGE_DISPLAY)
        .add(DNS_PUBLISHER_DISPLAY)
        .add(RENEWAL_ERROR_DISPLAY)
        .add(CertificateModel.ERROR_COUNT)
        .add(NEXT_ATTEMPT_DISPLAY)
        // AIDEV-NOTE: coverage and renewal are STATUS the ACME machinery writes, never
        // authored here, so they sit in the side column beside the name and the key
        // material an operator actually edits (and reads first on the overview).
        .group(FieldGroup.of("coverage", HohenheimMicrocopy.CERTIFICATE.of("coverage"))
            .inSidebar())
        .group(FieldGroup.of("renewal", HohenheimMicrocopy.CERTIFICATE.of("renewal_status"))
            .inSidebar())
        .build();

    /** One virtual read-only entry: a label from the field catalog, no column behind it. */
    private static @NonNull StringField displayField(@NonNull String name, @NonNull String labelKey,
                                                     @NonNull String group) {
        return StringField.builder().name(name)
            .visibleIn(EditView.EDIT, EditView.DETAIL)
            .attribute(FieldAttributes.GROUP, group)
            .label(HohenheimMicrocopy.HOHENHEIM_FIELD.of(labelKey))
            .build();
    }

    /**
     * The operator's Certificates list's declaration of every linked server's certificates: as each server told them
     * (CertificateStates: the listed columns of each, never its chain or key, with its state line and verdict),
     * revived as certificate rows this list's own cells draw; a silent server's say when it last answered.
     *
     * AIDEV-NOTE: a held certificate opens nothing yet and offers no action (download, renew, delete): its state never
     * reads this server's certificate store under its id, which names another server's certificate.
     */
    private static final HeldRecords<Row> HELD = ClusterLists.declareRows(HohenheimIds.id("certificate"),
            access -> List.copyOf(ClusterLists.rows(Models.get(CertificateModel.class), CertificateStates.KIND)),
            "held_band_certificates", "list_certificate_count")
        .cells(CertificateParts::heldCell)
        .health(CertificateParts::heldHealth)
        .build();

    private static final TableSpec<Row> ADMIN_TABLE = TableSpec.<Row>builder()
        // AIDEV-NOTE: eight visible columns down to six. The first pairs answer ONE
        // question in one cell -- what does it cover, why is it in this state -- while
        // every date stands alone, because a subtext line is not sortable.
        .column(ColumnSpec.fromField(CertificateModel.NICE_NAME).filterable().subtext(OTHER_NAMES_COLUMN).build())
        .column(otherNamesColumn())
        .column(ColumnSpec.fromField(CertificateModel.DOMAIN_NAMES_TEXT).filterable().hidden().build())
        // A certificate ordered from its requester's own signing request says so under its provider: Hohenheim holds no
        // key for it, so it serves nobody here and offers no key bundle.
        .column(ColumnSpec.fromField(CertificateModel.PROVIDER).filterable().subtext(KEY_CUSTODY_COLUMN).build())
        .column(keyCustodyColumn())
        .column(ColumnSpec.fromField(CertificateModel.KEY_HOLDER).filterable().hidden().build())
        // The state in words (failing, waiting for a DNS record, works and for how long), the column an operator
        // scans first; the stored status stays in the picker and the filter strip.
        .column(stateColumn())
        .column(ColumnSpec.fromField(CertificateModel.STATUS).filterable().hidden().build())
        .column(ColumnSpec.fromField(CertificateModel.RENEWAL_ERROR).filterable().hidden().build())
        .column(ColumnSpec.fromField(CertificateModel.CHALLENGE_TYPE).filterable().hidden().build())
        .column(ColumnSpec.fromField(CertificateModel.DNS_PUBLISHER).hidden().build())
        // AIDEV-NOTE: expiry once carried next_attempt_at as its subtext; the next
        // attempt became a column of its own instead, which is what makes it sortable:
        // "which renewal runs next" was previously unaskable. (The date cells ride the
        // shared datetime cell with dateStyle(ABSOLUTE) now, not a renderer partial.)
        .column(dateColumn(CertificateModel.ISSUED_ON).hidden().build())
        .column(dateColumn(CertificateModel.EXPIRES_ON).filterable().build())
        // Hidden by default since the date cells became two-line (stamp over relative):
        // the list still ran past a 1440px viewport, and the next attempt only carries
        // information while a renewal is failing, which Status already says.
        .column(dateColumn(CertificateModel.NEXT_ATTEMPT_AT).hidden().build())
        .column(ColumnSpec.fromField(CertificateModel.ERROR_COUNT).hidden().build())
        // Created at is in the picker, not the default view: measured on robbedoes after
        // the two-line date cells, the list still ran 73px past a 1440px viewport with it,
        // and a certificate list is read by "what expires next", so that is the sort.
        .column(dateColumn(CertificateModel.CREATED_AT).filterable().hidden().build())
        .filter(FilterSpec.leaf(CertificateModel.NICE_NAME, CoreTypes.CONTAINS)
            .label(FieldLabels.labelFor(CertificateModel.NICE_NAME)).build())
        .filter(FilterSpec.leaf(CertificateModel.PROVIDER, CoreTypes.EQUALS)
            .label(FieldLabels.labelFor(CertificateModel.PROVIDER)).build())
        .filter(FilterSpec.leaf(CertificateModel.KEY_HOLDER, CoreTypes.EQUALS)
            .label(FieldLabels.labelFor(CertificateModel.KEY_HOLDER)).build())
        .filter(FilterSpec.leaf(CertificateModel.DOMAIN_NAMES_TEXT, CoreTypes.CONTAINS)
            .label(FieldLabels.labelFor(CertificateModel.DOMAIN_NAMES_TEXT)).build())
        .filter(FilterSpec.leaf(CertificateModel.STATUS, CoreTypes.EQUALS)
            .label(FieldLabels.labelFor(CertificateModel.STATUS)).build())
        .filter(FilterSpec.leaf(CertificateModel.EXPIRES_ON, CoreTypes.BETWEEN, CoreTypes.GTE, CoreTypes.LTE)
            .label(FieldLabels.labelFor(CertificateModel.EXPIRES_ON)).build())
        .filter(FilterSpec.leaf(CertificateModel.CREATED_AT, CoreTypes.BETWEEN, CoreTypes.GTE, CoreTypes.LTE)
            .label(FieldLabels.labelFor(CertificateModel.CREATED_AT)).build())
        .defaultSort(SortSpec.asc(CertificateModel.EXPIRES_ON.getName()))
        .build();

    /** The hidden column behind the name's second line, {@link #otherNames}. */
    private static @NonNull ColumnSpec otherNamesColumn() {
        return ColumnSpec.virtual(OTHER_NAMES_COLUMN, HohenheimMicrocopy.CERTIFICATE.of("other_names_column")).hidden()
            .build();
    }

    /**
     * The names a certificate covers besides the name it is listed by, so a certificate named after its one domain
     * does not repeat it under itself.
     *
     * @return the other names comma-joined, or null when it covers none
     */
    static @Nullable String otherNames(@NonNull Row cert) {
        String name = cert.get(CertificateModel.NICE_NAME);
        List<String> others = new ArrayList<>();
        for (String covered : CertificateCoverage.namesOf(cert)) {
            if (name == null || !covered.equalsIgnoreCase(name.trim())) {
                others.add(covered);
            }
        }
        return others.isEmpty() ? null : String.join(", ", others);
    }

    /** The hidden column behind the provider's second line, {@link #keyCustody}. */
    private static @NonNull ColumnSpec keyCustodyColumn() {
        return ColumnSpec.virtual(KEY_CUSTODY_COLUMN, HohenheimMicrocopy.CERTIFICATE.of("key_custody_column")).hidden()
            .build();
    }

    /** @return "Key held by the requester" for a certificate whose requester holds the key, null when Hohenheim does */
    static @Nullable String keyCustody(@NonNull Row cert) {
        return CertificateModel.keyHeldHere(cert) ? null : copy("key_held_by_requester");
    }

    /** The certificate's state column: a word and a line, {@link #stateCell}. */
    private static @NonNull ColumnSpec stateColumn() {
        return ColumnSpec.virtual(STATE_COLUMN, HohenheimMicrocopy.CERTIFICATE.of("state_column"))
            .renderer(HohenheimTemplateIds.CELL_STATE_LINE).build();
    }

    /**
     * What a certificate's state means to an operator, in a word and a line: a failing renewal and how long the
     * certificate still holds, a manual DNS order waiting for its record, one not issued yet, expired, stored as
     * working but not loaded by the proxy, expiring inside the expiry alert's window, or that it works and until when.
     *
     * AIDEV-NOTE: THE certificate state: the Certificates list, the dashboard's Certificates tile (a state that is not
     * {@link CertificateState#WORKS} needs a look) and the expiring item's window
     * ({@link AcmeService#EXPIRY_ALERT_DAYS}) read it, so the list never says "Works" beside a dashboard that counts
     * the certificate as needing a look. A renewal that failed is "failing" even while the old certificate still serves
     * (status active with an error count): that is the one an operator must act on before it expires; its last error
     * rides along as the cell's note. A stored active row the proxy did not load serves nobody, whatever
     * its expiry says.
     */
    static @NonNull StateLineCell stateCell(@NonNull Row cert) {
        return stateCell(cert, CertificateCoverage.loaded(cert));
    }

    /** {@link #stateCell(Row)} with whether the running proxy loaded the row. */
    static @NonNull StateLineCell stateCell(@NonNull Row cert, boolean loaded) {
        String status = cert.get(CertificateModel.STATUS);
        Integer errorCount = cert.get(CertificateModel.ERROR_COUNT);
        int errors = errorCount == null ? 0 : errorCount;
        Instant expires = cert.get(CertificateModel.EXPIRES_ON);
        Long days = expires == null ? null : CertificateExpiry.daysLeft(expires);
        if (CertificateModel.STATUS_ERROR.equals(status) || errors > 0) {
            Microcopy detail = days == null
                ? HohenheimMicrocopy.CERTIFICATE.of("state_failing_unissued")
                    .withArg("count", Math.max(errors, 1))
                : HohenheimMicrocopy.CERTIFICATE.of("state_failing_detail")
                    .withArg("count", Math.max(errors, 1)).withArg("expiry", CertificateExpiry.inSentence(expires));
            return StateLineCell.of(CertificateState.RENEWAL_FAILING, detail).withNote(failureWords(cert));
        }
        if (CertificateModel.STATUS_PENDING.equals(status)) {
            boolean manualDns = CertificateModel.CHALLENGE_DNS.equals(cert.get(CertificateModel.CHALLENGE_TYPE))
                && CertificateModel.DNS_PUBLISHER_MANUAL.equals(cert.get(CertificateModel.DNS_PUBLISHER));
            return manualDns
                ? StateLineCell.of(CertificateState.WAITING_DNS,
                    HohenheimMicrocopy.CERTIFICATE.of("state_waiting_dns_detail"))
                : StateLineCell.of(CertificateState.ISSUING, HohenheimMicrocopy.CERTIFICATE.of("state_issuing_detail"));
        }
        if (days != null && days < 0) {
            return StateLineCell.of(CertificateState.EXPIRED, CertificateExpiry.of(expires));
        }
        // A certificate whose requester holds the key is never loaded, by construction: not loaded is its normal state.
        if (!loaded && CertificateModel.keyHeldHere(cert)) {
            return StateLineCell.of(CertificateState.NOT_LOADED,
                HohenheimMicrocopy.CERTIFICATE.of("state_not_loaded_detail"));
        }
        boolean renews = Boolean.TRUE.equals(cert.get(CertificateModel.AUTO_RENEW))
            && CertificateModel.PROVIDER_LETSENCRYPT.equals(cert.get(CertificateModel.PROVIDER));
        if (days != null && days <= AcmeService.EXPIRY_ALERT_DAYS) {
            return StateLineCell.of(CertificateState.EXPIRING, HohenheimMicrocopy.CERTIFICATE
                .of(renews ? "state_expiring_renews_detail" : "state_expiring_upload_detail")
                .withArg("expiry", CertificateExpiry.inSentence(expires)));
        }
        Microcopy valid = days == null ? null
            : renews
                // The list's Expires column and the record's own expiry say when; the state says only that it renews.
                ? HohenheimMicrocopy.CERTIFICATE.of("state_renews_detail")
                : CertificateExpiry.of(expires);
        return StateLineCell.of(CertificateState.WORKS, valid);
    }

    /**
     * The last failed issuance or renewal in plain words, with when it failed when that is known; the raw reason stays
     * the health band's technical detail.
     *
     * @return the words, null when the certificate's last issuance or renewal did not fail
     */
    static @Nullable Microcopy failureWords(@NonNull Row cert) {
        RenewalFailure failure = RenewalFailure.of(cert);
        if (failure == null) {
            return null;
        }
        return failure.at() == null
            ? HohenheimMicrocopy.CERTIFICATE.of("last_renewal_failed").withArg("reason", failure.sentence())
            : HohenheimMicrocopy.CERTIFICATE.of("last_renewal_failed_at").withArg("reason", failure.sentence())
                .withArg("when", failure.at());
    }

    /**
     * The certificate's verdict for its record page and the dashboard's health reads: its state's tone and words; a
     * failing Let's Encrypt renewal offers "Renew now" and keeps the raw failure as its technical detail.
     */
    static @NonNull RecordHealth health(@NonNull Row cert) {
        RenewalFailure failure = RenewalFailure.of(cert);
        if (failure != null) {
            RecordHealth failing = CertificateState.RENEWAL_FAILING.health().detail(failureWords(cert))
                .technical(Microcopy.literal(failure.reason()));
            return CertificateModel.PROVIDER_LETSENCRYPT.equals(cert.get(CertificateModel.PROVIDER))
                ? failing.fixedBy(CertificateOperations.RENEW.id()) : failing;
        }
        StateLineCell cell = stateCell(cert);
        return CertificateState.ofToken(cell.state()).health().detail(cell.detail());
    }

    /**
     * @return the names of the certificate's stored columns its list reads, which a server tells its master of each
     *         of its certificates (CertificateStates); never a chain, key or signing request, which no column shows
     */
    static @NonNull List<String> toldColumns() {
        Map<String, ?> fields = Models.get(CertificateModel.class).getSchema().getFields();
        List<String> columns = new ArrayList<>(List.of(CertificateModel.ID.getName()));
        for (ColumnSpec column : ADMIN_TABLE.columns()) {
            if (column.source() != null && fields.containsKey(column.source().getName())
                    && !columns.contains(column.source().getName())) {
                columns.add(column.source().getName());
            }
        }
        return columns;
    }

    /** @return a held certificate's cell, from its told columns and state; null where nothing is known */
    private static @Nullable Object heldCell(@NonNull Row row, @NonNull ColumnSpec column) {
        KeptRow cert = (KeptRow) row;
        if (STATE_COLUMN.equals(column.name())) {
            return ClusterLists.toldState(cert);
        }
        if (!cert.readable()) {
            return CertificateModel.NICE_NAME.getName().equals(column.name()) ? cert.title() : null;
        }
        if (OTHER_NAMES_COLUMN.equals(column.name())) {
            return otherNames(cert);
        }
        if (KEY_CUSTODY_COLUMN.equals(column.name())) {
            return keyCustody(cert);
        }
        Object names = namesCell(cert, column);
        return names != null ? names : column.source() == null ? null : cert.get(column.source().getName());
    }

    /** @return a held certificate's verdict as its server told it; a silent or unreadable one says so */
    private static @Nullable RecordHealth heldHealth(@NonNull Row row) {
        return ClusterLists.toldHealth((KeptRow) row);
    }

    /**
     * A sortable date column reading absolute-first: the framework's own
     * datetime cell with {@code ColumnSpec.dateStyle(ABSOLUTE)} -- these
     * columns are planned against the calendar, not against "how long ago".
     */
    private static ColumnSpec.@NonNull Builder dateColumn(@NonNull DateTimeField field) {
        return ColumnSpec.fromField(field).sortable().dateStyle(ColumnSpec.DateStyle.ABSOLUTE);
    }

    /** Full installation surface: PEM authoring, read-first overview, and the canonical delete. */
    public static @NonNull PanelResource<Row> admin() {
        return entry(HohenheimIds.id("certificate"))
            .scope(ROWS)
            .reads(ResourceReads.rows().mapCells(CertificateParts::namesCell)
                .mapValues(Set.of(COVERED_NAMES_DISPLAY.getName(), DNS_RECORDS_DISPLAY.getName(),
                EXPIRY_DISPLAY.getName(),
                CHALLENGE_DISPLAY.getName(), DNS_PUBLISHER_DISPLAY.getName(), RENEWAL_ERROR_DISPLAY.getName(),
                NEXT_ATTEMPT_DISPLAY.getName()), CertificateParts::displayValues))
            .list(ResourceList.rows(ADMIN_TABLE).chrome(CmsSupport.WIDE_LIST.withNoticeOverRows(true)).facets()
                .ruleFilters()
                .held(HELD)
                .notice(HELD::notice)
                .toolNote(access -> HELD.counted(access, Models.get(CertificateModel.class).find()
                    .where(HohenheimSources.notTheAcmeAccountRow()).count()))
                .search(CertificateModel.NICE_NAME, CertificateModel.DOMAIN_NAMES_TEXT)
                .computed(Objects.requireNonNull(ADMIN_TABLE.column(STATE_COLUMN)), (row, request) -> stateCell(row))
                .computed(Objects.requireNonNull(ADMIN_TABLE.column(OTHER_NAMES_COLUMN)),
                    (row, request) -> otherNames(row))
                .computed(Objects.requireNonNull(ADMIN_TABLE.column(KEY_CUSTODY_COLUMN)),
                    (row, request) -> keyCustody(row))
                .build())
            .form(ResourceForm.<Row>of(ADMIN_FORM).bindings(fieldBindings()).wideRecordPages()
                .landingTab(RecordOverview.SLUG).build())
            .writes(ResourceMutations.rows().create(call -> create(call.values()))
                .update(call -> { update(call.record(), call.values(), call.merged()); return null; })
                .delete(DELETE).build())
            .deleteConfirmation(DeleteConfirmation.<Row>of(deleteConfirmation())
                .forRow((row, request) -> deleteConfirmationFor(row)))
            .actions(actions())
            .health(ResourceHealth.of((cert, access) -> health(cert)))
            // AIDEV-NOTE: parity is the tab contract here: the legacy twin offered no contributed access tab.
            .tabs(ResourceTabs.<Row>of(List.of(RecordOverview.<Row>fields())).withHistory())
            .build();
    }

    /** Status-only tenant twin: its form contains no PEM, and it declares no write or download. */
    public static @NonNull PanelResource<Row> manage() {
        FormSpec form = FormSpec.builder().add(CertificateModel.NICE_NAME).add(CertificateModel.DOMAIN_NAMES_TEXT)
            .add(CertificateModel.STATUS).add(CertificateModel.EXPIRES_ON).add(CertificateModel.RENEWAL_ERROR)
            .add(CertificateModel.KEY_HOLDER).build();
        List<ResourceFieldBinding> bindings = new ArrayList<>();
        for (var entry : form.entries()) {
            bindings.add(ResourceFieldBinding.of(entry.name(), FieldAccess.alwaysReadonly()));
        }
        TableSpec<Row> table = TableSpec.<Row>builder()
            .column(ColumnSpec.fromField(CertificateModel.NICE_NAME).subtext(OTHER_NAMES_COLUMN).build())
            .column(otherNamesColumn())
            .column(ColumnSpec.fromField(CertificateModel.DOMAIN_NAMES_TEXT).hidden().build())
            .column(stateColumn())
            .column(ColumnSpec.fromField(CertificateModel.STATUS).hidden().build())
            .column(ColumnSpec.fromField(CertificateModel.RENEWAL_ERROR).hidden().build())
            .column(ColumnSpec.fromField(CertificateModel.EXPIRES_ON).build())
            .defaultSort(SortSpec.desc(CertificateModel.EXPIRES_ON.getName())).build();
        // A Domains cluster member, in the sidebar of whoever its scope lists a certificate for: a tenant holding none
        // has no Certificates there (nor, holding nothing else of the cluster, its Domains).
        return ManageTwin.listed(entry(ManageTwin.id("certificate")), TenantScopes.CERTIFICATES, ResourceTabs.none(),
                access -> HohenheimAccess.isAdmin(access)
                    || HohenheimAccess.reachesAny(access, CertificateModel.MODEL_ID, HohenheimCapabilities.VIEW))
            .reads(ResourceReads.rows().mapCells(CertificateParts::namesCell))
            .list(ResourceList.rows(table).chrome(CmsSupport.WIDE_LIST).facets().ruleFilters()
                .search(CertificateModel.NICE_NAME, CertificateModel.DOMAIN_NAMES_TEXT)
                .computed(Objects.requireNonNull(table.column(STATE_COLUMN)), (row, request) -> stateCell(row))
                .computed(Objects.requireNonNull(table.column(OTHER_NAMES_COLUMN)), (row, request) -> otherNames(row))
                .build())
            .form(ResourceForm.<Row>of(form).bindings(bindings).wideRecordPages().build())
            .build();
    }

    /** The identity and nav placement both twins share. */
    private static PanelResource.@NonNull Builder<Row> entry(@NonNull Identifier id) {
        return PanelResource.builder(id, HohenheimSlugs.CERTIFICATES, SubjectType.record(CertificateModel.REF))
            .label(HohenheimMicrocopy.CERTIFICATE.of("plural"))
            .recordLabel(HohenheimMicrocopy.CERTIFICATE.of("singular"))
            .description(HohenheimMicrocopy.CERTIFICATE.of("nav_hint"))
            .icon(Icon.of("certificate")).navGroup(HohenheimPanel.NETWORK_GROUP).navOrder(20);
    }

    private static @NonNull ConfirmationSpec deleteConfirmation() {
        return DeleteConfirmation.body(HohenheimMicrocopy.CERTIFICATE.of("delete_confirm"));
    }

    /** The same warning NAMING the domains this certificate secures before its key is gone. */
    private static @NonNull ConfirmationSpec deleteConfirmationFor(@NonNull Row record) {
        String domains = DeleteImpact.join(CertificateCoverage.namesOf(record));
        if (domains.isEmpty()) {
            return deleteConfirmation();
        }
        return DeleteConfirmation.body(HohenheimMicrocopy.CERTIFICATE.of("delete_confirm_domains")
            .withArg("name", String.valueOf((Object) record.get(CertificateModel.NICE_NAME)))
            .withArg("domains", domains));
    }

    /**
     * Coverage and renewal diagnostics are written by the ACME machinery, never by hand. A certificate whose requester
     * holds the key has no key field at all, and its chain is the CA's: both are Hohenheim's to author only for a
     * certificate whose key it holds (an upload on the create form included).
     */
    private static @NonNull List<ResourceFieldBinding> fieldBindings() {
        return List.of(
            ResourceFieldBinding.of(CertificateModel.PRIVATE_KEY_PEM.getName(), FieldAccess.customRecordAware(
                (ctx, record) -> record instanceof Row row && !CertificateModel.keyHeldHere(row)
                    ? FieldAccess.Decision.HIDDEN : FieldAccess.Decision.EDITABLE)),
            ResourceFieldBinding.of(CertificateModel.CERTIFICATE_PEM.getName(), FieldAccess.customRecordAware(
                (ctx, record) -> record instanceof Row row && !CertificateModel.keyHeldHere(row)
                    ? FieldAccess.Decision.READONLY : FieldAccess.Decision.EDITABLE)),
            ResourceFieldBinding.of(CertificateModel.KEY_HOLDER.getName(), FieldAccess.alwaysReadonly()),
            ResourceFieldBinding.of(COVERED_NAMES_DISPLAY.getName(), FieldAccess.alwaysReadonly()),
            ResourceFieldBinding.of(DNS_RECORDS_DISPLAY.getName(), FieldAccess.alwaysReadonly()),
            ResourceFieldBinding.of(EXPIRY_DISPLAY.getName(), FieldAccess.alwaysReadonly()),
            ResourceFieldBinding.of(CHALLENGE_DISPLAY.getName(), FieldAccess.alwaysReadonly()),
            ResourceFieldBinding.of(DNS_PUBLISHER_DISPLAY.getName(), FieldAccess.alwaysReadonly()),
            ResourceFieldBinding.of(RENEWAL_ERROR_DISPLAY.getName(), FieldAccess.alwaysReadonly()),
            ResourceFieldBinding.of(CertificateModel.ERROR_COUNT.getName(), FieldAccess.alwaysReadonly()),
            ResourceFieldBinding.of(NEXT_ATTEMPT_DISPLAY.getName(), FieldAccess.alwaysReadonly()));
    }

    /**
     * The names a certificate covers as a list cell reads them ("starfleet.life, www.starfleet.life"): the stored text
     * is comma-joined data, which the name column's subtext would otherwise print verbatim.
     */
    private static @Nullable Object namesCell(@NonNull Row cert, @NonNull ColumnSpec column) {
        return CertificateModel.DOMAIN_NAMES_TEXT.getName().equals(column.name())
            ? String.join(", ", CertificateCoverage.namesOf(cert)) : null;
    }

    /**
     * Fill the display-only entries: what this certificate covers, when it expires, and
     * why the last renewal did or did not happen -- each as a sentence that says
     * something when the underlying column is empty.
     */
    private static @NonNull Map<String, Object> displayValues(@NonNull Row row,
                                                             @NonNull Map<String, Object> base) {
        Map<String, Object> values = new LinkedHashMap<>(base);
        List<String> names = CertificateCoverage.namesOf(row);
        values.put(COVERED_NAMES_DISPLAY.getName(),
            names.isEmpty() ? copy("coverage_none") : String.join(", ", names));
        values.put(DNS_RECORDS_DISPLAY.getName(), dnsRecordsText(row));
        values.put(EXPIRY_DISPLAY.getName(), instantText(row.get(CertificateModel.EXPIRES_ON),
            copy("expiry_none")));
        values.put(CHALLENGE_DISPLAY.getName(), orNone(
            CmsSupport.enumLabel(CertificateModel.CHALLENGE_TYPE, row.get(CertificateModel.CHALLENGE_TYPE))));
        values.put(DNS_PUBLISHER_DISPLAY.getName(), orNone(
            CmsSupport.enumLabel(CertificateModel.DNS_PUBLISHER, row.get(CertificateModel.DNS_PUBLISHER))));
        Microcopy failure = failureWords(row);
        values.put(RENEWAL_ERROR_DISPLAY.getName(), failure == null ? copy("value_none")
            : CmsSupport.resolvedTextOrDefault(failure));
        Integer errors = row.get(CertificateModel.ERROR_COUNT);
        values.put(CertificateModel.ERROR_COUNT.getName(), errors != null ? errors : 0);
        // "Not scheduled" beside an enabled auto-renew read like a fault; the absence sentence says what the schedule
        // will DO, which depends on the switch, and on a failure no retry changes.
        boolean renews = Boolean.TRUE.equals(row.get(CertificateModel.AUTO_RENEW));
        RenewalFailure lastFailure = RenewalFailure.of(row);
        values.put(NEXT_ATTEMPT_DISPLAY.getName(), instantText(row.get(CertificateModel.NEXT_ATTEMPT_AT),
            copy(renews ? "next_attempt_auto" : lastFailure != null
                && !AcmeProblem.of(lastFailure.reason()).retriedByItself() ? "next_attempt_not_retried"
                : "next_attempt_manual")));
        return values;
    }

    /** The waiting manual DNS-01 order's records as "name TXT value" entries, or the sentence that none waits. */
    private static @NonNull String dnsRecordsText(@NonNull Row row) {
        List<String> records = waitingDnsRecords(row.get(CertificateModel.ID));
        return records.isEmpty() ? copy("dns_records_none") : String.join("; ", records);
    }

    /** @return the TXT records a waiting manual DNS-01 order needs, "name TXT value" each; empty when none waits */
    public static @NonNull List<String> waitingDnsRecords(@Nullable Integer certificateId) {
        var proxy = ServerMain.getProxyServer();
        AcmeService.ManualDnsRequest pending = proxy == null || certificateId == null ? null
            : proxy.getAcmeService().manualDnsRequestFor(certificateId);
        List<String> records = new ArrayList<>();
        if (pending == null) return records;
        for (var record : pending.records()) records.add(record.name() + " TXT " + record.value());
        return records;
    }

    /** The moment on the reader's clock plus how long ago it was, or the absence sentence. */
    private static @NonNull String instantText(@Nullable Instant instant, @NonNull String absent) {
        if (instant == null) {
            return absent;
        }
        return CmsSupport.resolvedTextOrDefault(HohenheimMicrocopy.CERTIFICATE.of("moment_ago").withArg("at", instant)
            .withArg("ago", Wording.relative(CmsSupport.currentReader(), instant, Zenit.getMessageResolver())));
    }

    private static @NonNull String orNone(@Nullable Object value) {
        String text = trimmed(value);
        return text.isEmpty() ? copy("value_none") : text;
    }

    private static @NonNull String copy(@NonNull String key) {
        return CmsSupport.resolvedTextOrDefault(HohenheimMicrocopy.CERTIFICATE.of(key));
    }

    /** An uploaded certificate: refused unless its certificate and key both parse; reachable from tests. */
    static @NonNull Object create(@NonNull Map<String, Object> submitted) {
        Map<String, Object> values = CmsSupport.mutable(submitted);
        describe(values, validatePems(values, new OperationInput.Values(values), null));
        keepChainOnly(values);
        withoutCustody(values);
        String keyPem = trimmed(values.remove(CertificateModel.PRIVATE_KEY_PEM.getName()));
        Row row = Models.get(CertificateModel.class).createEmptyRow();
        values.forEach(row::set);
        // An upload is a certificate whose key Hohenheim holds: the custody's one writer stamps it.
        CertificateModel.keepKey(row, keyPem);
        row.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_CUSTOM);
        row.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        row.set(CertificateModel.AUTO_RENEW, false);
        Models.get(CertificateModel.class).save(row);
        return row.get(CertificateModel.ID);
    }

    private static void update(@NonNull Row existing, @NonNull Map<String, Object> submitted,
                               OperationInput.@NonNull Values merged) {
        Map<String, Object> values = CmsSupport.mutable(submitted);
        X509Certificate leaf = validatePems(values, merged, existing);
        withoutCustody(values);
        if (!CertificateModel.keyHeldHere(existing)) {
            // The requester's certificate: its chain is the CA's and its key is not here; the bindings keep both
            // readonly, and this write never carries them whatever reaches it.
            values.remove(CertificateModel.CERTIFICATE_PEM.getName());
            values.remove(CertificateModel.PRIVATE_KEY_PEM.getName());
        }
        if (values.containsKey(CertificateModel.CERTIFICATE_PEM.getName())) {
            describe(values, leaf);
        }
        keepChainOnly(values);
        refuseUnrenewable(existing, values);
        values.forEach(existing::set);
        Models.get(CertificateModel.class).save(existing);
    }

    /**
     * A renewal switch turned on where nothing would renew is refused, never stored as off while the call answers it
     * changed (F52): an upload has no order to repeat, a hand-published DNS-01 order needs its operator each time.
     *
     * @throws Violations {@code cert_auto_renew_upload} or {@code cert_auto_renew_manual_dns} naming auto_renew
     */
    private static void refuseUnrenewable(@NonNull Row existing, @NonNull Map<String, Object> values) {
        if (!Boolean.TRUE.equals(values.get(CertificateModel.AUTO_RENEW.getName()))) return;
        String refusal = !CertificateModel.PROVIDER_LETSENCRYPT.equals(existing.get(CertificateModel.PROVIDER))
            ? "cert_auto_renew_upload"
            : CertificateModel.DNS_PUBLISHER_MANUAL.equals(existing.get(CertificateModel.DNS_PUBLISHER))
            ? "cert_auto_renew_manual_dns" : null;
        if (refusal != null) {
            throw Violations.ofField(CertificateModel.AUTO_RENEW.getName(), true,
                HohenheimMicrocopy.VIOLATIONS.of(refusal));
        }
    }

    /** Drops the custody columns from a write: only CertificateModel's keepKey and keepSigningRequest set them. */
    private static void withoutCustody(@NonNull Map<String, Object> values) {
        values.remove(CertificateModel.KEY_HOLDER.getName());
        values.remove(CertificateModel.SIGNING_REQUEST_PEM.getName());
    }

    /**
     * What an uploaded certificate says about itself, stored beside it: the names it covers and when it was issued and
     * expires, which the list's state, the expiry alert and the HTTPS cells read.
     *
     * AIDEV-NOTE: an upload once stored none of these, so it read "Works" with no expiry, never "Expiring",
     * and covered no name in the stored rows.
     */
    private static void describe(@NonNull Map<String, Object> values, @Nullable X509Certificate leaf) {
        if (leaf == null) {
            return;
        }
        values.put(CertificateModel.DOMAIN_NAMES_TEXT.getName(), String.join(",", CertificateStore.hostnamesOf(leaf)));
        values.put(CertificateModel.ISSUED_ON.getName(), leaf.getNotBefore().toInstant());
        values.put(CertificateModel.EXPIRES_ON.getName(), leaf.getNotAfter().toInstant());
    }

    /**
     * A submitted certificate text is stored as its CERTIFICATE blocks only: a key pasted with it is the key field's
     * value, kept in its encrypted column, never in the plain certificate column.
     */
    private static void keepChainOnly(@NonNull Map<String, Object> values) {
        if (values.get(CertificateModel.CERTIFICATE_PEM.getName()) instanceof String pem) {
            values.put(CertificateModel.CERTIFICATE_PEM.getName(), CertificatePem.chainText(pem));
        }
    }

    /**
     * All three parts must be present and parseable, submitted or stored; a submitted certificate or key is judged in
     * full ({@link UploadedCertificates#check}: key match, chain order, validity).
     *
     * AIDEV-NOTE: the three parts are read off the MERGED record. The inline cell lane hands updateRow a map holding
     * EXACTLY ONE entry, so demanding all three off that map refused every partial write with "cert_fields_required"
     * -- about a certificate body that was sitting in the row all along. Re-parsing the stored PEMs on an unrelated
     * edit is deliberate: they are the record's whole point, and a row that cannot parse must not be saved further.
     * Only a NEW body is judged in full, which is the one "only if sent" read here: an expired Let's Encrypt row must
     * stay editable (its auto-renew switch is how it is repaired).
     *
     * @param coerced the entries this write carries
     * @param merged the record's stored values with the submission over them, the create's own values on a create
     * @param existing the stored certificate, or null on a create
     * @return the certificate's leaf (the first in the PEM)
     */
    private static @Nullable X509Certificate validatePems(@NonNull Map<String, Object> coerced,
                                                          OperationInput.@NonNull Values merged,
                                                          @Nullable Row existing) {
        String certPem = trimmed(merged.get(CertificateModel.CERTIFICATE_PEM.getName()));
        String keyPem = trimmed(merged.get(CertificateModel.PRIVATE_KEY_PEM.getName()));
        String name = trimmed(merged.get(CertificateModel.NICE_NAME.getName()));
        if (existing != null && !CertificateModel.keyHeldHere(existing)) {
            // Its requester holds the key and the CA wrote the chain: neither is authored here (both bound readonly),
            // so only the name is required and the stored chain is what describes it.
            if (name.isEmpty()) {
                throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("cert_fields_required"));
            }
            return certPem.isEmpty() ? null : UploadedCertificates.leafOf(certPem);
        }
        if (name.isEmpty() || certPem.isEmpty() || keyPem.isEmpty()) {
            throw Violations.ofForm(HohenheimMicrocopy.VIOLATIONS.of("cert_fields_required"));
        }
        if (existing == null || coerced.containsKey(CertificateModel.CERTIFICATE_PEM.getName())
                || coerced.containsKey(CertificateModel.PRIVATE_KEY_PEM.getName())) {
            return UploadedCertificates.check(certPem, keyPem, null).leaf();
        }
        return UploadedCertificates.leafOf(certPem);
    }


    private static @NonNull List<PanelAction<Row>> actions() {
        List<PanelAction<Row>> actions = new ArrayList<>();
        // The public chain is no credential: any admin read may fetch it, beside the bundle that carries the key.
        actions.add(PanelAction.<Row>link(HohenheimIds.id("download_certificate_chain"), ActionPlacement.ROW)
            .label(HohenheimMicrocopy.CERTIFICATE.of("download_chain"))
            .icon(Icon.of("link"))
            .route((row, request) -> HohenheimEndpoints.CERTIFICATES_CHAIN_DOWNLOAD
                .with(HohenheimEndpoints.CERT_ID, row.get(CertificateModel.ID)))
            .shownWhen((row, access) -> !trimmed(row.get(CertificateModel.CERTIFICATE_PEM)).isEmpty())
            .inlineInRow(false)
            .build());
        actions.add(PanelAction.<Row>link(HohenheimIds.id("download_certificate"), ActionPlacement.ROW)
            .label(HohenheimMicrocopy.CERTIFICATE.of("download"))
            .icon(Icon.of("download"))
            .route((row, request) -> HohenheimEndpoints.CERTIFICATES_DOWNLOAD
                .with(HohenheimEndpoints.CERT_ID, row.get(CertificateModel.ID)))
            // No key here, no bundle: a certificate whose requester holds the key offers its chain alone.
            .shownWhen((row, access) -> CertificateModel.keyHeldHere(row))
            // Exporting the PEM is rare next to edit/delete: overflow, not inline.
            .inlineInRow(false)
            .inlineOnRecord(false)
            .build());
        // Re-ordering a certificate is how a domain is added or HTTP-01/DNS-01 is switched: the row's own domain list
        // and challenge are readonly on the form because they describe what the CA actually issued.
        actions.add(CertificateOperations.reissueAction());
        actions.add(CertificateOperations.renewAction());
        actions.add(CertificateOperations.continueDnsAction());
        actions.add(CertificateOperations.requestAction());
        return actions;
    }

}
