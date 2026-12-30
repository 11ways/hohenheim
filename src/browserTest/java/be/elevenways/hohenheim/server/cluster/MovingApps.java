package be.elevenways.hohenheim.server.cluster;

import be.elevenways.hohenheim.HohenheimCapabilities;
import be.elevenways.hohenheim.HohenheimSettings;
import be.elevenways.hohenheim.HohenheimViolations;
import be.elevenways.hohenheim.RawValues;
import be.elevenways.hohenheim.model.AccessListModel;
import be.elevenways.hohenheim.model.AccessRuleModel;
import be.elevenways.hohenheim.model.CertificateModel;
import be.elevenways.hohenheim.model.GitProviderModel;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.application.AppImageFollowers;
import be.elevenways.hohenheim.server.auth.AccessRuleNodes;
import be.elevenways.hohenheim.server.auth.types.BasicAuthProviderType;
import be.elevenways.hohenheim.server.files.FileRoot;
import be.elevenways.hohenheim.server.files.FileVerbs;
import be.elevenways.hohenheim.server.files.SiteFiles;
import be.elevenways.hohenheim.server.instance.DockerContainerKind;
import be.elevenways.hohenheim.server.proxy.SiteDispatcher;
import be.elevenways.hohenheim.server.tls.AcmeService;
import be.elevenways.hohenheim.server.tls.UpstreamTrust;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.InstanceFileModel;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.InstanceVariableModel;
import be.elevenways.hohenheim.model.ProtectedPathModel;
import be.elevenways.hohenheim.model.SiteAuthProviderModel;
import be.elevenways.hohenheim.model.SiteDomainModel;
import be.elevenways.hohenheim.model.SiteModel;
import be.elevenways.hohenheim.model.SiteRedirectModel;
import be.elevenways.hohenheim.server.application.ApplicationReleases;
import be.elevenways.hohenheim.server.application.ApplicationUpstreams;
import be.elevenways.hohenheim.server.application.ReleaseEngine;
import be.elevenways.hohenheim.server.docker.ReleaseKind;
import be.elevenways.hohenheim.server.instance.ApplicationKind;
import be.elevenways.hohenheim.server.instance.InstanceBackups;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceVolumes;
import be.elevenways.hohenheim.server.instance.MoveWork;
import be.elevenways.hohenheim.server.instance.OwnedFileParts;
import be.elevenways.hohenheim.server.instance.SiteMoveFacts;
import be.elevenways.hohenheim.server.instance.StaticSiteKind;
import be.elevenways.hohenheim.server.source.GitAccess;
import be.elevenways.hohenheim.server.source.GitProviders;
import be.elevenways.hohenheim.server.source.SourceOwnership;
import be.elevenways.hohenheim.server.source.SshProviderKind;
import be.elevenways.hohenheim.server.tls.CertificateStore;
import be.elevenways.hohenheim.server.upstream.kinds.InstanceUpstreamKind;
import be.elevenways.hohenheim.server.upstream.kinds.SiteVisitorLimits;
import be.elevenways.hohenheim.server.upstream.kinds.StaticUpstreamKind;
import be.elevenways.hohenheim.source.GitSourceSchema;
import be.elevenways.hohenheim.test.ApiSupport;
import be.elevenways.hohenheim.test.HardDeletes;
import be.elevenways.hohenheim.test.ProxyTestSupport;
import be.elevenways.hohenheim.test.RecordedChanges;
import be.elevenways.hohenheim.test.TenantConduits;
import be.elevenways.hohenheim.test.host.HostFixtures;
import be.elevenways.hohenheim.test.docker.FakeDockerDaemon;
import be.elevenways.hohenheim.test.instance.FakeHostVolumes;
import be.elevenways.hohenheim.test.instance.FakeNativeDaemons;
import be.elevenways.protoblast.common.i18n.LocaleChain;
import be.elevenways.protoblast.common.i18n.MessageResolvers;
import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.registry.Identifier;
import be.elevenways.protoblast.common.time.Now;
import be.elevenways.protoblast.diagnostic.DigestAlgorithm;
import be.elevenways.zenit.auth.model.GrantSubjectType;
import be.elevenways.zenit.auth.server.RecordGrants;
import be.elevenways.zenit.common.Zenit;
import be.elevenways.zenit.common.operation.OperationRunModel;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.orm.query.SortOrder;
import be.elevenways.zenit.common.task.record.RecordScheduleModel;
import be.elevenways.zenit.server.net.OutboundUrlGuard;
import be.elevenways.zenit.server.operation.OperationRun;
import be.elevenways.zenit.server.operation.OperationRuns;
import be.elevenways.zenit.server.operation.RecordCodes;
import be.elevenways.zenit.common.orm.code.RecordCodeModel;
import be.elevenways.zenit.common.orm.history.ActionModel;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.CallerChannel;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import be.elevenways.zenit.common.session.InMemorySessionStore;
import be.elevenways.zenit.common.validation.Violations;
import be.elevenways.zenit.server.security.SecureTokens;
import be.elevenways.zenit.server.storage.PutOptions;
import be.elevenways.zenit.server.storage.StorageAdapter;
import be.elevenways.zenit.test.support.CommittedWrites;
import be.elevenways.zenit.test.support.OutboundFixture;
import be.elevenways.zenit.test.support.TestAccessContexts;
import be.elevenways.zenit.common.refusal.DomainRefusal;
import be.elevenways.zenit.common.refusal.ZenitRefusalReason;
import be.elevenways.zenit.cms.common.action.CmsPlacementSurface;
import be.elevenways.zenit.server.operation.OperationPipeline;
import be.elevenways.zenit.server.operation.OperationRequest;
import be.elevenways.protoblast.common.util.Uuids;
import be.elevenways.hohenheim.server.files.InstanceFileOperations;
import be.elevenways.hohenheim.server.proxy.ProxyReloadHooks;
import be.elevenways.hohenheim.server.proxy.SignedLink;
import be.elevenways.hohenheim.server.proxy.SignedLinkKeys;
import be.elevenways.hohenheim.server.tls.CertificateCoverage;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.SequenceInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The app a move between servers carries, made and read alike on the master in this JVM and on a forked Kuifje: an app
 * of the fake runtime with a folder holding a file, a secret variable, a config file, and a site with addresses and a
 * certificate the proxy's own certificate store serves.
 *
 * AIDEV-NOTE: each JVM keeps its own fake folder storage ({@link FakeHostVolumes}), so a folder that arrives on the
 * other server arrived through the move's archive, never through a shared directory.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
final class MovingApps {

    /** The folder the app declares and the file it holds. */
    static final String FOLDER = "data";
    static final String FILE = "index.html";

    /** The secret variable the app holds, encrypted with each server's own keyring. */
    static final String VARIABLE = "SHOP_TOKEN";

    /** The config file the app holds. */
    static final String CONFIG = "/etc/shop.conf";

    private static @Nullable FakeHostVolumes volumes;

    /** This JVM's fake Docker daemon the release-managed apps run on, installed on first use. */
    private static @Nullable FakeDockerDaemon docker;

    private MovingApps() {
    }

    /** @return this JVM's fake folder storage, installed on first use */
    static synchronized @NonNull FakeHostVolumes volumes() {
        if (volumes == null) {
            try {
                volumes = FakeHostVolumes.install();
            } catch (IOException failed) {
                throw new UncheckedIOException(failed);
            }
        }
        return volumes;
    }

    /** @return this JVM's fake Docker daemon, installed on first use, releases and containers both running on it */
    static synchronized @NonNull FakeDockerDaemon docker() {
        if (docker == null) {
            docker = new FakeDockerDaemon();
            docker.install();
            docker.installContainerKind();
        }
        return docker;
    }

    /** Puts this JVM's real folder storage and Docker daemon back. */
    static synchronized void release() {
        if (volumes != null) {
            FakeHostVolumes.uninstall();
            volumes = null;
        }
        if (docker != null) {
            docker.close();
            FakeDockerDaemon.restore();
            docker = null;
        }
    }

    /**
     * Makes and starts the app on a host of the fake runtime, which answers {@code ipv4} as its public address.
     *
     * @param hostnames the addresses of its site, all named by its one certificate
     * @param kept      addresses its certificate names too that no site of the app serves
     * @return "app", its id, its code and the sha256 of its certificate, space-separated
     */
    static @NonNull String make(@NonNull String name, @NonNull String hostName, @NonNull String ipv4,
                                @NonNull List<String> hostnames, @NonNull List<String> kept) {
        FakeNativeDaemons.register();
        volumes();
        int hostId = fakeHost(hostName, ipv4);
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, name);
        app.set(InstanceModel.KIND, FakeNativeDaemons.nativeKind().toString());
        app.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image")));
        app.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(app);
        int id = app.get(InstanceModel.ID);
        InstanceVolumes.declare(id, FOLDER, "/srv/" + FOLDER, null, false);
        writeFile(id, FILE, ("shop " + name).getBytes(StandardCharsets.UTF_8));

