package be.elevenways.hohenheim.server.task;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.hohenheim.HohenheimMicrocopy;
import be.elevenways.hohenheim.HohenheimIds;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.hohenheim.server.HohenheimRoles;
import be.elevenways.hohenheim.server.cluster.MoveForwards;
import be.elevenways.zenit.common.task.ScheduleDeclaration;
import be.elevenways.zenit.common.task.ScheduledTask;
import be.elevenways.zenit.common.task.TaskContext;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Deletes Let's Encrypt certificates whose hostnames no longer belong to any live site.
 * A certificate is orphaned only when ALL of its SAN hostnames are unlinked; user-uploaded
 * (custom) certificates and the ACME account row are never touched. Runs daily.
 * Gotcha this replaces: keying on ENABLED deleted the certs of a merely-DISABLED site,
 * forcing re-issuance (and LE rate-limit pain) on re-enable -- only soft-DELETED sites
 * orphan their certs, which also stops their pointless auto-renewals.
 */
public class CleanOrphanCertificates extends ScheduledTask {

    @Override
    public @NonNull Identifier id() {
        return HohenheimIds.id("clean_orphan_certificates");
    }

    @Override
    public @NonNull Microcopy label() {
        return this.labelIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public @NonNull CleanOrphanCertificates newTask() {
        return new CleanOrphanCertificates();
    }

    @Override
    public @NonNull List<ScheduleDeclaration> schedules() {
        return HohenheimRoles.schedulesWhen(
            List.of(ScheduleDeclaration.fallback("45 4 * * *")),
            HohenheimRoles.Role.PROXY);
    }

    @Override
    public @NonNull Microcopy description() {
        return this.descriptionIn(HohenheimMicrocopy.HOHENHEIM.copy());
    }

    @Override
    public void executor(TaskContext ctx) {
        clean();
    }

    /** Delete letsencrypt certs whose every SAN hostname is absent from live sites' domains. */
    public static void clean() {
        int deleted = retireUnused(Models.get(CertificateModel.class).find()
            .where(CertificateModel.PROVIDER.eq(CertificateModel.PROVIDER_LETSENCRYPT))
            .all());
        if (deleted > 0) {
            Blast.log("TASK: CleanOrphanCertificates removed", deleted, "orphaned certificates");
        }
    }

    /**
     * The same rule at once for the Let's Encrypt certificates naming one hostname, for a writer that just moved a
     * site off it; an order still pending is left to the daily run, since its flight still writes its row.
     *
     * @return how many were deleted
     */
    public static int retireUnusedNaming(@NonNull String hostname) {
        String named = hostname.trim().toLowerCase(Locale.ROOT);
        List<Row> naming = new ArrayList<>();
        for (Row cert : Models.get(CertificateModel.class).find()
                .where(CertificateModel.PROVIDER.eq(CertificateModel.PROVIDER_LETSENCRYPT)).all()) {
            if (!CertificateModel.STATUS_PENDING.equals(cert.get(CertificateModel.STATUS))
                    && hostnamesOf(cert).contains(named)) {
                naming.add(cert);
            }
        }
        return naming.isEmpty() ? 0 : retireUnused(naming);
    }

    /**
     * Deletes each of the certificates no live site's domain names any hostname of and no forward of this server
     * passes one on.
     *
     * AIDEV-NOTE: a row a move keeps for its forward names only addresses of a trashed leftover, so it reads unused
     * here; deleting it would leave the forward answering TLS without it and dialling the name plain. A name the
     * forward passes on is in use until the forward's end, which deletes or narrows the row itself
     * (MoveForwards.passedOn, read only when a row is about to go).
     *
     * @return how many were deleted
     */
    private static int retireUnused(@NonNull List<Row> certs) {
        var certModel = Models.get(CertificateModel.class);
        Set<String> linkedHostnames = liveSiteHostnames();
        Set<String> passedOn = null;
        int deleted = 0;
        for (Row cert : certs) {
            Set<String> hostnames = hostnamesOf(cert);
            if (hostnames.isEmpty()) {
                continue;
            }

            boolean anyLinked = false;
            for (String hostname : hostnames) {
                if (linkedHostnames.contains(hostname)) {
                    anyLinked = true;
                    break;
                }
            }
            if (anyLinked) {
                continue;
            }
            if (passedOn == null) {
                passedOn = MoveForwards.passedOn();
            }
            if (hostnames.stream().anyMatch(passedOn::contains)) {
                continue;
            }

            certModel.find().where(CertificateModel.ID.eq(cert.get(CertificateModel.ID))).delete();
            deleted++;
            Blast.log("TASK: CleanOrphanCertificates removed",
                cert.get(CertificateModel.NICE_NAME), "(" + cert.get(CertificateModel.DOMAIN_NAMES_TEXT) + ")");
        }
        return deleted;
    }

    /** @return the certificate's SAN hostnames, trimmed and lower case; empty when it names none */
    private static @NonNull Set<String> hostnamesOf(@NonNull Row cert) {
        String domainsText = cert.get(CertificateModel.DOMAIN_NAMES_TEXT);
        Set<String> hostnames = new HashSet<>();
        if (domainsText == null || domainsText.isBlank()) {
            return hostnames;
        }
        for (String hostname : domainsText.split(",")) {
            hostnames.add(hostname.trim().toLowerCase(Locale.ROOT));
        }
        return hostnames;
    }

    /** All hostnames of domains that belong to a non-deleted site (disabled sites keep their certs). */
    private static Set<String> liveSiteHostnames() {
        var siteModel = Models.get(SiteModel.class);
        var domainModel = Models.get(SiteDomainModel.class);

        Set<Integer> liveSiteIds = new HashSet<>();
        for (Row site : siteModel.find().all()) {
            liveSiteIds.add(site.get(SiteModel.ID));
        }

        Set<String> hostnames = new HashSet<>();
        for (Row domain : domainModel.find().all()) {
            Integer siteId = domain.get(SiteDomainModel.SITE_ID);
            String hostname = domain.get(SiteDomainModel.HOSTNAME);
            if (siteId != null && hostname != null && liveSiteIds.contains(siteId)) {
                hostnames.add(hostname.trim().toLowerCase(Locale.ROOT));
            }
        }
        return hostnames;
    }
}
