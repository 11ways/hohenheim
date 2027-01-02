package be.elevenways.hohenheim;

import be.elevenways.protoblast.common.i18n.Microcopy;
import be.elevenways.protoblast.common.i18n.MicrocopyScope;
import be.elevenways.protoblast.common.util.BlastString;
import be.elevenways.zenit.common.security.Permission;
import be.elevenways.zenit.common.setting.SettingsForms;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The single home of every catalog scope Hohenheim's microcopy ships under, one constant per scope.
 *
 * AIDEV-NOTE: the scope value IS the constant's name in lower case, so a scope is spelled once. Java reads a key
 * through {@code HohenheimMicrocopy.X.of("key")} and nowhere else: a class spelling its own scoped helper is how one
 * message silently loses the filter and resolves some other entry of the same word. Templates spell the same values as
 * literals ({@code t("name", scope: "hohenheim_field")}); MicrocopyCatalogScopeTest owns exactly these values (a
 * constant no catalog variant carries fails it), and DeclaredMicrocopyKeysTest declares every constant's {@code of}
 * as a key factory. Labels ship under Hohenheim's own scopes, never plumage's {@code field} or {@code nav}: two
 * modules declaring one (key, filters) identity keep only one text. Activity copy ships under {@link #HOHENHEIM},
 * never core's {@code activity} scope; violations keep their own scope rather than core's ValidationMicrocopy one, so
 * a Hohenheim entry never shadows a core validation message. Each constant holds protoblast's {@link MicrocopyScope}
 * for its scope, so the filter names are the framework's and a framework API taking a scope (a task's
 * {@code labelIn}) receives {@link #copy()}. A scope is declared once per process, so a constant naming a framework
 * module's scope ({@code permission}, {@code settings}) reads that module's declaration instead of declaring it.
 *
 * @author Jelle De Loecker
 * @since  0.10.0
 */
public enum HohenheimMicrocopy {

    ACCESS_LIST, ACCESS_LOG, ACCESS_RULE, ACCESS_RULE_TYPE, ACCESS_SATISFY, ADMIN, ADMIN_INBOX, ALERT, APP,
    APP_HEALTH, APP_LIST, APP_NETWORK, APP_OVERVIEW, ATTENTION_ACTION, ATTENTION_DETAIL, ATTENTION_TITLE,
    AUTH_PROVIDER, AUTH_PROVIDER_TYPE,
    AUTH_PROVIDER_TYPE_DESCRIPTION, BACKUP_STATUS,
    BACKUP_TARGET, BAN, BAN_CAUSE, BAN_SCOPE, BAN_SOURCE,
    BAN_STATE, BUILDER_KIND, BUILD_HOOK, BUILD_OPERATION, CAPABILITY, CERT_CHALLENGE, CERT_KEY_HOLDER, CERTIFICATE,
    CERTIFICATE_REQUEST, CERTIFICATE_REQUEST_ERROR, CERT_PROVIDER, CERT_STATUS, CONSOLE_KIND, CONSOLE_MODE, COUNT,
    CRASH_POLICY, DASHBOARD, DATABASE, DATABASE_DUMP, DATABASE_ENGINE, DATABASE_LIST, DATABASE_OVERVIEW,
    DATABASE_PLACEMENT, DATABASE_RESTORE, DATABASE_STATUS, DATABASE_TAB, DB_ENGINE, DELEGATED, DEPENDS_CONDITION,
    DEPLOYMENTS, DEPLOY_TRIGGER, DISK_POOL,
    DEV_SESSIONS, DNS_DELEGATION, DNS_FRESHNESS, DNS_PEER, DNS_PUBLISHER, DNS_RECORD, DNS_RECORD_TYPE, DNS_REMOTE,
    DNS_ROLE, DNS_SECONDARIES, DNS_TRANSFER, DNS_ZONE, DNS_ZONE_FILE, DNS_ZONE_PEER, DNS_ZONE_QUERIES,
    DNS_ZONE_RECORDS, DOMAIN_MATCH, ENVIRONMENT, ENVIRONMENT_VARIABLE, FORM_SECTION, GAME_DOMAIN, GAME_PROXY_BACKEND,
    GIT_PROVIDER, GIT_PROVIDER_KIND,
    GIT_PROVIDER_KIND_DESCRIPTION, HELD_APP, HELP, HOHENHEIM, HOHENHEIM_FIELD, HOHENHEIM_NAV, HOST_ADMISSION,
    HOST_CHECK, HOST_LIST, HOST_MODE, HOST_POSTURE, HOST_PROBE, HOST_RUNTIME, IMAGE_ORIGIN, INSTALL_STATE, INSTANCE,
    INSTANCE_ARTIFACTS, INSTANCE_BACKUP, INSTANCE_CONSOLE, INSTANCE_DATABASE, INSTANCE_DEPLOYMENTS, INSTANCE_DEVICE,
    INSTANCE_EXEC, INSTANCE_FILE, INSTANCE_FILES, INSTANCE_FRAMEBUFFER, INSTANCE_FROM_TEMPLATE, INSTANCE_KIND,
    INSTANCE_KIND_DESCRIPTION, INSTANCE_MIGRATE, INSTANCE_OVERVIEW, INSTANCE_PLAY, INSTANCE_PROVISIONING,
    INSTANCE_QUOTA,
    INSTANCE_SCHEDULE, INSTANCE_SHELL, INSTANCE_SNAPSHOT, INSTANCE_STARTUP, INSTANCE_STATS, INSTANCE_STATUS,
    INSTANCE_TEMPLATE,
    INSTANCE_VARIABLE, INSTANCE_VOLUME, ISOLATION_FINDING, LINKED_SERVER, MANAGE, MANAGE_APP, MANAGE_DASHBOARD,
    NAV_CLUSTER, NAV_CLUSTER_HINT, NOTIFICATION_CHANNEL, NOTIFICATION_EVENT, NOTIFICATION_FORMAT, NOTIFICATION_KIND,
    NOTIFICATION_KIND_DESCRIPTION, ONBOARDING,
    ONBOARDING_CHECKLIST, OPERATION_STATUS, PERMISSION(Permission.COPY), PORT_EXPOSURE, PORT_PROTOCOL, PORT_PURPOSE,
    POWER_OPERATION,
    PREVIEW_DEPLOYMENT, PREVIEW_STATUS, PROJECT, PROJECT_MEMBER, PROTECTED_PATH, PROTECT_PATH, PROXY_ERROR, PUT_ONLINE,
    READINESS_KIND, RECONCILE_BUCKET, RECONCILE_FINDING, RECONCILE_KIND, REDIRECT_STATUS, REINSTALL_POLICY,
    RECOVERY_SHEET,
    RELEASED_CLAIM, RELEASE_KIND, RELEASE_OPERATION, RESET_REASON, RESTART_POLICY, ROLE, ROUTING_PROBLEM, RUNTIME_IMAGE,
    RUNTIME_ROLE, SCHEDULE_ACTION, SCHEDULE_RUN_STATUS, SCHEDULE_STEP, SECURITY_EVENT_TYPE, SERVER, SERVER_MEDIA,
    SERVER_OPTION, SERVER_OVERVIEW, SERVER_SSH_KEYS, SSH_SIGN_IN, SSH_TRAP, SETTINGS(SettingsForms.COPY), SETTINGS_SECTION, SITE, SITE_DATABASE,
    SITE_DATABASES, SITE_DOMAIN, SITE_REDIRECT, SITE_REPOSITORY,
    SITE_DOMAINS, SITE_FAULT, SITE_STATUS, SITE_TLS, SNAPSHOT_STATUS, SPAMSERVICE, SPAMSERVICE_CLIENT,
    SPAMSERVICE_EVENT, SPAMSERVICE_KEY, SPAMSERVICE_REPUTATION, SPAMSERVICE_SAMPLE, SPAMSERVICE_WORD, STACK,
    STACK_DEPLOYMENTS, STACK_DEPLOY_REASON, STACK_FILE, STACK_MOUNT_TYPE, STACK_SERVICE,
    STACK_SERVICES, STACK_STATE, STACK_STATUS, STATUS_PROBE, STOP_KIND, STORAGE_AREA, STORAGE_HEALTH, TEMPLATE_CONTENTS,
    TEMPLATE_DATABASE,
    TEMPLATE_FILE,
    TEMPLATE_IMPORT, TEMPLATE_VARIABLE, TEMPLATE_VOLUME, TENANT_USAGE, TRAFFIC_SCREEN, UID_MODE, UNKNOWN_HOST_ANSWER,
    UPSTREAM_KIND, UPSTREAM_KIND_DESCRIPTION, UPSTREAM_PROTOCOL, UPSTREAM_SCHEME, USER, VARIABLE_KIND, VARIABLE_TYPE,
    VARIABLE_TYPE_DESCRIPTION, VIOLATIONS,
    VOLUME_BACKEND, VOLUME_BACKEND_DESCRIPTION, WEBHOOK_OUTCOME, OUTSIDE_CHECK, WATCHED_THING, HOST_PROGRAM, USAGE,
    OWN_NETWORK, VPN, SHARED_FOLDER, COMPUTER_BACKUPS, LOCAL_NETWORK, SPEED, DYNAMIC_DNS_WAY,
    DYNAMIC_DNS_WAY_DESCRIPTION,
    SYSTEM_UPDATES;

    private final MicrocopyScope copy;

    HohenheimMicrocopy() {
        this.copy = MicrocopyScope.named(BlastString.lower(this.name()));
    }

    /**
     * A constant naming a scope a framework module declares: it reads that declaration, since a scope is declared
     * once per process.
     *
     * @throws IllegalStateException when the imported scope is not the one this constant's name spells
     */
    HohenheimMicrocopy(@NonNull MicrocopyScope imported) {
        this.copy = imported.importedAs(this.name());
    }

    /** @return the scope filter value this constant's catalog entries carry */
    public @NonNull String scope() {
        return this.copy.scope();
    }

    /** @return the framework factory of this scope, for an API that takes a {@link MicrocopyScope} */
    public @NonNull MicrocopyScope copy() {
        return this.copy;
    }

    /** @return the key under this scope, ready for its args */
    public @NonNull Microcopy of(@NonNull String key) {
        return this.copy.of(key);
    }

    /**
     * @param target what the copy is for inside this scope, or null for the scope's untargeted entry
     * @return the key under this scope narrowed to the target
     */
    public @NonNull Microcopy of(@NonNull String key, @Nullable String target) {
        return this.copy.of(key, target);
    }
}
