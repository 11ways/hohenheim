package be.elevenways.hohenheim;

import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.zenit.common.operation.OperationGate;
import be.elevenways.zenit.common.orm.query.criteria.Criteria;
import be.elevenways.zenit.common.security.Permission;

/**
 * What the declarations in common code and the server's record sources share: the permissions that gate them and the
 * criteria they leave rows out by. The sources themselves are the server's (HohenheimRecordSources, AdminSources,
 * ManagePanel).
 */
public final class HohenheimSources {

    /**
     * The operator gate every installation-wide source rides. Kept as a common
     * constant (the server-side HohenheimPanel.ACCESS is the same string) so
     * common declarations can name it without a server import.
     */
    public static final Permission ADMIN_ACCESS = Permission.declare("hohenheim.admin.access",
        HohenheimMicrocopy.PERMISSION.of("hohenheim_admin_access"), Permission.Delegation.DELEGABLE);

    /**
     * THE gate of an operator-only operation: admission needs {@link #ADMIN_ACCESS}, so a tool list or a button
     * offers the operation to an operator alone and every surface refuses anyone else before the subject loads.
     */
    public static final OperationGate OPERATOR = OperationGate.permission(ADMIN_ACCESS);

    /**
     * Editing the installation's operator-trusted settings: the Proteus login ({@code hohenheim.auth_proteus}, whose
     * endpoint is host-only because it rides {@code OutboundUrlGuard.ANY_ADDRESS}), the proxy trust lists, the build
     * images and the spam service's settings.
     *
     * AIDEV-NOTE: NOT delegable, unlike {@link #ADMIN_ACCESS}: whoever holds a delegated admin grant must never be
     * able to point a trusted, any-address fetch at this host or the LAN. The bootstrap operator holds the "*" grant
     * and is therefore unaffected. The same tier as quirkyquarters' qq.admin.system.
     */
    public static final Permission ADMIN_SYSTEM = Permission.declare("hohenheim.admin.system",
        HohenheimMicrocopy.PERMISSION.of("hohenheim_admin_system"), Permission.Delegation.NOT_DELEGABLE);

    /**
     * The delegated /manage eligibility gate, kept as a common constant for the same
     * reason as {@link #ADMIN_ACCESS}: common-declared endpoints (the manage-panel POST
     * lanes) must name it without a server import. The server-side ManagePanel.ACCESS
     * aliases this so the two faces can never spell it differently.
     */
    public static final Permission MANAGE_ACCESS = Permission.declareComputed("hohenheim.manage.access",
        HohenheimMicrocopy.PERMISSION.of("hohenheim_manage_access"), Permission.Delegation.DELEGABLE);

    /**
     * Managing a host's install media: publishing ISOs onto its storage and removing
     * them again.
     *
     * AIDEV-NOTE: deliberately its OWN permission rather than a use of ADMIN_ACCESS, and
     * deliberately WITHOUT an {@code isAdmin(ctx) ||} bypass beside it (the shape
     * canCreateInstances uses). An ISO is arbitrary bootable code and the fetch makes
     * the controller an outbound HTTP client of whatever origin it is pointed at, so
     * "some admins may, some may not" is the whole point -- an admin bypass would make
     * this permission unable to say no to anyone. The bootstrap operator holds the "*"
     * grant and is therefore unaffected.
     */
    public static final Permission MEDIA_MANAGE = Permission.declare("hohenheim.media.manage",
        HohenheimMicrocopy.PERMISSION.of("hohenheim_media_manage"), Permission.Delegation.DELEGABLE);

    private HohenheimSources() {
    }

    /**
     * Everything except the internal ACME account row (whose provider marks it): bookkeeping holding the installation's
     * ACME account KEY, never a pickable certificate.
     */
    public static Criteria notTheAcmeAccountRow() {
        return CertificateModel.PROVIDER.ne(CertificateModel.PROVIDER_ACME_ACCOUNT);
    }
}