        secret(id, name);
        InstanceFileModel files = Models.get(InstanceFileModel.class);
        Row config = files.createEmptyRow();
        config.set(InstanceFileModel.INSTANCE_ID, id);
        config.set(InstanceFileModel.CONTAINER_PATH, CONFIG);
        config.set(InstanceFileModel.CONTENT, "name=" + name);
        config.set(InstanceFileModel.MODE, "0640");
        OwnedFileParts.byHohenheim(() -> files.save(config));
        new InstanceService().deploy(id);
        return "app " + id + " " + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id)) + " "
            + addressed(id, name, hostnames, kept);
    }

    /**
     * Gives the app {@code id} a site of its name at {@code hostnames}, under one certificate naming {@code kept} too.
     *
     * @return the sha256 of that certificate
     */
    private static @NonNull String addressed(int id, @NonNull String name, @NonNull List<String> hostnames,
                                             @NonNull List<String> kept) {
        Row site = Models.get(SiteModel.class).createEmptyRow();
        site.set(SiteModel.NAME, name + "-site");
        site.set(SiteModel.SLUG, name + "-site");
        site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
        site.set(SiteModel.UPSTREAM_KIND, InstanceUpstreamKind.ID.toString());
        site.set(SiteModel.SETTINGS, Map.of());
        site.set(SiteModel.ENABLED, true);
        site.set(SiteModel.INSTANCE_ID, id);
        Models.get(SiteModel.class).save(site);
        List<String> named = new ArrayList<>(hostnames);
        named.addAll(kept);
        Issued issued = issue(named);
        Row certificate = certificate(name + "-cert", named, issued);
        for (String hostname : hostnames) {
            domain(site.get(SiteModel.ID), hostname, certificate.get(CertificateModel.ID));
        }
        return issued.sha();
    }

    /** @return the certificate of that name for the names, active and renewing, its key kept, stored */
    private static @NonNull Row certificate(@NonNull String niceName, @NonNull List<String> named,
                                            @NonNull Issued issued) {
        Row certificate = Models.get(CertificateModel.class).createEmptyRow();
        certificate.set(CertificateModel.NICE_NAME, niceName);
        certificate.set(CertificateModel.DOMAIN_NAMES_TEXT, String.join(",", named));
        certificate.set(CertificateModel.PROVIDER, CertificateModel.PROVIDER_LETSENCRYPT);
        certificate.set(CertificateModel.STATUS, CertificateModel.STATUS_ACTIVE);
        certificate.set(CertificateModel.AUTO_RENEW, true);
        certificate.set(CertificateModel.ERROR_COUNT, 0);
        certificate.set(CertificateModel.EXPIRES_ON, Now.instant().plus(Duration.ofDays(60)));
        certificate.set(CertificateModel.CERTIFICATE_PEM, issued.certificatePem());
        CertificateModel.keepKey(certificate, issued.keyPem());
        Models.get(CertificateModel.class).save(certificate);
        return certificate;
    }

    /** The access list every server of the journeys holds by this name, which a moved protected path lands guarded by. */
    static final String STAFF_LIST = "move-staff";

    /** Stores an access list of that name letting in one network, which a protected path may be guarded by. */
    static int guardedList(@NonNull String name) {
        Row list = Models.get(AccessListModel.class).createEmptyRow();
        list.set(AccessListModel.NAME, name);
        Models.get(AccessListModel.class).save(list);
        Row rule = Models.get(AccessRuleModel.class).createEmptyRow();
        rule.set(AccessRuleModel.ACCESS_LIST_ID, list.get(AccessListModel.ID));
        rule.set(AccessRuleModel.TYPE, AccessRuleModel.TYPE_IP_ALLOW);
        rule.set(AccessRuleModel.ENABLED, true);
        rule.set(AccessRuleModel.DATA, Map.of(AccessRuleModel.NETWORK.getName(), "10.0.0.0/8"));
        Models.get(AccessRuleModel.class).save(rule);
        return list.get(AccessListModel.ID);
    }

    /**
     * Makes a disabled site of that name's list naming the access list {@code list}: another record here uses the list,
     * so a move of a path guarded by it lands on the list of the same name there, never carrying it along.
     */
    static @NonNull String holdList(@NonNull String list) {
        Row held = Objects.requireNonNull(Models.get(AccessListModel.class).find().noCache()
            .where(AccessListModel.NAME.eq(list)).first(), "a list of that name");
        Row site = ownFilesRecord(list + "-gate", 1, List.of());
        site.set(SiteModel.ENABLED, false);
        site.set(SiteModel.ACCESS_LIST_ID, held.get(AccessListModel.ID));
        Models.get(SiteModel.class).save(site);
        return "ok";
    }

    /** Deletes for good the disabled site {@link #holdList} made for the access list {@code list}: "ok". */
    static @NonNull String dropHolder(@NonNull String list) {
        HardDeletes.where(Models.get(SiteModel.class), SiteModel.NAME.eq(list + "-gate"));
        return "ok";
    }

    /**
     * @return "list-rename ok", or "list-rename refused" and the refusal's words in English, of this server's
     *         operator renaming the access list {@code list} to {@code name}
     */
    static @NonNull String listRename(@NonNull String list, @NonNull String name) {
        return asOperator("list-rename", () -> {
            Row row = Objects.requireNonNull(Models.get(AccessListModel.class).find().noCache()
                .where(AccessListModel.NAME.eq(list)).first(), "a list of that name");
            row.set(AccessListModel.NAME, name);
            Models.get(AccessListModel.class).save(row);
        });
    }

    /**
     * @return "list-point ok", or "list-point refused" and the refusal's words in English, of this server's operator
     *         pointing the site of that name, trashed or not, at the access list {@code list}
     */
    static @NonNull String listPoint(@NonNull String site, @NonNull String list) {
        return asOperator("list-point", () -> {
            Row row = Objects.requireNonNull(Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.NAME.eq(site)).first(), "a site of that name");
            row.set(SiteModel.ACCESS_LIST_ID, Models.get(AccessListModel.class).find().noCache()
                .where(AccessListModel.NAME.eq(list)).first().get(AccessListModel.ID));
            Models.get(SiteModel.class).save(row);
        });
    }

    /** @return "{@code verb} ok", or "{@code verb} refused" and the words, of {@code write} as this server's operator */
    private static @NonNull String asOperator(@NonNull String verb, @NonNull Runnable write) {
        AccessContext operator = TenantConduits.operator();
        try {
            ExecutionIdentity.run(ExecutionIdentity.caller(operator, CallerChannel.of(operator)), write);
            return verb + " ok";
        } catch (Violations refused) {
            return verb + " refused " + english(refused.all().getFirst().message());
        }
    }

    /**
     * Points the site of that name, trashed or not, at the access list of that name in a save no hold of a moving list
     * gates, as a build without that hold saves it: "ok".
     */
    static @NonNull String listPointBehind(@NonNull String site, @NonNull String list) {
        Integer listId = Objects.requireNonNull(Models.get(AccessListModel.class).find().noCache()
            .where(AccessListModel.NAME.eq(list)).first(), "a list of that name").get(AccessListModel.ID);
        ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.APP_MOVE_SETTLE, () -> {
            Row row = Objects.requireNonNull(Models.get(SiteModel.class).find().withTrashed().noCache()
                .where(SiteModel.NAME.eq(site)).first(), "a site of that name");
            row.set(SiteModel.ACCESS_LIST_ID, listId);
            Models.get(SiteModel.class).save(row);
        });
        return "ok";
    }

    /** @return "site-guard" and the name of the access list the site of that name names: "none", or "missing" */
    static @NonNull String siteGuard(@NonNull String site) {
        Row row = Objects.requireNonNull(Models.get(SiteModel.class).find().withTrashed().noCache()
            .where(SiteModel.NAME.eq(site)).first(), "a site of that name");
        Integer listId = row.get(SiteModel.ACCESS_LIST_ID);
        Row list = listId == null ? null : Models.get(AccessListModel.class).find().noCache()
            .where(AccessListModel.ID.eq(listId)).first();
        return "site-guard " + (listId == null ? "none" : list == null ? "missing" : list.get(AccessListModel.NAME));
    }

    /** @return "site-history" and each stored change of the live site of that name as "op:actor kind:origin" */
    static @NonNull String siteHistory(@NonNull String name) {
        Row site = Objects.requireNonNull(liveSite(name), "a live site of that name");
        List<String> changes = new ArrayList<>();
        for (RecordedChanges.Recorded change : RecordedChanges.of(Models.get(SiteModel.class),
                site.get(SiteModel.ID))) {
            changes.add(change.op() + ":" + change.action().get(ActionModel.ACTOR_KIND) + ":" + change.origin());
        }
        return "site-history " + String.join(";", changes);
    }

    /**
     * Takes the app's sites out of service and gives up their codes as its retire's first step does, as the settle
     * runs it, and stops there, before the names it moved are read: "ok".
     */
    static @NonNull String retireSites(int appId) {
        ExecutionIdentity.runDetachedAsSystem(HohenheimSystemPurposes.APP_MOVE_SETTLE,
            () -> MoveWork.run(appId, () -> MovedSites.retire(appId, Set.of(), null, false)));
        return "ok";
    }

    /** What each certificate "cert-declares" changed declared before, by its name. */
    private static final Map<String, String> DECLARED = new ConcurrentHashMap<>();

    /**
     * @return "cert-declares" and the names the certificate of that name declares after it was saved declaring
     *         {@code names}, its chain as it was; "back" declares what it declared before the first such save
     */
    static @NonNull String certDeclares(@NonNull String niceName, @NonNull String names) {
        Row certificate = Objects.requireNonNull(Models.get(CertificateModel.class).find().noCache()
            .where(CertificateModel.NICE_NAME.eq(niceName)).first(), "a certificate of that name");
        boolean back = "back".equals(names);
        if (!back) {
            DECLARED.putIfAbsent(niceName, certificate.get(CertificateModel.DOMAIN_NAMES_TEXT));
        }
        certificate.set(CertificateModel.DOMAIN_NAMES_TEXT, back ? DECLARED.remove(niceName) : names);
        Models.get(CertificateModel.class).save(certificate);
        ProxyReloadHooks.reload();
        return "cert-declares " + Models.get(CertificateModel.class).find().noCache()
            .where(CertificateModel.NICE_NAME.eq(niceName)).first().get(CertificateModel.DOMAIN_NAMES_TEXT);
    }

    /** The routes "ordinary-site" opened, by its site's name. */
    private static final Map<String, OutboundFixture> ORDINARY = new ConcurrentHashMap<>();

    /**
     * An operator's site of that name at {@code served}, proxied to https://{@code host}, which this server's dials
     * reach at the loopback {@code port}; {@code served} "off" removes it and its route: "ok".
     */
    static @NonNull String ordinarySite(@NonNull String name, @Nullable String served, @Nullable String host,
                                        int port) {
        if ("off".equals(served)) {
            OutboundFixture route = ORDINARY.remove(name);
            if (route != null) {
                route.close();
            }
            for (Row site : Models.get(SiteModel.class).find().withTrashed().noCache()
                    .where(SiteModel.NAME.eq(name)).all()) {
                Models.get(SiteDomainModel.class).find().where(SiteDomainModel.SITE_ID.eq(site.get(SiteModel.ID)))
                    .delete();
                HardDeletes.row(Models.get(SiteModel.class), site);
            }
            ProxyReloadHooks.reload();
            return "ok";
        }
        ORDINARY.put(name, OutboundFixture.route(Objects.requireNonNull(host, "a host"), port));
        Row site = ProxyTestSupport.setupSite("hohenheim:address", name, name, Map.of("forward_host", host,
            "forward_port", 443, "forward_scheme", "https"));
        ProxyTestSupport.addDomain(site, Objects.requireNonNull(served, "an address"), "exact", null, false);
        ProxyReloadHooks.reload();
        return "ok";
    }

    /** The person the own list of a guarded address lets in, and the password it knows them by. */
    static final String DOOR_USER = "roel";
    static final String DOOR_PASSWORD = "door-of-roel";

    /**
     * Makes an address of its own guarded only by lists of its own, as a download site is: its files served over
     * plain http (no certificate), its own unshared list letting in {@link #DOOR_USER} by password, and a protected
     * path /files on an unshared list made with it, whose group holds a signed-link rule with the secret in force and
     * the one it replaced, still in its grace time.
     *
     * @return "guarded", its id and its code, space-separated
     */
    static @NonNull String guardedAddress(@NonNull String name, @NonNull String hostname) {
        Row site = ownFilesRecord(name, 50, ADDRESS_FILES);
        int id = site.get(SiteModel.ID);
        domain(id, hostname, null);
        SiteFiles.storageNamed(SiteFiles.STORAGE).put(SiteFiles.keysOf(id) + "files/build.txt",
            new ByteArrayInputStream(("build of " + name).getBytes(StandardCharsets.UTF_8)), PutOptions.NONE);
        int door = list(name + " door");
        rule(door, null, AccessRuleModel.TYPE_BASIC_AUTH, AccessRuleNodes.withHashedPassword(new LinkedHashMap<>(
            Map.of(AccessRuleModel.BASIC_AUTH_USERNAME.getName(), DOOR_USER,
                AccessRuleModel.BASIC_AUTH_PASSWORD.getName(), DOOR_PASSWORD))));
        site.set(SiteModel.ACCESS_LIST_ID, door);
        Models.get(SiteModel.class).save(site);
        int files = list(name + " /files");
        int group = rule(files, null, AccessRuleModel.TYPE_GROUP, Map.of(AccessRuleModel.GROUP_SATISFY.getName(),
            AccessListModel.SATISFY_ANY));
        Instant now = Now.instant();
        rule(files, group, AccessRuleModel.TYPE_SIGNED_LINK, new SignedLinkKeys(
            new SignedLinkKeys.Made("secret-now-" + name, now, null, null),
            new SignedLinkKeys.Made("secret-old-" + name, now.minus(Duration.ofDays(1)), null,
                now.plus(Duration.ofDays(3)))).toData());
        Row path = Models.get(ProtectedPathModel.class).createEmptyRow();
        path.set(ProtectedPathModel.SITE_ID, id);
        path.set(ProtectedPathModel.PATH, "/files");
        path.set(ProtectedPathModel.ACCESS_LIST_ID, files);
        Models.get(ProtectedPathModel.class).save(path);
        return "guarded " + id + " " + RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf(id));
    }

    /** @return the key of a new unshared access list of that name whose rules any one of lets a visitor in */
    static int list(@NonNull String name) {
        Row list = Models.get(AccessListModel.class).createEmptyRow();
        list.set(AccessListModel.NAME, name);
        list.set(AccessListModel.SATISFY, AccessListModel.SATISFY_ANY);
        list.set(AccessListModel.SHARED, false);
        Models.get(AccessListModel.class).save(list);
        return list.get(AccessListModel.ID);
    }

    /** @return the key of a new enabled rule of the list, under {@code parent} (null: at its top), with that data */
    private static int rule(int list, @Nullable Integer parent, @NonNull String type,
                            @NonNull Map<String, Object> data) {
        Row rule = Models.get(AccessRuleModel.class).createEmptyRow();
        rule.set(AccessRuleModel.ACCESS_LIST_ID, list);
        rule.set(AccessRuleModel.PARENT_ID, parent);
        rule.set(AccessRuleModel.TYPE, type);
        rule.set(AccessRuleModel.ENABLED, true);
        rule.set(AccessRuleModel.DATA, data);
        Models.get(AccessRuleModel.class).save(rule);
        return rule.get(AccessRuleModel.ID);
    }

    /** Has the live site of that name guarded by the list of that name here, a list another site may name too. */
    static void guardSite(@NonNull String site, @NonNull String list) {
        Row row = Objects.requireNonNull(liveSite(site), "a live site of that name");
        row.set(SiteModel.ACCESS_LIST_ID, Models.get(AccessListModel.class).find().noCache()
            .where(AccessListModel.NAME.eq(list)).first().get(AccessListModel.ID));
        Models.get(SiteModel.class).save(row);
    }

    /** Protects the path of the live site of that name with the access list of that name here. */
    static void protect(@NonNull String site, @NonNull String path, @NonNull String list) {
        Row row = Objects.requireNonNull(liveSite(site), "a live site of that name");
        Row protectedPath = Models.get(ProtectedPathModel.class).createEmptyRow();
        protectedPath.set(ProtectedPathModel.SITE_ID, row.get(SiteModel.ID));
        protectedPath.set(ProtectedPathModel.PATH, path);
        protectedPath.set(ProtectedPathModel.ACCESS_LIST_ID, Models.get(AccessListModel.class).find().noCache()
            .where(AccessListModel.NAME.eq(list)).first().get(AccessListModel.ID));
        Models.get(ProtectedPathModel.class).save(protectedPath);
    }

    /** Has the live site of that name sign its visitors in with a new sign-in provider of that name here. */
    static void signInWith(@NonNull String site, @NonNull String provider) {
        Row created = Models.get(SiteAuthProviderModel.class).createEmptyRow();
        created.set(SiteAuthProviderModel.NAME, provider);
        created.set(SiteAuthProviderModel.PROVIDER_TYPE, "hohenheim:basic");
        created.set(SiteAuthProviderModel.CONFIG, new BasicAuthProviderType()
            .normalizeConfigForSave(Map.of("credentials", Map.of(DOOR_USER, DOOR_PASSWORD)), null));
        Models.get(SiteAuthProviderModel.class).save(created);
        signIn(site, created);
    }

    /** Signs the visitors of the live site of that name in through the realm provider made here. */
    static void signInWithRealm(@NonNull String site, @NonNull String provider) {
        signIn(site, realmProvider(provider, null));
    }

    /** @return the realm (Proteus) sign-in provider of that name, made when missing, asking {@code permission} */
    static @NonNull Row realmProvider(@NonNull String provider, @Nullable String permission) {
        Row stored = Models.get(SiteAuthProviderModel.class).find().noCache()
            .where(SiteAuthProviderModel.NAME.eq(provider)).first();
        Row row = stored != null ? stored : Models.get(SiteAuthProviderModel.class).createEmptyRow();
        row.set(SiteAuthProviderModel.NAME, provider);
        row.set(SiteAuthProviderModel.PROVIDER_TYPE, "hohenheim:proteus");
        row.set(SiteAuthProviderModel.CONFIG, new LinkedHashMap<>(Map.of("endpoint",
            ForkedHohenheim.PROTEUS_ENDPOINT, "realm_client", "sites", "access_key", "key")));
        row.set(SiteAuthProviderModel.REQUIRED_PERMISSION, permission);
        Models.get(SiteAuthProviderModel.class).save(row);
        return row;
    }

    private static void signIn(@NonNull String site, @NonNull Row provider) {
        Row row = Objects.requireNonNull(liveSite(site), "a live site of that name");
        row.set(SiteModel.AUTH_PROVIDER_ID, provider.get(SiteAuthProviderModel.ID));
        Models.get(SiteModel.class).save(row);
    }

    /**
     * @return "guard-codes", then the codes of what guards the live address of that name: its own list with its rules,
     *         then each protected path with its list and rules; a rule as its code, its parent's code, its type and
     *         its place; "guard-codes none" without one
     */
    static @NonNull String guardCodes(@NonNull String name) {
        Row site = liveSite(name);
        if (site == null) {
            return "guard-codes none";
        }
        List<String> parts = new ArrayList<>(List.of("site " + listCodes(site.get(SiteModel.ACCESS_LIST_ID))));
        for (Row path : Models.get(ProtectedPathModel.class).find().noCache()
                .where(ProtectedPathModel.SITE_ID.eq(site.get(SiteModel.ID))).orderBy(ProtectedPathModel.PATH,
                    SortOrder.ASC).all()) {
            parts.add(RecordCodes.codeUnjudged(ProtectedPathModel.MODEL_ID, String.valueOf((Object) path.get(
                ProtectedPathModel.ID))) + " " + listCodes(path.get(ProtectedPathModel.ACCESS_LIST_ID)));
        }
        return "guard-codes " + String.join(" | ", parts);
    }

    private static @NonNull String listCodes(@Nullable Integer listId) {
        if (listId == null) {
            return "open";
        }
        List<String> rules = new ArrayList<>();
        for (Row rule : Models.get(AccessRuleModel.class).findForAccessList(listId)) {
            Integer parent = rule.get(AccessRuleModel.PARENT_ID);
            rules.add(RecordCodes.codeUnjudged(AccessRuleModel.MODEL_ID, String.valueOf((Object) rule.get(
                AccessRuleModel.ID))) + "<" + (parent == null ? "top" : RecordCodes.codeUnjudged(
                AccessRuleModel.MODEL_ID, String.valueOf(parent))) + " " + rule.get(AccessRuleModel.TYPE) + " "
                + rule.get(AccessRuleModel.SORT));
        }
        return RecordCodes.codeUnjudged(AccessListModel.MODEL_ID, String.valueOf(listId)) + "[" + String.join(", ",
            rules) + "]";
    }

    /** @return "lists-named" and how many access lists here are named {@code prefix} or start with it and a space */
    static @NonNull String listsNamed(@NonNull String prefix) {
        long count = Models.get(AccessListModel.class).find().noCache().all().stream()
            .map(list -> String.valueOf((Object) list.get(AccessListModel.NAME)))
            .filter(name -> name.equals(prefix) || name.startsWith(prefix + " ")).count();
        return "lists-named " + count;
    }

    /**
     * @return the raw path and query of a link to {@code rawPath} under the address's protected path, signed with the
     *         secret in force or the one it replaced, valid until {@code expires} (epoch seconds)
     */
    static @NonNull String signedPath(@NonNull String name, @NonNull String rawPath, boolean old, long expires) {
        Row site = Objects.requireNonNull(liveSite(name), "a live site of that name");
        Row path = Models.get(ProtectedPathModel.class).find().noCache()
            .where(ProtectedPathModel.SITE_ID.eq(site.get(SiteModel.ID))).first();
        Row rule = Models.get(AccessRuleModel.class).find().noCache()
            .where(AccessRuleModel.ACCESS_LIST_ID.eq(path.get(ProtectedPathModel.ACCESS_LIST_ID)))
            .and(AccessRuleModel.TYPE.eq(AccessRuleModel.TYPE_SIGNED_LINK)).first();
        SignedLinkKeys keys = SignedLinkKeys.of(AccessRuleModel.dataOf(rule));
        String secret = Objects.requireNonNull(old ? keys.old() : keys.current(), "the secret asked").secret();
        return SignedLink.link(null, rawPath, expires, secret);
    }

    /** The files an address of its own is made with: a page, a nested text and a release of a few MB. */
    private static final List<String> ADDRESS_FILES = List.of("index.html", "docs/a/b.txt", "releases/v1/big.bin");

    /**
     * Makes an address of its own: a static-files site serving its own files under its own limit of {@code limitMb},
     * holding {@link #ADDRESS_FILES}, a redirect from /old, and a protected path /releases guarded by the access list
     * {@link #STAFF_LIST}, its hostnames served with one certificate.
     *
     * @return "site", its id, its code and the sha256 of its certificate, space-separated
     */
    static @NonNull String ownFilesSite(@NonNull String name, @NonNull List<String> hostnames, int limitMb) {
        Row site = ownFilesRecord(name, limitMb, ADDRESS_FILES);
        int id = site.get(SiteModel.ID);
        Issued issued = issue(hostnames);
        Row certificate = certificate(name + "-cert", hostnames, issued);
        for (String hostname : hostnames) {
            domain(id, hostname, certificate.get(CertificateModel.ID));
        }
        guard(id);
        return "site " + id + " " + RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf(id)) + " "
            + issued.sha();
    }

    /**
     * Makes a name two addresses of their own serve, as a site and what answers under its /.well-known do: {@code name}
     * at its root holding {@link #ADDRESS_FILES}, and {@code name}-known at /.well-known, that prefix stripped, both
     * with one certificate and a protected path /files on one access list only they name, "{@code name} door".
     *
     * @return "sites", then the id and code of each, the one at the root first
     */
    static @NonNull String sharedNameSites(@NonNull String name, @NonNull String hostname) {
        int certificate = certificate(name + "-cert", List.of(hostname), issue(List.of(hostname)))
            .get(CertificateModel.ID);
        int list = guardedList(name + " door");
        int root = ownFilesRecord(name, 50, ADDRESS_FILES).get(SiteModel.ID);
        domain(root, hostname, certificate);
        int known = pathSite(name + "-known", hostname, "/.well-known", certificate);
        for (int site : List.of(root, known)) {
            protect(site, "/files", list);
        }
        return "sites " + root + " " + RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf(root)) + " " + known
            + " " + RecordCodes.codeUnjudged(SiteModel.MODEL_ID, String.valueOf(known));
    }

    /** @return the id of an address of its own made here, serving two files under {@code path} of the name, stripped */
    static int pathSite(@NonNull String name, @NonNull String hostname, @NonNull String path,
                        @Nullable Integer certificate) {
        int id = ownFilesRecord(name, 50, List.of("index.html", "matrix/server.txt")).get(SiteModel.ID);
        Row domain = domainRow(id, hostname, certificate);
        domain.set(SiteDomainModel.PATH, path);
        domain.set(SiteDomainModel.STRIP_PATH, true);
        Models.get(SiteDomainModel.class).save(domain);
        return id;
    }

    /** Takes the live address of that name out of the routes, as an operator's pause of it does. */
    static void pause(@NonNull String name) {
        Row site = Objects.requireNonNull(liveSite(name), "a live address of that name");
        site.set(SiteModel.ENABLED, false);
        Models.get(SiteModel.class).save(site);
    }

    /** @return a stored static-files site of that name serving its own files under its own limit, holding these */
    private static @NonNull Row ownFilesRecord(@NonNull String name, int limitMb, @NonNull List<String> files) {
        Row site = Models.get(SiteModel.class).createEmptyRow();
        site.set(SiteModel.NAME, name);
        site.set(SiteModel.SLUG, name);
        site.set(SiteModel.STATUS, SiteModel.STATUS_ACTIVE);
        site.set(SiteModel.UPSTREAM_KIND, StaticUpstreamKind.ID.toString());
        site.set(SiteModel.SETTINGS, new LinkedHashMap<>(Map.of(StaticUpstreamKind.OWN_FILES.getName(), true,
            StaticUpstreamKind.OWN_FILES_LIMIT_MB.getName(), limitMb,
            SiteVisitorLimits.AT_ONCE.key(), 12, SiteVisitorLimits.PER_MINUTE.key(), 90)));
        site.set(SiteModel.ENABLED, true);
        Models.get(SiteModel.class).save(site);
        int id = site.get(SiteModel.ID);
        StorageAdapter storage = SiteFiles.storageNamed(SiteFiles.STORAGE);
        Random bytes = new Random(name.hashCode());
        for (String path : files) {
            byte[] content = path.endsWith(".bin") ? new byte[3 * 1024 * 1024 + 17]
                : (path + " of " + name).getBytes(StandardCharsets.UTF_8);
            if (path.endsWith(".bin")) {
                bytes.nextBytes(content);
            }
            storage.put(SiteFiles.keysOf(id) + path, new ByteArrayInputStream(content), PutOptions.NONE);
        }
        return site;
    }

    /** Gives the site a redirect from /old and a protected path /releases guarded by the access list STAFF_LIST. */
    static void guard(int siteId) {
        Row list = Objects.requireNonNull(Models.get(AccessListModel.class).find().noCache()
            .where(AccessListModel.NAME.eq(STAFF_LIST)).first(), "the journeys' staff list");
        redirect(siteId, "/old", "/index.html");
        protect(siteId, "/releases", list.get(AccessListModel.ID));
    }

    private static void protect(int siteId, @NonNull String guarded, int listId) {
        Row path = Models.get(ProtectedPathModel.class).createEmptyRow();
        path.set(ProtectedPathModel.SITE_ID, siteId);
        path.set(ProtectedPathModel.PATH, guarded);
        path.set(ProtectedPathModel.ACCESS_LIST_ID, listId);
        Models.get(ProtectedPathModel.class).save(path);
    }

    /** @return the live address of its own of that name here, null for none */
    private static @Nullable Row liveSite(@NonNull String name) {
        return Models.get(SiteModel.class).find().noCache().where(SiteModel.NAME.eq(name)).first();
    }

    /** @return the newest record of that name here, live or in the trash, null for none */
    private static @Nullable Row anySite(@NonNull String name) {
        return Models.get(SiteModel.class).find().noCache().withTrashed().where(SiteModel.NAME.eq(name))
            .orderBy(SiteModel.ID, SortOrder.DESC).first();
    }

    /**
     * @return "site-holds", then the live address of that name here: its id, code and the server it still arrives
     *         from ("none" once it landed); "site-holds none" without one
     */
    static @NonNull String siteHolds(@NonNull String name) {
        Row site = liveSite(name);
        if (site == null) {
            return "site-holds none";
        }
        String from = SiteMoveFacts.of(site, SiteMoveFacts.MOVE_FROM);
        return "site-holds " + site.get(SiteModel.ID) + " " + RecordCodes.codeUnjudged(SiteModel.MODEL_ID,
            String.valueOf((Object) site.get(SiteModel.ID))) + " " + (from == null ? "none" : from);
    }

    /**
     * @return "site-files", then the files the live address of that name serves, as a move reads them: their count,
     *         bytes and one sha256 over every path and content; "site-files none" without one
     */
    static @NonNull String siteFiles(@NonNull String name) {
        try {
            return filesOf(name);
        } catch (IOException unread) {
            throw new UncheckedIOException(unread);
        }
    }

    private static @NonNull String filesOf(@NonNull String name) throws IOException {
        Row site = liveSite(name);
        if (site == null) {
            return "site-files none";
        }
        List<MovedAddress.Listed> files = new ArrayList<>(MovedAddress.files(site));
        files.sort(Comparator.comparing(MovedAddress.Listed::path));
        MessageDigest digest = DigestAlgorithm.SHA_256.digest();
        for (MovedAddress.Listed file : files) {
            digest.update(file.path().getBytes(StandardCharsets.UTF_8));
            try (var in = file.storage().get(file.key())) {
                digest.update(in.readAllBytes());
            }
        }
        return "site-files " + files.size() + " " + MovedAddress.bytesOf(files) + " "
            + HexFormat.of().formatHex(digest.digest()).substring(0, 16);
    }

    /** @return "site-stored <n>", the objects every storage the newest record of that name reads holds of it */
    static @NonNull String siteStored(@NonNull String name) {
        Row site = Objects.requireNonNull(anySite(name), "a record of that name");
        long stored = 0;
        for (String storage : SiteFiles.readStorageNamesOf(RawValues.map(site.get(SiteModel.SETTINGS)))) {
            stored += SiteFiles.storageNamed(storage).objects(SiteFiles.keysOf(site.get(SiteModel.ID))).size();
        }
        return "site-stored " + stored;
    }

    /** @return "site-upload uploaded", or "site-upload refused" and the refusal's words, of a file put as a person */
    static @NonNull String siteUpload(@NonNull String name, @NonNull String path, @NonNull String text) {
        try {
            return uploaded(name, path, text);
        } catch (IOException unwritten) {
            throw new UncheckedIOException(unwritten);
        }
    }

    private static @NonNull String uploaded(@NonNull String name, @NonNull String path, @NonNull String text)
            throws IOException {
        return uploadedInto(Objects.requireNonNull(liveSite(name), "a live address of that name").get(SiteModel.ID),
            path, text);
    }

    /** @return {@link #siteUpload} into the site {@code siteId}, whatever its name or state */
    static @NonNull String uploadedInto(int siteId, @NonNull String path, @NonNull String text) throws IOException {
        Path upload = Files.createTempFile("site-upload", ".txt");
        try {
            Files.writeString(upload, text);
            new FileVerbs().uploadFrom(FileRoot.site(siteId), path, upload, true);
            return "site-upload uploaded";
        } catch (Violations refused) {
            return "site-upload refused " + HohenheimViolations.reasonOf(refused);
        } finally {
            Files.deleteIfExists(upload);
        }
    }

    /**
     * @return "site-codes", then the current codes of the newest record of that name here, its first address, its
     *         redirect and its protected path; "none" for each that is not here
     */
    static @NonNull String siteCodes(@NonNull String name) {
        Row site = anySite(name);
        if (site == null) {
            return "site-codes none";
        }
        int id = site.get(SiteModel.ID);
        Row domain = Models.get(SiteDomainModel.class).find().noCache().where(SiteDomainModel.SITE_ID.eq(id)).first();
        Row redirect = Models.get(SiteRedirectModel.class).find().noCache().where(SiteRedirectModel.SITE_ID.eq(id))
            .first();
        Row path = Models.get(ProtectedPathModel.class).find().noCache().where(ProtectedPathModel.SITE_ID.eq(id))
            .first();
        return "site-codes " + String.join(" ", codeOrKey(SiteModel.MODEL_ID, id, false),
            domain == null ? "none" : codeOrKey(SiteDomainModel.MODEL_ID, domain.get(SiteDomainModel.ID), false),
            redirect == null ? "none" : codeOrKey(SiteRedirectModel.MODEL_ID, redirect.get(SiteRedirectModel.ID),
                false),
            path == null ? "none" : codeOrKey(ProtectedPathModel.MODEL_ID, path.get(ProtectedPathModel.ID), false));
    }

    /** @return "untrash-site restored", or the refusal's words, of the newest record of that name taken out of the trash */
    static @NonNull String untrashSite(@NonNull String name) {
        Row site = Objects.requireNonNull(anySite(name), "a record of that name");
        try {
            SiteModel.SOFT_DELETE.restore(site);
            return "untrash-site restored";
        } catch (Violations refused) {
            return "untrash-site " + HohenheimViolations.reasonOf(refused);
        }
    }

    /** @return "site-facts", then the move facts the newest record of that name holds, sorted; "none" for none */
    static @NonNull String siteFacts(@NonNull String name) {
        Row site = Objects.requireNonNull(anySite(name), "a record of that name");
        List<String> held = new ArrayList<>();
        for (String key : SiteMoveFacts.KEYS) {
            if (SiteMoveFacts.of(site, key) != null) {
                held.add(key);
            }
        }
        held.sort(null);
        return "site-facts " + (held.isEmpty() ? "none" : String.join(",", held));
    }

    /**
     * Saves the live address of that name as a writer posting stale settings does: its move facts left out and one
     * of them set; the save keeps the stored facts.
     */
    static void plantFacts(@NonNull String name) {
        Row site = Objects.requireNonNull(liveSite(name), "a live address of that name");
        Map<String, Object> settings = SiteMoveFacts.without(site.get(SiteModel.SETTINGS));
        settings.put(SiteMoveFacts.MOVE_TO, "planted");
        site.set(SiteModel.SETTINGS, settings);
        Models.get(SiteModel.class).save(site);
    }

    /**
     * @return "records", then how many sites (trashed included), addresses, redirects, protected paths and certificates
     *         this server stores
     */
    static @NonNull String recordCounts() {
        return "records " + Models.get(SiteModel.class).find().noCache().withTrashed().count() + " "
            + Models.get(SiteDomainModel.class).find().noCache().count() + " "
            + Models.get(SiteRedirectModel.class).find().noCache().count() + " "
            + Models.get(ProtectedPathModel.class).find().noCache().count() + " "
            + Models.get(CertificateModel.class).find().noCache().count();
    }

    /** @return "site-leftovers <n>", the records of that name a finished move away left in this server's trash */
    static @NonNull String siteLeftovers(@NonNull String name) {
        return "site-leftovers " + Models.get(SiteModel.class).find().noCache().withTrashed()
            .where(SiteModel.NAME.eq(name)).all().stream().filter(site -> SiteModel.SOFT_DELETE.isTrashed(site)
                && SiteMoveFacts.of(site, SiteMoveFacts.MOVED_TO) != null).count();
    }

    /**
     * @return "live" once the address of that name is served here again, "trashed" once its retire here is done; null
     *         while it is still leaving, in the trash or not
     */
    static @Nullable String addressSettled(@NonNull String name) {
        Row site = anySite(name);
        if (site != null && SiteMoveFacts.of(site, SiteMoveFacts.MOVE_TO) != null) {
            return null;
        }
        return liveSite(name) != null ? "live" : "trashed";
    }

    /**
     * @return "site-change done", or "site-change refused" and the refusal's words, of a person's rename of
     *         {@code from} to {@code to} in the files of the site {@code siteId}, or a delete of {@code from} when
     *         {@code to} is "-"
     */
    static @NonNull String siteChange(int siteId, @NonNull String from, @NonNull String to) {
        try {
            if ("-".equals(to)) {
                new FileVerbs().delete(FileRoot.site(siteId), from);
            } else {
                new FileVerbs().rename(FileRoot.site(siteId), from, to);
            }
            return "site-change done";
        } catch (Violations refused) {
            return "site-change refused " + HohenheimViolations.reasonOf(refused);
        }
    }

    /** @return {@link #siteChange} in the live address of that name */
    static @NonNull String siteChange(@NonNull String name, @NonNull String from, @NonNull String to) {
        return siteChange(Objects.requireNonNull(liveSite(name), "a live address of that name").get(SiteModel.ID),
            from, to);
    }

    /**
     * @return "site-tool written", or "site-tool unavailable" and the words of a refusal made before the call took its
     *         record, or "site-tool refused" and any other refusal's words: the file tool's write of {@code text} as
     *         {@code path} into the live address of that name, asked by its operator
     */
    static @NonNull String siteToolWrite(@NonNull String name, @NonNull String path, @NonNull String text) {
        Row site = Objects.requireNonNull(liveSite(name), "a live address of that name");
        try {
            OperationPipeline.invoke(OperationRequest.of(InstanceFileOperations.WRITE_SITE,
                    CmsPlacementSurface.ADMIN_ACTION).caller(TenantConduits.operator())
                .subjectKeys(List.of(String.valueOf((Object) site.get(SiteModel.ID))))
                .form(Map.of(InstanceFileOperations.PATH.getName(), path, InstanceFileOperations.CONTENT.getName(),
                    text)).invocation(Uuids.v7())).value();
            return "site-tool written";
        } catch (DomainRefusal refused) {
            boolean unclaimed = refused.reason() == ZenitRefusalReason.OPERATION_UNAVAILABLE
                && refused.externalReceiptKey() == null;
            return "site-tool " + (unclaimed ? "unavailable " : "refused ")
                + (refused.words() == null ? refused.getMessage() : english(refused.words()));
        } catch (Violations refused) {
            return "site-tool refused " + HohenheimViolations.reasonOf(refused);
        }
    }

    /**
     * @return "staged" and the bytes the files under this server's staging folder hold, but a transfer of the code
     *         {@code code} this server receives
     */
    static @NonNull String staged(@NonNull String code) {
        Path root = InstanceBackups.stagingRoot();
        if (!Files.isDirectory(root)) {
            return "staged 0";
        }
        try (Stream<Path> paths = Files.walk(root)) {
            return "staged " + paths.filter(Files::isRegularFile)
                .filter(path -> !root.relativize(path).getName(0).toString().startsWith(
                    AppMoveReceiver.stagingPrefixOf(code)))
                .mapToLong(path -> {
                    try {
                        return Files.size(path);
                    } catch (IOException gone) {
                        return 0;
                    }
                }).sum();
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }

    /**
     * The live site of that name serves {@code hostname} too, which no certificate covers, and redirects /plain to
     * /plain-landed: an answer of the server serving it that no app gives. The name has a second entry at the path
     * prefix /p, stripped; each entry answers with a response header of its own (X-Served-As: plain, X-Path-Entry:
     * prefix).
     */
    static void plainName(@NonNull String siteName, @NonNull String hostname) {
        int siteId = Objects.requireNonNull(liveSite(siteName), "a live site of that name").get(SiteModel.ID);
        Row plain = domainRow(siteId, hostname, null);
        plain.set(SiteDomainModel.RESPONSE_HEADERS, Map.of("X-Served-As", "plain"));
        Models.get(SiteDomainModel.class).save(plain);
        Row prefixed = domainRow(siteId, hostname, null);
        prefixed.set(SiteDomainModel.PATH, "/p");
        prefixed.set(SiteDomainModel.STRIP_PATH, true);
        prefixed.set(SiteDomainModel.RESPONSE_HEADERS, Map.of("X-Path-Entry", "prefix"));
        Models.get(SiteDomainModel.class).save(prefixed);
        redirect(siteId, "/plain", "/plain-landed");
    }

    /** Stores an exact address of the site, plain http allowed, served with the certificate {@code certificateId}. */
    private static void domain(int siteId, @NonNull String hostname, @Nullable Integer certificateId) {
        Models.get(SiteDomainModel.class).save(domainRow(siteId, hostname, certificateId));
    }

    /** @return an exact address of the site as {@link #domain} stores it, not stored yet */
    private static @NonNull Row domainRow(int siteId, @NonNull String hostname, @Nullable Integer certificateId) {
        Row domain = Models.get(SiteDomainModel.class).createEmptyRow();
        domain.set(SiteDomainModel.SITE_ID, siteId);
        domain.set(SiteDomainModel.HOSTNAME, hostname);
        domain.set(SiteDomainModel.MATCH_TYPE, SiteDomainModel.MATCH_EXACT);
        domain.set(SiteDomainModel.FORCE_SSL, false);
        domain.set(SiteDomainModel.CERTIFICATE_ID, certificateId);
        return domain;
    }

    /** Stores an exact redirect of the site from {@code from} to {@code target}. */
    private static void redirect(int siteId, @NonNull String from, @NonNull String target) {
        Row redirect = Models.get(SiteRedirectModel.class).createEmptyRow();
        redirect.set(SiteRedirectModel.SITE_ID, siteId);
        redirect.set(SiteRedirectModel.FROM_PATH, from);
        redirect.set(SiteRedirectModel.MATCH, SiteRedirectModel.MATCH_EXACT);
        redirect.set(SiteRedirectModel.TARGET, target);
        Models.get(SiteRedirectModel.class).save(redirect);
    }

    /** @return {@code in} with the first byte it hands out changed, as a file changed on its way */
    static @NonNull InputStream changingFirstByte(@NonNull InputStream in) {
        return new FilterInputStream(in) {
            private boolean changed;

            @Override
            public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
                int read = super.read(buffer, offset, length);
                if (read > 0 && !this.changed) {
                    buffer[offset] ^= 1;
                    this.changed = true;
                }
                return read;
            }
        };
    }

    /** @return {@code in} reading one byte past its end, as a file that grew on its way */
    static @NonNull InputStream growingByOne(@NonNull InputStream in) {
        return new SequenceInputStream(in, new ByteArrayInputStream(new byte[] {'+'}));
    }

    /** The material "cert-material NAME off" set aside, by the certificate's name. */
    private static final Map<String, String> SET_ASIDE = new ConcurrentHashMap<>();

    /**
     * Sets the material of the certificate of that name aside, or puts it back, its row, names and status kept, as a
     * row whose material failed to load; the proxy reloads as after any certificate write.
     *
     * @return "cert-material loaded" or "cert-material unloaded": whether this proxy's store holds it now
     */
    static @NonNull String certMaterial(@NonNull String niceName, boolean on) {
        Row certificate = Objects.requireNonNull(Models.get(CertificateModel.class).find().noCache()
            .where(CertificateModel.NICE_NAME.eq(niceName)).first(), "a certificate of that name");
        if (on) {
            certificate.set(CertificateModel.CERTIFICATE_PEM, SET_ASIDE.remove(niceName));
        } else {
            SET_ASIDE.put(niceName, Objects.requireNonNull(certificate.get(CertificateModel.CERTIFICATE_PEM)));
            certificate.set(CertificateModel.CERTIFICATE_PEM, null);
        }
        Models.get(CertificateModel.class).save(certificate);
        // The write's own hook reloads after its commit; asked again here, so the answer reads the reloaded store.
        ProxyReloadHooks.reload();
        return "cert-material " + (CertificateCoverage.loaded(certificate) ? "loaded" : "unloaded");
    }

    /** What "https-gate HOST off" took away, by hostname: each address row's force_ssl and its latch, by row id. */
    private static final Map<String, Map<Integer, List<Boolean>>> GATES = new ConcurrentHashMap<>();

    /** What the global force-HTTPS setting was before "https-gate HOST off", by hostname. */
    private static final Map<String, Boolean> FORCED = new ConcurrentHashMap<>();

    /**
     * Takes this server's force-HTTPS gate for the hostname away, or puts it back as it was: the global setting, and
     * the force_ssl of every address row of it with its latch disarmed (a working certificate latched it on); the
     * proxy then rebuilds its routes. Gates taken away in turn are put back in the reverse turn; taken away again
     * before it is put back, the first saved state stays, and putting back a row none was taken from leaves it.
     *
     * @return "https-gate off N" or "https-gate on N", N the address rows of the hostname
     */
    static @NonNull String httpsGate(@NonNull String hostname, boolean on) {
        if (on) {
            Boolean was = FORCED.remove(hostname);
            if (was != null) {
                Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.FORCE_HTTPS, was);
            }
        } else {
            FORCED.putIfAbsent(hostname, Boolean.TRUE.equals(Zenit.SETTINGS_VALUES.getValue(
                HohenheimSettings.Proxy.FORCE_HTTPS)));
            Zenit.SETTINGS_VALUES.setValue(HohenheimSettings.Proxy.FORCE_HTTPS, false);
        }
        Map<Integer, List<Boolean>> taken = on ? Objects.requireNonNullElse(GATES.remove(hostname), Map.of())
            : GATES.computeIfAbsent(hostname, ignored -> new ConcurrentHashMap<>());
        List<Row> domains = Models.get(SiteDomainModel.class).find().noCache()
            .where(SiteDomainModel.HOSTNAME.eq(hostname)).all();
        for (Row domain : domains) {
            int id = domain.get(SiteDomainModel.ID);
            List<Boolean> was = taken.get(id);
            if (on && was == null) {
                continue;
            }
            if (!on) {
                taken.putIfAbsent(id, List.of(Boolean.TRUE.equals(domain.get(SiteDomainModel.FORCE_SSL)),
                    Boolean.TRUE.equals(domain.get(SiteDomainModel.FORCE_SSL_AUTO))));
            }
            Models.get(SiteDomainModel.class).find().where(SiteDomainModel.ID.eq(id))
                .assign(SiteDomainModel.FORCE_SSL, on && was != null && was.get(0))
                .assign(SiteDomainModel.FORCE_SSL_AUTO, on && was != null && was.get(1)).updateAll();
        }
        ProxyReloadHooks.reload();
        return "https-gate " + (on ? "on " : "off ") + domains.size();
    }

    /**
     * @return "routed" when the route table this server's proxy builds now serves the site {@code siteId}, else
     *         "not routed": the table itself, built as a reload builds it
     */
    static @NonNull String routed(int siteId) {
        CertificateStore certificates = new CertificateStore();
        certificates.loadFromDatabase();
        SiteDispatcher dispatcher = new SiteDispatcher(new AcmeService(certificates), new InMemorySessionStore(60),
            certificates);
        try {
            dispatcher.reloadRoutes();
            return dispatcher.servedNamesOn("127.0.0.1").names().stream().anyMatch(served -> served.siteId() == siteId)
                ? "routed" : "not routed";
        } finally {
            dispatcher.shutdown();
        }
    }

    /** @return "place-holds <n>", the objects this server's own site-files place keeps of the site {@code siteId} */
    static @NonNull String placeHolds(int siteId) {
        return "place-holds " + SiteFiles.storageNamed(SiteFiles.STORAGE).objects(SiteFiles.keysOf(siteId)).size();
    }

    /**
     * Stops the landing of the arriving site {@code siteId} as a restart of this server does: its record made before
     * this process, the boot recovery, and every ticket and transfer forgotten; as the system, as a boot runs, never as
     * the person the landing runs for.
     *
     * @return "taken-back" when the boot took it back, else "kept"
     */
    static @NonNull String restartedWhileLanding(int siteId) {
        return ExecutionIdentity.supplyDetachedAsSystem(HohenheimSystemPurposes.APP_MOVE_SETTLE, () -> {
            Row arriving = Objects.requireNonNull(Models.get(SiteModel.class).find().noCache()
                .where(SiteModel.ID.eq(siteId)).first(), "the arriving site");
            arriving.set(SiteModel.CREATED_AT, BootSettle.processStart().minus(Duration.ofHours(1)));
            Models.get(SiteModel.class).save(arriving);
            // The boot's take-back first, then the transfers forgotten: no settle asked meanwhile races the boot.
            AppMoveReceiver.recoverInterrupted();
            AppMoveReceiver.forgetAll();
            return Models.get(SiteModel.class).find().withTrashed().noCache().where(SiteModel.ID.eq(siteId))
                .first() == null ? "taken-back" : "kept";
        });
    }

    /**
     * @return "site-slugs", the slug of the live address of that name here ("none" without one), and the slugs of
     *         what moves away left of it in the trash, comma-joined ("none" for none)
     */
    static @NonNull String siteSlugs(@NonNull String name) {
        Row live = liveSite(name);
        List<String> left = Models.get(SiteModel.class).find().noCache().withTrashed()
            .where(SiteModel.NAME.eq(name)).all().stream().filter(site -> SiteModel.SOFT_DELETE.isTrashed(site)
                && SiteMoveFacts.of(site, SiteMoveFacts.MOVED_TO) != null)
            .map(site -> String.valueOf((Object) site.get(SiteModel.SLUG))).sorted().toList();
        return "site-slugs " + (live == null ? "none" : live.get(SiteModel.SLUG)) + " "
            + (left.isEmpty() ? "none" : String.join(",", left));
    }

    /** Sets this server's own host's public IPv4, which a moved address's names point at. */
    static void localIp(@NonNull String ipv4) {
        Row local = Objects.requireNonNull(Models.get(HostModel.class).findById(HostModel.localHostId()));
        local.set(HostModel.PUBLIC_IPV4, "none".equals(ipv4) ? null : ipv4);
        Models.get(HostModel.class).save(local);
    }

    /** Sets the public IPv4 of the Docker host of {@code hostName} here ({@link #releaseHost}), or "none". */
    static void dockerHostIp(@NonNull String hostName, @NonNull String ipv4) {
        Row host = Objects.requireNonNull(Models.get(HostModel.class).findById(releaseHostId(hostName)));
        host.set(HostModel.PUBLIC_IPV4, "none".equals(ipv4) ? null : ipv4);
        Models.get(HostModel.class).save(host);
    }

    /** @return the id of the host of the fake runtime of that name, admitted with {@code ipv4} on first use */
    static int fakeHost(@NonNull String hostName, @NonNull String ipv4) {
        FakeNativeDaemons.register();
        Row host = Models.get(HostModel.class).findByName(hostName);
        int id = host != null ? host.get(HostModel.ID) : HostFixtures.admittedIncusHost(hostName);
        Row admitted = Models.get(HostModel.class).findById(id);
        String wanted = "none".equals(ipv4) ? null : ipv4;
        if (!Objects.equals(wanted, admitted.get(HostModel.PUBLIC_IPV4))) {
            admitted.set(HostModel.PUBLIC_IPV4, wanted);
            Models.get(HostModel.class).save(admitted);
        }
        return id;
    }

    /**
     * Readies this JVM to host moved apps: the fake runtime, its folder storage, a host of {@code hostName} answering
     * {@code ipv4}, and {@code uid} as the workload a folder that lands is given.
     *
     * @return the host's id
     */
    static int hosting(@NonNull String hostName, @NonNull String ipv4, int uid) {
        FakeNativeDaemons.register();
        volumes();
        FakeNativeDaemons.VOLUME_OWNER.set(uid);
        return fakeHost(hostName, ipv4);
    }

    /**
     * @return "holds", then the live app of that name here: its id, code, status, host name and the server it is still
     *         arriving from ("none" when it landed); "holds none" when no live app has the name
     */
    static @NonNull String holds(@NonNull String name) {
        Row app = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        if (app == null) {
            return "holds none";
        }
        int id = app.get(InstanceModel.ID);
        Object from = app.get(InstanceModel.MOVE_FROM);
        return "holds " + id + " " + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id)) + " "
            + app.get(InstanceModel.STATUS) + " " + HostModel.nameOf(app.get(InstanceModel.HOST_ID)) + " "
            + (from == null ? "none" : from);
    }

    /** @return how many records of that name a move away left in this server's trash */
    static long leftovers(@NonNull String name) {
        return Models.get(InstanceModel.class).find().noCache().withTrashed().where(InstanceModel.NAME.eq(name))
            .all().stream().filter(app -> InstanceModel.SOFT_DELETE.isTrashed(app)
                && app.get(InstanceModel.MOVE_TO) != null).count();
    }

    /**
     * @return "forwards", the server the record a move away left here of the app {@code name} forwards its addresses
     *         to and the seconds until its forward ends; "forwards none" when nothing of it forwards
     */
    static @NonNull String forwards(@NonNull String name) {
        for (Row left : Models.get(InstanceModel.class).find().noCache().withTrashed()
                .where(InstanceModel.NAME.eq(name)).where(InstanceModel.MOVE_TO.isNotNull()).all()) {
            Instant until = left.get(InstanceModel.FORWARD_UNTIL);
            if (until != null && until.isAfter(Now.instant())) {
                return "forwards " + left.get(InstanceModel.MOVE_TO_NAME) + " "
                    + Duration.between(Now.instant(), until).toSeconds();
            }
        }
        return "forwards none";
    }

    /** @return whether no record a move away left here of the app {@code name} holds a forward, nor its end */
    static boolean forwardCleared(@NonNull String name) {
        return Models.get(InstanceModel.class).find().noCache().withTrashed().where(InstanceModel.NAME.eq(name))
            .where(InstanceModel.MOVE_TO.isNotNull()).all().stream()
            .allMatch(left -> left.get(InstanceModel.FORWARD_UNTIL) == null
                && left.get(InstanceModel.FORWARD_TO) == null);
    }

    /**
     * @return "address-holders", then each site holding the address here as "name:live" or "name:trashed",
     *         comma-separated; "none" for none
     */
    static @NonNull String addressHolders(@NonNull String hostname) {
        List<Integer> sites = Models.get(SiteDomainModel.class).find().noCache()
            .where(SiteDomainModel.HOSTNAME.eq(hostname)).all().stream()
            .map(domain -> (Integer) domain.get(SiteDomainModel.SITE_ID)).toList();
        List<String> holders = sites.isEmpty() ? List.of() : Models.get(SiteModel.class).find().noCache()
            .withTrashed().where(SiteModel.ID.in(sites)).orderBy(SiteModel.ID, SortOrder.ASC).all().stream()
            .map(site -> site.get(SiteModel.NAME) + ":"
                + (SiteModel.SOFT_DELETE.isTrashed(site) ? "trashed" : "live"))
            .toList();
        return "address-holders " + (holders.isEmpty() ? "none" : String.join(",", holders));
    }

    /**
     * @return whether the certificate of that name is among those this server's renewal orders, looked at {@code ahead}
     *         from now with the forwards it runs now
     */
    static boolean certDue(@NonNull String niceName, @NonNull Duration ahead) {
        Row certificate = Models.get(CertificateModel.class).find().noCache()
            .where(CertificateModel.NICE_NAME.eq(niceName)).first();
        return certificate != null && AcmeService.findRenewalCandidates(Models.get(CertificateModel.class),
            Now.instant().plus(ahead)).stream().anyMatch(due -> Objects.equals(due.get(CertificateModel.ID),
                certificate.get(CertificateModel.ID)));
    }

    /** @return "cert-rows" and the comma-joined ids of every certificate row here naming {@code hostname}, or "none" */
    static @NonNull String certRows(@NonNull String hostname) {
        String named = hostname.toLowerCase(Locale.ROOT);
        List<String> ids = new ArrayList<>();
        for (Row certificate : Models.get(CertificateModel.class).find().noCache()
                .orderBy(CertificateModel.ID, SortOrder.ASC).all()) {
            if (CertificateCoverage.namesOf(certificate).contains(named)) {
                ids.add(String.valueOf((Object) certificate.get(CertificateModel.ID)));
            }
        }
        return "cert-rows " + (ids.isEmpty() ? "none" : String.join(",", ids));
    }

    /** Makes this proxy's TLS dials trust the certificates of those names, as their only authorities. */
    static void trust(@NonNull List<String> niceNames) {
        List<X509Certificate> anchors = new ArrayList<>();
        try {
            for (String niceName : niceNames) {
                Row certificate = Objects.requireNonNull(Models.get(CertificateModel.class).find().noCache()
                    .where(CertificateModel.NICE_NAME.eq(niceName)).first(), "a certificate of that name");
                anchors.add((X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(
                    new ByteArrayInputStream(String.valueOf((Object) certificate.get(CertificateModel.CERTIFICATE_PEM))
                        .getBytes(StandardCharsets.US_ASCII))));
            }
        } catch (CertificateException unreadable) {
            throw new IllegalStateException("the certificate was not read", unreadable);
        }
        SiteDispatcher.overrideTrustedUpstreamSslContextForTests(UpstreamTrust.contextTrusting(
            anchors.toArray(new X509Certificate[0])));
    }

    /**
     * The live site of that name serves {@code hostname} too, with the certificate {@code certificateName} of its own
     * that also names {@code stays}, an address no site of the app serves.
     */
    static void sharedName(@NonNull String siteName, @NonNull String certificateName, @NonNull String hostname,
                           @NonNull String stays) {
        int siteId = Objects.requireNonNull(liveSite(siteName), "a live site of that name").get(SiteModel.ID);
        List<String> named = List.of(hostname, stays);
        domain(siteId, hostname, certificate(certificateName, named, issue(named)).get(CertificateModel.ID));
    }

    /**
     * @return "cert-codes", then every certificate here as "id:nice name:names:auto renew", then every code row of the
     *         certificate kind as "key/code/current or retired at": what a failed step about a moved certificate's
     *         code says of each server
     */
    static @NonNull String certificateCodes() {
        List<String> said = new ArrayList<>();
        for (Row certificate : Models.get(CertificateModel.class).find().noCache().all()) {
            said.add(certificate.get(CertificateModel.ID) + ":" + certificate.get(CertificateModel.NICE_NAME) + ":"
                + certificate.get(CertificateModel.DOMAIN_NAMES_TEXT) + ":"
                + certificate.get(CertificateModel.AUTO_RENEW));
        }
        said.add("|");
        for (Row code : new RecordCodeModel(Models.get(CertificateModel.class).getResolvedDatasource()).find()
                .noCache().where(RecordCodeModel.MODEL.eq(CertificateModel.MODEL_ID.toString())).all()) {
            Object retired = code.get(RecordCodeModel.RETIRED_AT);
            said.add(code.get(RecordCodeModel.RECORD_KEY) + "/" + code.get(RecordCodeModel.CODE) + "/"
                + (retired == null ? "current" : retired));
        }
        return "cert-codes " + String.join(" ", said);
    }

    /**
     * @return "moved-codes" (or "moved-keys" for {@code keys}), then the current codes (or keys) of the live app of
     *         that name, else of the one record of it a move away left in the trash here, of its site, the site's
     *         address and the certificate that address is served with; "none" for each that is not here
     */
    static @NonNull String movedCodes(@NonNull String name, boolean keys) {
        Row app = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        if (app == null) {
            List<Row> left = Models.get(InstanceModel.class).find().noCache().withTrashed()
                .where(InstanceModel.NAME.eq(name)).where(InstanceModel.MOVE_TO.isNotNull()).all();
            app = left.size() == 1 && InstanceModel.SOFT_DELETE.isTrashed(left.getFirst()) ? left.getFirst() : null;
        }
        String said = keys ? "moved-keys" : "moved-codes";
        if (app == null) {
            return said + " none";
        }
        Row site = Models.get(SiteModel.class).find().noCache().withTrashed()
            .where(SiteModel.INSTANCE_ID.eq(app.get(InstanceModel.ID))).first();
        Row domain = site == null ? null : Models.get(SiteDomainModel.class).find().noCache()
            .where(SiteDomainModel.SITE_ID.eq(site.get(SiteModel.ID))).first();
        Object certificate = domain == null ? null : domain.get(SiteDomainModel.CERTIFICATE_ID);
        return said + " " + String.join(" ", codeOrKey(InstanceModel.MODEL_ID, app.get(InstanceModel.ID), keys),
            site == null ? "none" : codeOrKey(SiteModel.MODEL_ID, site.get(SiteModel.ID), keys),
            domain == null ? "none" : codeOrKey(SiteDomainModel.MODEL_ID, domain.get(SiteDomainModel.ID), keys),
            certificate == null ? "none" : codeOrKey(CertificateModel.MODEL_ID, certificate, keys));
    }

    private static @NonNull String codeOrKey(@NonNull Identifier model, @NonNull Object key, boolean keys) {
        return keys ? String.valueOf(key) : String.valueOf(RecordCodes.codeUnjudged(model, String.valueOf(key)));
    }

    /** @return the uid the app's folder was given on this JVM's host, "none" when it was given none */
    static @NonNull String ownerOf(int appId) {
        Row folder = InstanceVolumes.declaredFor(appId).getFirst();
        String host = HostModel.nameOf(Models.get(InstanceModel.class).findById(appId).get(InstanceModel.HOST_ID));
        Integer owner = FakeHostVolumes.restoredOwner(host, InstanceVolumes.hostPathOf(folder, host));
        return owner == null ? "none" : String.valueOf(owner);
    }

    /**
     * @return "nothing" when nothing of the app {@code name} of code {@code code} is here (no app, no site, no address,
     *         no staged transfer of it), else "left" and what is, comma-separated
     */
    static @NonNull String leftOf(@NonNull String name, @NonNull String hostname, @NonNull String code) {
        List<String> left = new ArrayList<>();
        if (Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first() != null) {
            left.add("app");
        }
        if (Models.get(SiteModel.class).find().noCache().where(SiteModel.NAME.eq(name + "-site")).first() != null) {
            left.add("site");
        }
        if (Models.get(SiteDomainModel.class).find().noCache().where(SiteDomainModel.HOSTNAME.eq(hostname))
                .first() != null) {
            left.add("address");
        }
        try (Stream<Path> staged = Files.isDirectory(InstanceBackups.stagingRoot())
                ? Files.list(InstanceBackups.stagingRoot()) : Stream.empty()) {
            if (staged.anyMatch(path -> path.getFileName().toString().startsWith(
                    AppMoveReceiver.stagingPrefixOf(code)))) {
                left.add("staging");
            }
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
        return left.isEmpty() ? "nothing" : "left " + String.join(",", left);
    }

    /**
     * @return "serves", the site whose address it is, then the sha256 of the certificate the proxy's store answers a
     *         handshake for it with, space-separated; each "none" when there is none
     */
    static @NonNull String serves(@NonNull String hostname) {
        Row domain = Models.get(SiteDomainModel.class).find().noCache()
            .where(SiteDomainModel.HOSTNAME.eq(hostname)).first();
        Row site = domain == null ? null : Models.get(SiteModel.class).find().noCache()
            .where(SiteModel.ID.eq(domain.get(SiteDomainModel.SITE_ID))).first();
        CertificateStore store = new CertificateStore();
        store.loadFromDatabase();
        String alias = store.resolveAlias(hostname);
        X509Certificate[] chain = alias == null ? null : store.getDelegateKeyManager().getCertificateChain(alias);
        String sha;
        try {
            sha = chain == null || chain.length == 0 ? "none" : SecureTokens.sha256Hex(chain[0].getEncoded());
        } catch (Exception unreadable) {
            throw new IllegalStateException(unreadable);
        }
        return "serves " + (site == null ? "none" : site.get(SiteModel.NAME)) + " " + sha;
    }

    /**
     * Gives the address {@code hostname} here the path prefix {@code path}, stripped, and the one response header
     * {@code header}, when a path is given.
     *
     * @return "address-shape", its path prefix, whether it strips it and its response headers by name; "address-shape
     *         none" when no address here has the name
     */
    static @NonNull String addressShape(@NonNull String hostname, @Nullable String path, @Nullable String header,
                                        @Nullable String value) {
        Row domain = Models.get(SiteDomainModel.class).find().noCache()
            .where(SiteDomainModel.HOSTNAME.eq(hostname)).first();
        if (domain == null) {
            return "address-shape none";
        }
        if (path != null && header != null && value != null) {
            domain.set(SiteDomainModel.PATH, path);
            domain.set(SiteDomainModel.STRIP_PATH, true);
            domain.set(SiteDomainModel.RESPONSE_HEADERS, Map.of(header, value));
            Models.get(SiteDomainModel.class).save(domain);
        }
        return "address-shape " + domain.get(SiteDomainModel.PATH) + " " + domain.get(SiteDomainModel.STRIP_PATH)
            + " " + new TreeMap<>(RawValues.map(domain.get(SiteDomainModel.RESPONSE_HEADERS)));
    }

    /** @return what the app's folder holds in {@code file} on this server, "none" when it holds no such file */
    static @NonNull String readFile(int appId, @NonNull String file) {
        Path path = fileOf(appId, file);
        try {
            return Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8) : "none";
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    /** Writes {@code bytes} as {@code file} into the app's folder on this server. */
    static void writeFile(int appId, @NonNull String file, byte @NonNull [] bytes) {
        Path path = fileOf(appId, file);
        try {
            Files.createDirectories(path.getParent());
            Files.write(path, bytes);
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    /** Writes {@code size} random bytes as {@code file} into the app's folder: an archive that needs several parts. */
    static void writeNoise(int appId, @NonNull String file, int size) {
        byte[] noise = new byte[size];
        new SecureRandom().nextBytes(noise);
        writeFile(appId, file, noise);
    }

    /** Removes {@code file} from the app's folder on this server. */
    static void removeFile(int appId, @NonNull String file) {
        try {
            Files.deleteIfExists(fileOf(appId, file));
        } catch (IOException failed) {
            throw new UncheckedIOException(failed);
        }
    }

    /** @return the app's config files here as "path=content", joined by semicolons */
    static @NonNull String configOf(int appId) {
        List<String> configs = new ArrayList<>();
        for (Row file : Models.get(InstanceFileModel.class).findByInstanceId(appId)) {
            configs.add(file.get(InstanceFileModel.CONTAINER_PATH) + "=" + file.get(InstanceFileModel.CONTENT));
        }
        return String.join(";", configs);
    }

    /** @return the run's row here, by its invocation id or its run code; null when none is stored */
    private static @Nullable Row runRow(@NonNull String invocationOrCode) {
        boolean coded = !invocationOrCode.contains("-");
        String key = coded ? RecordCodes.keyOfCode(OperationRunModel.MODEL_ID, invocationOrCode) : null;
        return coded && key == null ? null : Models.get(OperationRunModel.class).find().noCache()
            .where(key != null ? OperationRunModel.ID.eq(Long.valueOf(key))
                : OperationRunModel.INVOCATION_ID.eq(UUID.fromString(invocationOrCode))).first();
    }

    /**
     * Waits until the run named by {@code invocationOrCode} here ended (its invocation id, or its run code as an
     * assistant's tool answered it), as this server's operator reads it: a run of an app since moved away is read
     * through the app in the trash.
     *
     * @return its status, then each step's line in English ("skipped" for one passed over), then its outcome, all
     *         separated by " | "
     */
    static @NonNull String runOf(@NonNull String invocationOrCode) {
        OperationRun ended;
        try {
            ended = CommittedWrites.awaitValue(OperationRunModel.MODEL_ID, Duration.ofSeconds(50), () -> {
                Row row = runRow(invocationOrCode);
                OperationRun found = row == null ? null
                    : OperationRuns.of(row.get(OperationRunModel.ID), TenantConduits.operator());
                return found != null && found.status().isTerminal() ? found : null;
            });
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
        if (ended == null) {
            // Says which link failed, so a red names its cause: the code, the row, the operator's read, or its end.
            Row row = runRow(invocationOrCode);
            OperationRun read = row == null ? null
                : OperationRuns.of(row.get(OperationRunModel.ID), TenantConduits.operator());
            return "unended " + (row == null ? "no-run"
                : read == null ? "unreadable " + row.get(OperationRunModel.SUBJECT_TYPE) + "/"
                    + row.get(OperationRunModel.SUBJECT_KEY) : read.status().name());
        }
        List<String> parts = new ArrayList<>();
        parts.add(ended.status().name());
        int steps = ended.stepsTotal() == null ? 0 : Math.toIntExact(ended.stepsTotal());
        for (int step = 0; step < steps; step++) {
            Microcopy detail = ended.stepDetail(step);
            parts.add(ended.skipped(step) ? "skipped" : detail == null ? "-" : english(detail));
        }
        parts.add(ended.outcome() == null ? "-" : english(ended.outcome()));
        return String.join(" | ", parts);
    }

    /** @return the words in English */
    static @NonNull String english(@NonNull Microcopy words) {
        return words.tryResolve(LocaleChain.ofTags("en"), MessageResolvers.getDefault());
    }

    /** @return where the app's folder keeps {@code file} on this server's fake storage */
    private static @NonNull Path fileOf(int appId, @NonNull String file) {
        Row app = Models.get(InstanceModel.class).find().noCache().withTrashed()
            .where(InstanceModel.ID.eq(appId)).first();
        if (app == null) {
            throw new IllegalStateException("no app " + appId + " here");
        }
        String server = HostModel.nameOf(app.get(InstanceModel.HOST_ID));
        Row folder = InstanceVolumes.declaredFor(appId).getFirst();
        return volumes().directoryOf(server, InstanceVolumes.hostPathOf(folder, server)).resolve(file);
    }

    /** A certificate and its key, as PEM text. */
    private record Issued(@NonNull String certificatePem, @NonNull String keyPem, @NonNull String sha) {
    }

    /** @return a self-signed certificate naming every one of {@code hostnames}, valid now */
    private static @NonNull Issued issue(@NonNull List<String> hostnames) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair keys = generator.generateKeyPair();
            X500Name subject = new X500Name("CN=" + hostnames.getFirst());
            Instant now = Now.instant();
            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject,
                BigInteger.valueOf(now.toEpochMilli()), Date.from(now.minus(Duration.ofDays(1))),
                Date.from(now.plus(Duration.ofDays(60))), subject, keys.getPublic());
            GeneralName[] names = new GeneralName[hostnames.size()];
            for (int at = 0; at < names.length; at++) {
                names[at] = new GeneralName(GeneralName.dNSName, hostnames.get(at));
            }
            builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names));
            X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(builder.build(
                new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));
            return new Issued(pem(certificate), pem(new JcaPKCS8Generator(keys.getPrivate(), null)),
                SecureTokens.sha256Hex(certificate.getEncoded()));
        } catch (Exception failed) {
            throw new IllegalStateException("the certificate was not made", failed);
        }
    }

    private static @NonNull String pem(@NonNull Object value) throws IOException {
        StringWriter text = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(text)) {
            writer.writeObject(value);
        }
        return text.toString();
    }

    /** The repository the Git-built apps of the journeys name; an example address, never a real one. */
    static final String REPOSITORY = "git@example.be:team/site.git";

    /**
     * Makes an SSH Git connection here with a private key of its own, made for this call, aimed at a private address
     * ({@link #PRIVATE_BASE_URL}) by the operator and then given to a tenant: its home gives it the public internet
     * alone, its trusted-target mark set though (SourceOwnership.providerGuard).
     *
     * @return "git-connection", its id and its code
     */
    static @NonNull String gitConnection(@NonNull String name) {
        Row connection = Models.get(GitProviderModel.class).createEmptyRow();
        connection.set(GitProviderModel.NAME, name);
        connection.set(GitProviderModel.KIND, SshProviderKind.ID.toString());
        connection.set(GitProviderModel.BASE_URL, PRIVATE_BASE_URL);
        connection.set(GitProviderModel.SSH_PRIVATE_KEY, "-----BEGIN OPENSSH PRIVATE KEY-----\n"
            + SecureTokens.randomToken(48) + "\n-----END OPENSSH PRIVATE KEY-----\n");
        Models.get(GitProviderModel.class).save(connection);
        int id = connection.get(GitProviderModel.ID);
        // A tenant of its own per connection: a fork serves several journeys, and an account's email is taken once.
        RecordGrants.grant(GrantSubjectType.USER,
            ApiSupport.user("git-tenant-" + name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "-") + "@example.be",
                "Git Tenant"),
            GitProviderModel.MODEL_ID, id, HohenheimCapabilities.MANAGE, true);
        return "git-connection " + id + " " + RecordCodes.codeUnjudged(GitProviderModel.MODEL_ID, String.valueOf(id));
    }

    /** A private address a tenant's connection may never reach, its own or a copy's. */
    static final String PRIVATE_BASE_URL = "https://10.20.30.40";

    /**
     * @return "git-reach any" when the connection the code names here may reach any address, "git-reach public" when
     *         the public internet alone, as its API client is held to (SourceOwnership.providerGuard)
     */
    static @NonNull String gitReach(@NonNull String code) {
        Row connection = Models.get(GitProviderModel.class).find().noCache().where(GitProviderModel.ID.eq(
            Integer.valueOf(Objects.requireNonNull(RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code))))).first();
        OutboundUrlGuard guard = SourceOwnership.providerGuard(Objects.requireNonNull(connection));
        return "git-reach " + (guard == OutboundUrlGuard.ANY_ADDRESS ? "any"
            : guard == OutboundUrlGuard.PUBLIC_INTERNET ? "public" : "other");
    }

    /** @return "git-named" and the id of the connection the settings of the live app of that name name here */
    static @NonNull String gitNamed(@NonNull String name) {
        Row app = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        return "git-named " + InstanceModel.settingsOf(app).get(GitSourceSchema.PROVIDER_ID);
    }

    /** Makes an app template here whose settings name the connection {@code connectionId}: "git-template ID". */
    static @NonNull String gitTemplate(@NonNull String name, int connectionId) {
        Row template = Models.get(InstanceTemplateModel.class).createEmptyRow();
        template.set(InstanceTemplateModel.NAME, name);
        template.set(InstanceTemplateModel.KIND, FakeNativeDaemons.nativeKind().toString());
        template.set(InstanceTemplateModel.SETTINGS, new LinkedHashMap<>(Map.of("image", "fake/image",
            GitSourceSchema.PROVIDER_ID, connectionId)));
        template.set(InstanceTemplateModel.APPROVED_AT, Now.instant());
        Models.get(InstanceTemplateModel.class).save(template);
        return "git-template " + template.get(InstanceTemplateModel.ID);
    }

    /** Deletes the template {@code id} here: "ok". */
    static @NonNull String templateGone(int id) {
        Models.get(InstanceTemplateModel.class).find().where(InstanceTemplateModel.ID.eq(id)).delete();
        return "ok";
    }

    /** @return "git-users" and the names of what uses the connection the code names here, sorted, comma-joined */
    static @NonNull String gitUsers(@NonNull String code) {
        int id = Integer.parseInt(Objects.requireNonNull(RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code)));
        return "git-users " + String.join(",", GitProviders.appsNaming(Set.of(id), null)
            .getOrDefault(id, List.of()).stream().sorted().toList());
    }

    /** Has the app build from the connection {@code connectionId} and {@link #REPOSITORY}, never on its own. */
    static void gitSource(int appId, int connectionId) {
        Row app = Models.get(InstanceModel.class).findById(appId);
        Map<String, Object> settings = new LinkedHashMap<>(InstanceModel.settingsOf(app));
        settings.put(GitSourceSchema.PROVIDER_ID, connectionId);
        settings.put(GitSourceSchema.REPOSITORY, REPOSITORY);
        settings.put(GitSourceSchema.AUTO_DEPLOY, false);
        Models.get(InstanceModel.class).find().where(InstanceModel.ID.eq(appId))
            .assign(InstanceModel.SETTINGS, settings).updateAll();
    }

    /**
     * What a build of the live app of that name clones with here: the connection its settings name, opened as a build
     * opens it (GitProviders.access), and the sha256 of the key that clone would use; the key itself never leaves.
     *
     * @return "git-access" and the sha256, or "git-access refused" and the refusal's words in English (another
     *         failure's class)
     */
    static @NonNull String gitAccess(@NonNull String name) {
        Row app = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        try (GitAccess access = GitProviders.access(InstanceModel.settingsOf(app))) {
            String command = access == null ? null : access.environment().get("GIT_SSH_COMMAND");
            if (command == null) {
                return "git-access none";
            }
            Path key = Path.of(command.substring(command.indexOf("-i '") + 4, command.indexOf("' ",
                command.indexOf("-i '"))));
            return "git-access " + SecureTokens.sha256Hex(Files.readString(key));
        } catch (Violations refused) {
            return "git-access refused " + english(refused.all().getFirst().message());
        } catch (IOException | RuntimeException refused) {
            return "git-access refused " + refused.getClass().getSimpleName();
        }
    }

    /** @return "git-held", then the id of the connection the code names here and its home ("own" here); or "none" */
    static @NonNull String gitHeld(@NonNull String code) {
        String key = RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code);
        Row connection = key == null ? null : Models.get(GitProviderModel.class).find().noCache()
            .where(GitProviderModel.ID.eq(Integer.valueOf(key))).first();
        if (connection == null) {
            return "git-held none";
        }
        Object home = connection.get(GitProviderModel.HOME_NAME);
        return "git-held " + key + " " + (home == null ? "own" : home);
    }

    /** @return how many Git connections this server stores, its own and the copies it holds */
    static long gitConnections() {
        return Models.get(GitProviderModel.class).find().noCache().count();
    }

    /**
     * Makes a static site app here, built from Git once it is given a connection, on the host of the fake runtime
     * named {@code hostName}: "static-app", its id and its code.
     */
    static @NonNull String staticApp(@NonNull String name, @NonNull String hostName) {
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, name);
        app.set(InstanceModel.KIND, StaticSiteKind.ID.toString());
        app.set(InstanceModel.SETTINGS, new LinkedHashMap<>());
        app.set(InstanceModel.HOST_ID, dockerHost(hostName + "-docker"));
        Models.get(InstanceModel.class).save(app);
        int id = app.get(InstanceModel.ID);
        return "static-app " + id + " " + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id));
    }

    /**
     * The Docker host of that name here, admitted on first use: a static site runs on Docker.
     *
     * AIDEV-NOTE: its memory holds every app the class's journeys land there before teardown (512 MB each, the
     * containers moving with an app included), so it is admitted with room for all of them.
     *
     * @return its id
     */
    private static int dockerHost(@NonNull String hostName) {
        Row host = Models.get(HostModel.class).findByName(hostName);
        return host != null ? host.get(HostModel.ID) : HostFixtures.admittedDockerHost(hostName, 16384);
    }

    /** The commit a built release-managed app's serving release was built of ({@link #releasedApp}). */
    static final String COMMIT = "a1b2c3d4".repeat(5);

    /**
     * Makes a release-managed app of {@code kind} ("application" or "static-site") on the fake Docker daemon's host
     * of {@code hostName} here, building from the Git connection {@code connectionId}, with a secret variable and a
     * site at {@code hostnames}; a built one serves a release of an image built of {@link #COMMIT}, recording its
     * source as a build of its repository records it, one never built serves nothing.
     *
     * @return "built-app", its id, its code and the sha256 of its certificate
     */
    static @NonNull String releasedApp(@NonNull String name, @NonNull String kind, @NonNull String hostName,
                                       @NonNull List<String> hostnames, int connectionId, boolean built) {
        int hostId = releaseHostId(hostName);
        Row app = Models.get(InstanceModel.class).createEmptyRow();
        app.set(InstanceModel.NAME, name);
        app.set(InstanceModel.KIND, switch (kind) {
            case "application" -> ApplicationKind.ID.toString();
            case "static-site" -> StaticSiteKind.ID.toString();
            default -> throw new IllegalArgumentException("no release-managed kind " + kind);
        });
        app.set(InstanceModel.SETTINGS, "application".equals(kind)
            ? new LinkedHashMap<>(Map.of("container_port", 8080)) : new LinkedHashMap<>());
        app.set(InstanceModel.HOST_ID, hostId);
        Models.get(InstanceModel.class).save(app);
        int id = app.get(InstanceModel.ID);
        secret(id, name);
        gitSource(id, connectionId);
        String fingerprint = ReleaseEngine.sourceFingerprint(id, ApplicationReleases.resolvedSettings(
            Models.get(InstanceModel.class).findById(id), Map.of("commit_sha", COMMIT)));
        if (built) {
            String image = FakeDockerDaemon.digestOf("fake/" + name + ":" + COMMIT.substring(0, 7));
            ApplicationReleases.inScopeUnchecked(id, () -> {
                Row release = Models.get(InstanceModel.class).createEmptyRow();
                release.set(InstanceModel.NAME, name + "-built");
                release.set(InstanceModel.KIND, ReleaseKind.ID.toString());
                release.set(InstanceModel.HOST_ID, hostId);
                release.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("image", image, "built_image_id",
                    image, "commit_sha", COMMIT, "container_port", 8080, "source_fingerprint", fingerprint)));
                release.set(InstanceModel.RUNTIME_ROLE, InstanceModel.ROLE_SERVING);
                Models.get(InstanceModel.class).save(release);
                new InstanceService().deploy(release.get(InstanceModel.ID));
            });
        }
        return "built-app " + id + " " + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id)) + " "
            + addressed(id, name, hostnames, List.of());
    }

    /** Gives the app {@code id} the secret {@link #VARIABLE}, encrypted with this server's own keyring. */
    private static void secret(int id, @NonNull String name) {
        Row variable = Models.get(InstanceVariableModel.class).createEmptyRow();
        variable.set(InstanceVariableModel.INSTANCE_ID, id);
        variable.set(InstanceVariableModel.KEY, VARIABLE);
        variable.set(InstanceVariableModel.KIND, InstanceVariableModel.KIND_SECRET);
        variable.set(InstanceVariableModel.SECRET_VALUE, "token-of-" + name);
        Models.get(InstanceVariableModel.class).save(variable);
    }

    /** Readies this server to take release-managed apps: "release-host" and the id of its Docker host of them. */
    static @NonNull String releaseHost(@NonNull String hostName) {
        return "release-host " + releaseHostId(hostName);
    }

    /** @return the Docker host of the fake Docker daemon here, able to keep folders under a quota as an app needs */
    private static int releaseHostId(@NonNull String hostName) {
        docker();
        int hostId = dockerHost(hostName + "-docker");
        HostFixtures.giveVolumeQuota(hostId);
        return hostId;
    }

    /** @return "serving", then the commit and image of the live app of that name's serving release; or "none" */
    static @NonNull String serving(@NonNull String name) {
        Row app = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        Row release = app == null ? null : ApplicationReleases.ownedServing(app.get(InstanceModel.ID));
        if (release == null) {
            return "serving none";
        }
        Map<String, Object> settings = InstanceModel.settingsOf(release);
        return "serving " + settings.get("commit_sha") + " " + settings.get("image");
    }

    /**
     * @return "upstream", then whether the proxy forwards the live app of that name's address here ("served" or
     *         "none"), the app's status and its serving release's; "upstream none" when no live app has the name
     */
    static @NonNull String upstream(@NonNull String name) {
        Row app = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        if (app == null) {
            return "upstream none";
        }
        int id = app.get(InstanceModel.ID);
        Row release = ApplicationReleases.ownedServing(id);
        return "upstream " + (ApplicationUpstreams.resolve(id).upstream() == null ? "none" : "served") + " "
            + app.get(InstanceModel.STATUS) + " " + (release == null ? "none" : release.get(InstanceModel.STATUS));
    }

    /** @return "backup-now done", or "backup-now refused" and the words, of a backup of the live app of that name */
    static @NonNull String backupNow(@NonNull String name) {
        Row app = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        try {
            new InstanceBackups().backupNow(app.get(InstanceModel.ID));
            return "backup-now done";
        } catch (Violations refused) {
            return "backup-now refused " + english(refused.all().getFirst().message());
        }
    }

    /** @return "git-key" and the sha256 of the key the connection the code names here clones with, or "none" */
    static @NonNull String gitKey(@NonNull String code) {
        String key = RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code);
        Row connection = key == null ? null : Models.get(GitProviderModel.class).find().noCache()
            .where(GitProviderModel.ID.eq(Integer.valueOf(key))).first();
        String secret = connection == null ? null : connection.get(GitProviderModel.SSH_PRIVATE_KEY);
        return "git-key " + (secret == null ? "none" : SecureTokens.sha256Hex(secret));
    }

    /** @return "git-held-by" and the names of the servers this home handed the connection the code names to */
    static @NonNull String gitHeldBy(@NonNull String code) {
        String key = Objects.requireNonNull(RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code));
        List<String> tokens = Models.get(GitProviderModel.class).find().noCache()
            .where(GitProviderModel.ID.eq(Integer.valueOf(key))).first().get(GitProviderModel.HELD_BY);
        return "git-held-by " + (tokens == null ? 0 : tokens.size());
    }

    /**
     * Gives the connection the code names here a new SSH key and name, as this server's operator would.
     *
     * @return "git-key" and the sha256 of the new key
     */
    static @NonNull String gitRekey(@NonNull String code, @NonNull String name) {
        AccessContext operator = TenantConduits.operator();
        String key = "-----BEGIN OPENSSH PRIVATE KEY-----\n" + SecureTokens.randomToken(48)
            + "\n-----END OPENSSH PRIVATE KEY-----\n";
        ExecutionIdentity.run(ExecutionIdentity.caller(operator, CallerChannel.of(operator)), () -> {
            Row connection = Models.get(GitProviderModel.class).findById(Integer.valueOf(Objects.requireNonNull(
                RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code))));
            connection.set(GitProviderModel.NAME, name);
            connection.set(GitProviderModel.SSH_PRIVATE_KEY, key);
            Models.get(GitProviderModel.class).save(connection);
        });
        return "git-key " + SecureTokens.sha256Hex(key);
    }

    /** Deletes the connection the code names here, as the system: "ok". */
    static @NonNull String gitDelete(@NonNull String code) {
        Models.get(GitProviderModel.class).find().where(GitProviderModel.ID.eq(Integer.valueOf(Objects.requireNonNull(
            RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code))))).delete();
        return "ok";
    }

    /**
     * Renames the connection the code names as this server's operator would.
     *
     * @return "git-rename ok", or "git-rename refused" and the refusal's words in English
     */
    static @NonNull String gitRename(@NonNull String code, @NonNull String name) {
        AccessContext operator = TenantConduits.operator();
        try {
            ExecutionIdentity.run(ExecutionIdentity.caller(operator, CallerChannel.of(operator)), () -> {
                Row connection = Models.get(GitProviderModel.class).findById(Integer.valueOf(Objects.requireNonNull(
                    RecordCodes.keyOfCode(GitProviderModel.MODEL_ID, code))));
                connection.set(GitProviderModel.NAME, name);
                Models.get(GitProviderModel.class).save(connection);
            });
            return "git-rename ok";
        } catch (Violations refused) {
            return "git-rename refused " + english(refused.all().getFirst().message());
        }
    }

    /**
     * Makes a Docker container on the host of the live app {@code appName} here that takes its image from that app,
     * with the secret {@link #VARIABLE} and a site at {@code hostnames}, and starts it.
     *
     * @return "follower", its id, its code and the sha256 of its certificate
     */
    static @NonNull String follower(@NonNull String name, @NonNull String appName, @NonNull List<String> hostnames) {
        Row app = Objects.requireNonNull(Models.get(InstanceModel.class).find().noCache()
            .where(InstanceModel.NAME.eq(appName)).first(), "the app it follows");
        Row follower = Models.get(InstanceModel.class).createEmptyRow();
        follower.set(InstanceModel.NAME, name);
        follower.set(InstanceModel.KIND, DockerContainerKind.ID.toString());
        follower.set(InstanceModel.HOST_ID, app.get(InstanceModel.HOST_ID));
        follower.set(InstanceModel.SETTINGS, new LinkedHashMap<>(Map.of("command", "worker --queue",
            "container_port", 8080)));
        follower.set(InstanceModel.IMAGE_APP_ID, app.get(InstanceModel.ID));
        Models.get(InstanceModel.class).save(follower);
        int id = follower.get(InstanceModel.ID);
        secret(id, name);
        new InstanceService().deploy(id);
        return "follower " + id + " " + RecordCodes.codeUnjudged(InstanceModel.MODEL_ID, String.valueOf(id)) + " "
            + addressed(id, name, hostnames, List.of());
    }

    /**
     * @return "follower-of", then the name of the app the live container of that name here takes its image from, the
     *         image that app serves it and the container's status; "follower-of none" when no live record has the name
     */
    static @NonNull String followerOf(@NonNull String name) {
        Row follower = Models.get(InstanceModel.class).find().noCache().where(InstanceModel.NAME.eq(name)).first();
        if (follower == null) {
            return "follower-of none";
        }
        Integer appId = follower.get(InstanceModel.IMAGE_APP_ID);
        Row app = appId == null ? null : Models.get(InstanceModel.class).findById(appId);
        AppImageFollowers.Source source = AppImageFollowers.sourceOf(follower);
        return "follower-of " + (app == null ? "none" : app.get(InstanceModel.NAME)) + " "
            + (source == null || source.image().isEmpty() ? "none" : source.image()) + " "
            + follower.get(InstanceModel.STATUS);
    }

    /** Gives the live record {@code id} a switched-off schedule ("add") or takes its schedules off ("remove"): "ok". */
    static @NonNull String schedule(int id, boolean add) {
        if (add) {
            Row schedule = Models.get(RecordScheduleModel.class).createEmptyRow();
            schedule.set(RecordScheduleModel.MODEL, InstanceModel.MODEL_ID.toString());
            schedule.set(RecordScheduleModel.RECORD_ID, String.valueOf(id));
            schedule.set(RecordScheduleModel.NAME, "nightly restart");
            schedule.set(RecordScheduleModel.CRON, "0 4 * * *");
            schedule.set(RecordScheduleModel.ENABLED, false);
            Models.get(RecordScheduleModel.class).save(schedule);
        } else {
            for (Row schedule : Models.get(RecordScheduleModel.class).find().noCache()
                    .where(RecordScheduleModel.MODEL.eq(InstanceModel.MODEL_ID.toString()))
                    .where(RecordScheduleModel.RECORD_ID.eq(String.valueOf(id))).all()) {
                HardDeletes.where(Models.get(RecordScheduleModel.class),
                    RecordScheduleModel.ID.eq(schedule.get(RecordScheduleModel.ID)));
            }
        }
        return "ok";
    }
}
