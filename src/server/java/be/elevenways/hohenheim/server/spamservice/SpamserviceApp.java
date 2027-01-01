package be.elevenways.hohenheim.server.spamservice;

import be.elevenways.hohenheim.instance.InstanceKindFields;
import be.elevenways.hohenheim.instance.StarterTemplate;
import be.elevenways.hohenheim.model.DeployTrigger;
import be.elevenways.hohenheim.model.HostModel;
import be.elevenways.hohenheim.model.FreeNames;
import be.elevenways.hohenheim.model.InstanceModel;
import be.elevenways.hohenheim.model.InstanceTemplateModel;
import be.elevenways.hohenheim.model.ReleaseOperationModel;
import be.elevenways.hohenheim.model.SpamserviceInstallationModel;
import be.elevenways.hohenheim.model.SpamserviceUse;
import be.elevenways.hohenheim.ports.PublishedPort;
import be.elevenways.hohenheim.server.BootSettle;
import be.elevenways.hohenheim.server.DataDirectory;
import be.elevenways.hohenheim.server.HohenheimSystemPurposes;
import be.elevenways.hohenheim.server.instance.InstanceService;
import be.elevenways.hohenheim.server.instance.InstanceTemplates;
import be.elevenways.hohenheim.server.instance.InstanceVariables;
import be.elevenways.protoblast.common.Blast;
import be.elevenways.protoblast.common.thread.JobRunner;
import be.elevenways.zenit.common.orm.datasource.Row;
import be.elevenways.zenit.common.orm.model.Models;
import be.elevenways.zenit.common.security.AccessContext;
import be.elevenways.zenit.common.security.ExecutionIdentity;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Hohenheim's own spam service as an app like any other (board FO138 frame 3): a "Spam service" container made from
 * its starter template on this server, its port published on this server's loopback, its key a generated secret
 * variable of the app that Hohenheim reads to speak to it.
 *
 * AIDEV-NOTE: a container app (DockerContainerKind), one program in a container, never a workspace: a Java runtime
 * image, its data in the app's Hohenheim folder, and a launcher (a template config file, the container kind's own
 * file mechanism) that runs the migrations and then the server. The server itself is the spamservice-server.jar this
 * Hohenheim's build nests: a template file carries text only and a new folder's first use carries what the image
 * ships, so the jar is laid into the CREATED container before each start by {@link SpamserviceJarHook}, the declared
 * pre-start mechanism every tier owning a container's start uses. So the app always runs this Hohenheim's spam service:
 * after an update of Hohenheim, whose restart leaves its apps running, {@link #boot} deploys it once more.
 *
 * AIDEV-NOTE: an install that ran the spam service as Hohenheim's child process before (only one ever existed) gets
 * this app at boot with that process's key ({@link #putOnline}) and, at the app's first start, the child's database
 * ({@link SpamserviceJarHook}); the child's folder is left where it is.
 *
 * @author Jelle De Loecker
 * @since 0.10.0
 */
public final class SpamserviceApp {

    /** The name of the port the app publishes on this server's loopback, as the template declares it. */
    public static final String PORT_NAME = "http";

    /** The port the spam service listens on inside its container. */
    public static final int CONTAINER_PORT = 8095;

    /** The name the app is put online under; a second one is numbered. */
    public static final String APP_NAME = "spam-service";

    /** The app's secret variable the spam service takes its controller key from (its standalone lane). */
    public static final String KEY_VARIABLE = "SPAMSERVICE_CONTROLLER_KEY";

    /** The Java runtime image the app runs on. */
    static final String IMAGE = "eclipse-temurin";
    static final String TAG = "25-jre";

    /** Where the server's jar and its launcher stand in the container (outside its data folder). */
    static final String JAR_PATH = "/opt/spamservice-server.jar";
    static final String LAUNCHER_PATH = "/opt/spamservice-run.sh";

    /** The app's one volume: its database, its keyring and its settings ({@link SpamserviceKeyring}). */
    static final String DATA_VOLUME = "data";
    static final String DATA_PATH = "/data";
    static final String DATABASE_FILE = "spamservice.db";

    /** What the spam service answers once it takes work (its datasource, migrations and API are up), asked with no key. */
    static final String READY_PATH = "/v1/health/ready";

    /** The ledger key the starter template is seeded under. */
    static final String LEDGER_KEY = "hohenheim.spam-service-template";

    /** The launcher: the migrations, then the server, both on the nested jar, sized by the container's memory. */
    static final String LAUNCHER = "#!/bin/sh\n"
        + "# Hohenheim's own spam service: its migrations, then the server.\n"
        + "set -e\n"
        + "java -XX:MaxRAMPercentage=75 -jar " + JAR_PATH + " --run-migrations\n"
        + "exec java -XX:MaxRAMPercentage=75 -jar " + JAR_PATH + "\n";

    /** Where an app is started after it was put online or found stopped: never on the caller's request thread. */
    private static final JobRunner STARTS = JobRunner.createDaemonSerial("spam-service-app",
        JobRunner.CallerContext.DETACHED);

    private SpamserviceApp() {
    }

    /** @return the address Hohenheim reaches its own app at, null while it has no app or no published port */
    static @Nullable String addressOf(@NonNull Row app) {
        for (PublishedPort port : PublishedPort.of(InstanceModel.settingsOf(app))) {
            if (PORT_NAME.equals(port.name()) && port.hostPort() != null) {
                return "http://" + PublishedPort.LOOPBACK + ":" + port.hostPort();
            }
        }
        return null;
    }

    /** @return the key the app's spam service accepts, null when it holds none */
    static @Nullable String keyOf(@NonNull Row app) {
        String key = new InstanceVariables().valuesFor(app.get(InstanceModel.ID)).get(KEY_VARIABLE);
        return key == null || key.isBlank() ? null : key;
    }

    /** @return the app's row, null when it has none or it was deleted */
    public static @Nullable Row appOf(@Nullable Integer instanceId) {
        return instanceId == null ? null : Models.get(InstanceModel.class).findById(instanceId);
    }

    /** @return whether the app runs now, as its record says */
    public static boolean running(@NonNull Row app) {
        return InstanceModel.STATUS_RUNNING.equals(app.get(InstanceModel.STATUS));
    }

    /** @return whether this Hohenheim releases the spam service it uses now, so it is away by our own doing */
    public static boolean isOwnBeingReleased() {
        Integer app = SpamserviceConnection.get().ownAppInUse();
        if (app == null) {
            return false;
        }
        for (Row release : Models.get(ReleaseOperationModel.class).find().noCache()
                .where(ReleaseOperationModel.FOR_MODEL.eq(InstanceModel.MODEL_ID.toString()))
                .where(ReleaseOperationModel.FOR_ID.eq(app))
                .where(ReleaseOperationModel.STATUS.in(ReleaseOperationModel.IN_FLIGHT_STATUSES)).all()) {
            Instant written = release.get(ReleaseOperationModel.UPDATED_AT);
            // One a process before this left behind is no release under way.
            if (BootSettle.writtenByThisProcess(written != null ? written
                    : release.get(ReleaseOperationModel.CREATED_AT))) {
                return true;
            }
        }
        return false;
    }

    /** @return the "Spam service" starter template, null before it was seeded or when an operator deleted it */
    public static @Nullable Row template() {
        return Models.get(InstanceTemplateModel.class).find()
            .where(InstanceTemplateModel.NAME.eq(StarterTemplate.SPAM_SERVICE.familyName()))
            .where(InstanceTemplateModel.SOURCE.eq(InstanceTemplateModel.SOURCE_STARTER))
            .first();
    }

    /** @return whether the app was made from the "Spam service" starter, so it runs the nested spam service */
    static boolean madeFromTemplate(@NonNull Row app) {
        // An app of no template is asked for on every start of every app: it costs no read.
        if (!(app.get(InstanceModel.TEMPLATE_ID) instanceof Integer templateId)) {
            return false;
        }
        Row template = template();
        return template != null && templateId.equals(template.get(InstanceTemplateModel.ID));
    }

    /**
     * Puts a spam service online as an app on this server, from its starter template, and starts it in the background.
     *
     * @param key    the key it takes (a child's, kept), null for a new one the template generates
     * @param caller who asks: an administrator, or Hohenheim's own system context at boot
     * @return the new app's id
     * @throws be.elevenways.zenit.common.validation.Violations the template funnel's refusals, in their words; the
     *         template is offered to administrators alone, so a caller who is none is refused
     */
    public static int putOnline(@Nullable String key, @Nullable AccessContext caller) {
        Row template = template();
        if (template == null) {
            throw new IllegalStateException("The Spam service starter template is missing");
        }
        Map<String, Object> answers = new LinkedHashMap<>();
        if (key != null) {
            answers.put(KEY_VARIABLE, key);
        }
        int appId = new InstanceTemplates().createFromTemplate(template, freeName(), HostModel.localHostId(), answers,
            caller);
        startInBackground(appId);
        return appId;
    }

    /**
     * Starts the app in the background, then has Hohenheim connect itself to it again.
     *
     * AIDEV-NOTE: the start runs detached from whoever asked, so it runs under Hohenheim's own system purpose: a start
     * with no caller is refused as not permitted.
     */
    public static void startInBackground(int appId) {
        STARTS.offer(() -> {
            try {
                ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SPAM_SERVICE, (AccessContext system) -> {
                    // An app in a move waits it out: the move's own end starts it (there, or here again).
                    new InstanceService().start(appId, DeployTrigger.SYSTEM);
                    return null;
                });
            } catch (RuntimeException refused) {
                Blast.log("SPAMSERVICE: its app", appId, "did not start -", refused.getMessage());
            }
            SpamserviceConnection.get().reconnect();
        });
    }

    /**
     * Deploys the running app again in the background when its container runs another spam service than this
     * Hohenheim carries, as after an update; one an operator stopped takes it at its next start.
     */
    private static void followThisHohenheim(int appId) {
        STARTS.offer(() -> {
            try {
                boolean deployed = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SPAM_SERVICE,
                    (AccessContext system) -> {
                        InstanceService instances = new InstanceService();
                        if (!SpamserviceJarHook.runsAnotherJar(instances.resolve(appId))) {
                            return false;
                        }
                        Blast.log("SPAMSERVICE: its app", appId, "runs another build; deployed again with this one's");
                        instances.deploy(appId, DeployTrigger.SYSTEM);
                        return true;
                    });
                if (deployed) {
                    SpamserviceConnection.get().reconnect();
                }
            } catch (RuntimeException refused) {
                Blast.log("SPAMSERVICE: its app", appId, "was not deployed again -", refused.getMessage());
            }
        });
    }

    /** @return completed once every start queued before this call has run and asked for its reconnect */
    public static @NonNull CompletableFuture<Void> startsSettled() {
        CompletableFuture<Void> settled = new CompletableFuture<>();
        STARTS.offer(() -> settled.complete(null));
        return settled;
    }

    /**
     * The boot of the spam service: an installation that ran it as Hohenheim's child process is "own" with no app yet
     * (M016); its app is put online now, with the child's key, so every reporter key derived from it stays valid. An
     * app it has already follows this Hohenheim's build ({@link #followThisHohenheim}). Then Hohenheim connects itself
     * to the spam service in use. Nothing else is written.
     */
    public static void boot() {
        Row row = SpamserviceConnection.installation();
        if (row != null && SpamserviceInstallationModel.useOf(row) == SpamserviceUse.OWN
                && row.get(SpamserviceInstallationModel.INSTANCE_ID) == null) {
            String childKey = row.get(SpamserviceInstallationModel.KEY);
            String key = childKey == null || childKey.isBlank() ? null : childKey;
            try {
                // Hohenheim's own authority, never an approval of the template for everyone (ruling 5).
                int appId = ExecutionIdentity.supplyAsSystem(HohenheimSystemPurposes.SPAM_SERVICE,
                    (AccessContext system) -> putOnline(key, system));
                row.set(SpamserviceInstallationModel.INSTANCE_ID, appId);
                row.set(SpamserviceInstallationModel.KEY, null);
                Models.get(SpamserviceInstallationModel.class).save(row);
            } catch (RuntimeException refused) {
                Blast.log("SPAMSERVICE: the app of the former child process could not be put online -",
                    refused.getMessage());
            }
        } else if (row != null && SpamserviceInstallationModel.useOf(row) == SpamserviceUse.OWN) {
            Row app = appOf(row.get(SpamserviceInstallationModel.INSTANCE_ID));
            if (app != null && running(app)) {
                followThisHohenheim(app.get(InstanceModel.ID));
            }
        }
        SpamserviceConnection.get().boot();
    }

    /** @return the first of {@link #APP_NAME}, {@code spam-service-2}, ... no app carries, trashed ones included */
    private static @NonNull String freeName() {
        InstanceModel apps = Models.get(InstanceModel.class);
        return FreeNames.firstFree(APP_NAME, "-",
            name -> apps.find().withTrashed().where(InstanceModel.NAME.eq(name)).first() != null);
    }

    /** The template's settings: the runtime image, the launcher, its port on this server's loopback, its database. */
    static @NonNull Map<String, Object> settings() {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("ZENIT__NETWORK__PORT", String.valueOf(CONTAINER_PORT));
        environment.put("ZENIT__NETWORK__BIND_ADDRESS", "0.0.0.0");
        SpamserviceDatabaseEnvironment.SETTINGS.put(environment,
            "jdbc:sqlite:" + DATA_PATH + "/" + DATABASE_FILE);
        environment.put("JANEWAY_DISABLED", "1");
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put(InstanceKindFields.IMAGE, IMAGE);
        settings.put("tag", TAG);
        settings.put("command", "sh " + LAUNCHER_PATH);
        settings.put("published_ports", Map.of(PORT_NAME, PublishedPort.LOOPBACK + "::" + CONTAINER_PORT + "/tcp"));
        settings.put(InstanceKindFields.ENVIRONMENT_VARIABLES, environment);
        settings.put(InstanceKindFields.MEMORY_LIMIT_MB, 768);
        return settings;
    }

    /** @return the data folder the child process kept its database in (it stays where it is) */
    static @NonNull Path childDataDirectory() {
        return DataDirectory.path().toAbsolutePath().normalize().resolve("managed-services").resolve("spamservice")
            .resolve("instance").resolve("data");
    }

    /** The resource Hohenheim's build nests the spam service server under (build.gradle). */
    static final String NESTED_JAR = "managed-services/spamservice-server.jar";

    static @NonNull InputStream openNestedJar() throws IOException {
        InputStream input = SpamserviceApp.class.getClassLoader().getResourceAsStream(NESTED_JAR);
        if (input == null) {
            throw new IOException("This Hohenheim carries no spam service: " + NESTED_JAR + " is missing");
        }
        return input;
    }
}
